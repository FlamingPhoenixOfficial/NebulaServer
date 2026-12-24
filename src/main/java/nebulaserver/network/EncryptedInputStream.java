package nebulaserver.network;

import javax.crypto.Cipher;
import javax.crypto.ShortBufferException;
import java.io.IOException;
import java.io.InputStream;

/**
 * Decrypts exactly the bytes requested, without reading ahead. This is needed
 * because the stream cipher keeps state across packet boundaries.
 */
final class EncryptedInputStream extends InputStream {
    private final InputStream input;
    private final Cipher cipher;
    private final byte[] single = new byte[1];

    EncryptedInputStream(InputStream input, Cipher cipher) {
        this.input = input;
        this.cipher = cipher;
    }

    @Override
    public int read() throws IOException {
        int count = read(single, 0, 1);
        return count == -1 ? -1 : single[0] & 0xFF;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        int count = input.read(buffer, offset, length);
        if (count <= 0) {
            return count;
        }
        try {
            int decrypted = cipher.update(buffer, offset, count, buffer, offset);
            if (decrypted != count) {
                throw new IOException("Unexpected decrypted byte count: " + decrypted);
            }
        } catch (ShortBufferException exception) {
            throw new IOException("Could not decrypt packet data", exception);
        }
        return count;
    }

    @Override
    public int available() throws IOException {
        return input.available();
    }
}
