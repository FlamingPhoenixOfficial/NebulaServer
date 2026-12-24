package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class OnlineLoginTest {
    private OnlineLoginTest() {
    }

    public static void run() throws Exception {
        if (!"CO".equals(LoginCrypto.base32Hex(new byte[]{'f'}, 1))) {
            throw new AssertionError("Base32hex encoding does not match RFC 4648");
        }
        HttpSessionAuthenticator.parseProfile("""
                {"id":"11111111222233334444555555555555","name":"RealPlayer",
                 "properties":[{"name":"textures","value":"dGV4dHVyZQ==","signature":"c2lnbmF0dXJl"}]}
                """, "realplayer");
        expectInvalidProfile("""
                {"id":"11111111222233334444555555555555","name":"SomeoneElse","properties":[]}
                """, "RealPlayer");

        Path root = Files.createTempDirectory("nebula-online-login-");
        try {
            LoginTestSupport.writeGameData(root);
            GameData gameData = GameData.load(root);
            UUID realId = UUID.fromString("11111111-2222-3333-4444-555555555555");
            AtomicInteger authCalls = new AtomicInteger();
            AtomicReference<String> lastServerId = new AtomicReference<>();
            SessionAuthenticator authenticator = (username, serverId) -> {
                authCalls.incrementAndGet();
                lastServerId.set(serverId);
                if ("network_down".equals(username)) {
                    throw new IOException("session server unreachable");
                }
                if (!"RealPlayer".equals(username)) {
                    return null;
                }
                return new GameProfile(realId, "RealPlayer",
                        List.of(new GameProfile.Property("textures", "dGV4dHVyZQ==", "c2lnbmF0dXJl")));
            };
            ServerConfig config = new ServerConfig("127.0.0.1", 0, "Test", 20, 8, 32, true);
            try (var running = LoginTestSupport.start(config, gameData, root.resolve("world"), authenticator)) {
                verifyOnlineLogin(running.port(), realId, gameData.registryPackets().size());
                String serverId = lastServerId.get();
                if (serverId == null || serverId.length() != 40 || !serverId.matches("[0-9A-V]{40}")) {
                    throw new AssertionError("Online login did not use a valid 26.4 authentication digest");
                }
                verifyRejected(running.port(), "BadPlayer", "verify");
                verifyRejected(running.port(), "network_down", "unavailable");
                int callsBeforeTamper = authCalls.get();
                verifyTamperedSignature(running.port(), "RealPlayer");
                if (authCalls.get() != callsBeforeTamper) {
                    throw new AssertionError("A tampered key signature reached the session check");
                }
                if (running.error().get() != null) {
                    throw running.error().get();
                }
            }
        } finally {
            LoginTestSupport.deleteTree(root);
        }
    }

    private static void verifyOnlineLogin(int port, UUID expectedId, int expectedRegistries) throws Exception {
        String username = "RealPlayer";
        int threshold = 32;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            InputStream rawInput = socket.getInputStream();
            OutputStream rawOutput = socket.getOutputStream();
            KeyExchange exchange = beginKeyExchange(rawInput, rawOutput, port, username);
            sendKeyResponse(rawOutput, exchange, false);

            DataInputStream applyOptions = LoginTestSupport.packetInput(PacketCodec.readPacket(rawInput));
            if (PacketCodec.readVarInt(applyOptions) != 6
                    || applyOptions.readUnsignedByte() != 1
                    || applyOptions.available() != 0) {
                throw new AssertionError("Server did not request encryption through Apply Options");
            }
            PacketCodec.writePacket(rawOutput, LoginTestSupport.packet(5).toByteArray());

            InputStream input = new EncryptedInputStream(rawInput, exchange.keys().clientInboundCipher());
            OutputStream output = new EncryptedOutputStream(rawOutput, exchange.keys().clientOutboundCipher());

            DataInputStream compression = LoginTestSupport.packetInput(PacketCodec.readPacket(input));
            if (PacketCodec.readVarInt(compression) != 3
                    || PacketCodec.readVarInt(compression) != threshold
                    || compression.available() != 0) {
                throw new AssertionError("Server did not announce compression after encryption");
            }

            DataInputStream finished = LoginTestSupport.packetInput(PacketCodec.readPacket(input));
            if (PacketCodec.readVarInt(finished) != 2) {
                throw new AssertionError("Expected Login Finished");
            }
            UUID profileId = new UUID(finished.readLong(), finished.readLong());
            String profileName = LoginTestSupport.readString(finished);
            if (!expectedId.equals(profileId) || !username.equals(profileName)) {
                throw new AssertionError("Login Finished did not contain the session profile");
            }
            if (PacketCodec.readVarInt(finished) != 1) {
                throw new AssertionError("Login Finished lost the profile properties");
            }
            if (!"textures".equals(LoginTestSupport.readString(finished))
                    || !"dGV4dHVyZQ==".equals(LoginTestSupport.readString(finished))
                    || finished.readUnsignedByte() != 1
                    || !"c2lnbmF0dXJl".equals(LoginTestSupport.readString(finished))) {
                throw new AssertionError("Login Finished contained wrong profile properties");
            }
            finished.readLong();
            finished.readLong();
            if (finished.readUnsignedByte() != 2) {
                throw new AssertionError("Login Finished did not announce compression");
            }
            if (finished.available() != 0) {
                throw new AssertionError("Unexpected data in Login Finished");
            }

            PacketCodec.writePacket(output, LoginTestSupport.packet(3).toByteArray());
            int registryCount = LoginTestSupport.readPlayPackets(input, output, threshold);
            if (registryCount != expectedRegistries) {
                throw new AssertionError("Configuration did not send all registries");
            }
        }
    }

    private static void verifyRejected(int port, String username, String expectedReason) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            KeyExchange exchange = beginKeyExchange(input, output, port, username);
            sendKeyResponse(output, exchange, false);

            DataInputStream disconnect = LoginTestSupport.packetInput(PacketCodec.readPacket(input));
            if (PacketCodec.readVarInt(disconnect) != 0) {
                throw new AssertionError("Rejected login did not receive a Login Disconnect");
            }
            String reason = LoginTestSupport.readString(disconnect);
            if (!reason.contains(expectedReason)) {
                throw new AssertionError("Unexpected rejection reason: " + reason);
            }
        }
    }

    private static void verifyTamperedSignature(int port, String username) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            KeyExchange exchange = beginKeyExchange(input, output, port, username);
            sendKeyResponse(output, exchange, true);

            DataInputStream disconnect = LoginTestSupport.packetInput(PacketCodec.readPacket(input));
            if (PacketCodec.readVarInt(disconnect) != 0) {
                throw new AssertionError("Tampered key exchange did not receive a Login Disconnect");
            }
            if (!LoginTestSupport.readString(disconnect).contains("verify")) {
                throw new AssertionError("Tampered key exchange did not report a verification failure");
            }
        }
    }

    private static KeyExchange beginKeyExchange(InputStream input, OutputStream output, int port, String username)
            throws Exception {
        PacketCodec.writePacket(output, LoginTestSupport.handshake(port));
        PacketCodec.writePacket(output, LoginTestSupport.loginStart(username));

        DataInputStream key = LoginTestSupport.packetInput(PacketCodec.readPacket(input));
        if (PacketCodec.readVarInt(key) != 1) {
            throw new AssertionError("Expected encryption key packet");
        }
        long salt = key.readLong();
        String serverName = LoginTestSupport.readString(key);
        byte[] serverKeyBytes = LoginTestSupport.readByteArray(key, 384);
        boolean shouldAuthenticate = key.readBoolean();
        if (key.available() != 0 || !"server".equals(serverName) || !shouldAuthenticate) {
            throw new AssertionError("Unexpected encryption key packet contents");
        }
        PublicKey serverKey = LoginCrypto.decodePublicKey(serverKeyBytes);
        KeyPair clientKeys = LoginCrypto.generateKeyPair();
        LoginCrypto.SessionKeys keys = LoginCrypto.createClientKeys(clientKeys, salt, serverName, serverKey,
                username, shouldAuthenticate, LoginTestSupport.PROTOCOL_VERSION);
        return new KeyExchange(clientKeys, keys);
    }

    private static void sendKeyResponse(OutputStream output, KeyExchange exchange, boolean tamper)
            throws IOException {
        var response = LoginTestSupport.packet(1);
        LoginTestSupport.writeByteArray(response, exchange.clientKeys().getPublic().getEncoded());
        if (tamper) {
            response.write(new byte[LoginCrypto.INTEGRITY_SIGNATURE_BYTES]);
        } else {
            response.write(exchange.keys().integrityDigest());
        }
        PacketCodec.writePacket(output, response.toByteArray());
    }

    private static void expectInvalidProfile(String json, String username) throws IOException {
        try {
            HttpSessionAuthenticator.parseProfile(json, username);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Invalid session profile was accepted");
    }

    private record KeyExchange(KeyPair clientKeys, LoginCrypto.SessionKeys keys) {
    }
}
