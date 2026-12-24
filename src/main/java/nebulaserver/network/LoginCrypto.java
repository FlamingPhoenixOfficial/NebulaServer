package nebulaserver.network;

import javax.crypto.Cipher;
import javax.crypto.KDF;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Random;

final class LoginCrypto {
    static final String SERVER_NAME = "server";
    static final int MAX_PUBLIC_KEY_BYTES = 384;
    static final int INTEGRITY_SIGNATURE_BYTES = 32;

    private static final String KEY_ALGORITHM = "XDH";
    private static final String STREAM_CIPHER = "AES/CFB8/NoPadding";
    private static final int STREAM_KEY_BYTES = 16;
    private static final int MAC_KEY_BYTES = 32;
    private static final int AUTH_DIGEST_BYTES = 25;
    private static final int IV_BYTES = 16;
    private static final byte DIGEST_SEPARATOR = '+';
    private static final byte[] HKDF_EXTRA_SALT = ByteBuffer.allocate(24)
            .putLong(3195254534265565831L)
            .putLong(8302438179253405948L)
            .putLong(6794457759077931664L)
            .array();

    private LoginCrypto() {
    }

    static KeyPair generateKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance(KEY_ALGORITHM);
        generator.initialize(NamedParameterSpec.X25519, new SecureRandom());
        return generator.generateKeyPair();
    }

    static PublicKey decodePublicKey(byte[] encoded) throws GeneralSecurityException, IOException {
        if (encoded.length == 0 || encoded.length > MAX_PUBLIC_KEY_BYTES) {
            throw new IOException("Invalid public key length: " + encoded.length);
        }
        PublicKey key;
        try {
            key = KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(new X509EncodedKeySpec(encoded));
        } catch (GeneralSecurityException exception) {
            throw new IOException("Invalid X25519 public key", exception);
        }
        if (!(key.getParams() instanceof NamedParameterSpec parameters)
                || !NamedParameterSpec.X25519.getName().equals(parameters.getName())) {
            throw new IOException("Unsupported public key curve");
        }
        return key;
    }

    static SessionKeys createServerKeys(KeyPair serverKeys, long salt, String clientName,
                                        PublicKey clientKey, boolean authenticationRequested,
                                        int protocolVersion) throws GeneralSecurityException, IOException {
        Peer server = new Peer(SERVER_NAME, serverKeys.getPublic().getEncoded());
        Peer client = new Peer(clientName, clientKey.getEncoded());
        return deriveSessionKeys(serverKeys, clientKey, salt, authenticationRequested, protocolVersion,
                server, client);
    }

    static SessionKeys createClientKeys(KeyPair clientKeys, long salt, String serverName, PublicKey serverKey,
                                        String clientName, boolean authenticationRequested,
                                        int protocolVersion) throws GeneralSecurityException, IOException {
        Peer server = new Peer(serverName, serverKey.getEncoded());
        Peer client = new Peer(clientName, clientKeys.getPublic().getEncoded());
        return deriveSessionKeys(clientKeys, serverKey, salt, authenticationRequested, protocolVersion,
                server, client);
    }

    private static SessionKeys deriveSessionKeys(KeyPair ownKeys, PublicKey peerKey, long salt,
                                                 boolean authenticationRequested, int protocolVersion,
                                                 Peer peerA, Peer peerB)
            throws GeneralSecurityException, IOException {
        KeyAgreement agreement = KeyAgreement.getInstance(KEY_ALGORITHM);
        agreement.init(ownKeys.getPrivate(), NamedParameterSpec.X25519);
        agreement.doPhase(peerKey, true);
        byte[] sharedSecret = agreement.generateSecret();

        String connectionParams = "a=" + peerA.name() + ";b=" + peerB.name()
                + ";protocol=" + protocolVersion;
        String authParams = "a=" + peerA.name() + ";b=" + peerB.name();

        SecretKey aToB = deriveKey(sharedSecret, salt, "a_to_b;" + connectionParams, "AES", STREAM_KEY_BYTES);
        SecretKey bToA = deriveKey(sharedSecret, salt, "b_to_a;" + connectionParams, "AES", STREAM_KEY_BYTES);
        SecretKey authKey = deriveKey(sharedSecret, salt, "authenticate;" + authParams,
                "HmacSHA256", MAC_KEY_BYTES);
        SecretKey integrityKey = deriveKey(sharedSecret, salt, "verify;" + authParams,
                "HmacSHA256", MAC_KEY_BYTES);

        String authenticationDigest = computeAuthenticationDigest(authKey, peerA, peerB);
        byte[] integrityDigest = computeIntegrityDigest(integrityKey, peerA, peerB, salt,
                authenticationRequested, protocolVersion);

        Random ivRandom = new Random(Arrays.hashCode(integrityDigest));
        byte[] serverToClient = new byte[IV_BYTES];
        ivRandom.nextBytes(serverToClient);
        byte[] clientToServer = new byte[IV_BYTES];
        ivRandom.nextBytes(clientToServer);

        return new SessionKeys(aToB, bToA, authenticationDigest, integrityDigest,
                new IvParameterSpec(serverToClient), new IvParameterSpec(clientToServer));
    }

    private static SecretKey deriveKey(byte[] sharedSecret, long salt, String info, String algorithm, int bytes)
            throws GeneralSecurityException {
        KDF kdf = KDF.getInstance("HKDF-SHA256");
        HKDFParameterSpec.ExtractThenExpand parameters = HKDFParameterSpec.ofExtract()
                .addIKM(sharedSecret)
                .addSalt(ByteBuffer.allocate(Long.BYTES).putLong(salt).array())
                .addSalt(HKDF_EXTRA_SALT)
                .thenExpand(info.getBytes(StandardCharsets.UTF_8), bytes);
        return kdf.deriveKey(algorithm, parameters);
    }

    private static String computeAuthenticationDigest(SecretKey authKey, Peer peerA, Peer peerB)
            throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(authKey);
        mac.update(peerA.encoded());
        mac.update(DIGEST_SEPARATOR);
        mac.update(peerB.encoded());
        return base32Hex(mac.doFinal(), AUTH_DIGEST_BYTES);
    }

    private static byte[] computeIntegrityDigest(SecretKey integrityKey, Peer peerA, Peer peerB, long salt,
                                                 boolean authenticationRequested, int protocolVersion)
            throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(integrityKey);
        mac.update(ByteBuffer.allocate(Integer.BYTES).putInt(protocolVersion).array());
        mac.update(DIGEST_SEPARATOR);
        mac.update(ByteBuffer.allocate(Long.BYTES).putLong(salt).array());
        mac.update(DIGEST_SEPARATOR);
        mac.update((byte) (authenticationRequested ? 1 : 2));
        mac.update(DIGEST_SEPARATOR);
        addPeerToDigest(mac, peerA);
        mac.update(DIGEST_SEPARATOR);
        addPeerToDigest(mac, peerB);
        return mac.doFinal();
    }

    private static void addPeerToDigest(Mac mac, Peer peer) {
        mac.update(peer.name().getBytes(StandardCharsets.UTF_8));
        mac.update(DIGEST_SEPARATOR);
        mac.update(peer.encoded());
    }

    static String base32Hex(byte[] data, int length) {
        if (length < 0 || length > data.length) {
            throw new IllegalArgumentException("Invalid base32 length");
        }
        char[] alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUV".toCharArray();
        StringBuilder encoded = new StringBuilder((length * 8 + 4) / 5);
        int buffer = 0;
        int bits = 0;
        for (int index = 0; index < length; index++) {
            buffer = (buffer << 8) | (data[index] & 0xFF);
            bits += 8;
            while (bits >= 5) {
                encoded.append(alphabet[(buffer >> (bits - 5)) & 0x1F]);
                bits -= 5;
            }
        }
        if (bits > 0) {
            encoded.append(alphabet[(buffer << (5 - bits)) & 0x1F]);
        }
        return encoded.toString();
    }

    private static Cipher createCipher(int mode, SecretKey key, IvParameterSpec iv)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(STREAM_CIPHER);
        cipher.init(mode, key, iv);
        return cipher;
    }

    private record Peer(String name, byte[] encoded) {
    }

    record SessionKeys(SecretKey aToB, SecretKey bToA, String authenticationDigest, byte[] integrityDigest,
                       IvParameterSpec serverToClientIv, IvParameterSpec clientToServerIv) {
        SessionKeys {
            if (authenticationDigest == null || integrityDigest == null) {
                throw new NullPointerException();
            }
            integrityDigest = integrityDigest.clone();
        }

        @Override
        public byte[] integrityDigest() {
            return integrityDigest.clone();
        }

        Cipher serverOutboundCipher() throws GeneralSecurityException {
            return createCipher(Cipher.ENCRYPT_MODE, aToB, serverToClientIv);
        }

        Cipher serverInboundCipher() throws GeneralSecurityException {
            return createCipher(Cipher.DECRYPT_MODE, bToA, clientToServerIv);
        }

        Cipher clientOutboundCipher() throws GeneralSecurityException {
            return createCipher(Cipher.ENCRYPT_MODE, bToA, clientToServerIv);
        }

        Cipher clientInboundCipher() throws GeneralSecurityException {
            return createCipher(Cipher.DECRYPT_MODE, aToB, serverToClientIv);
        }
    }
}
