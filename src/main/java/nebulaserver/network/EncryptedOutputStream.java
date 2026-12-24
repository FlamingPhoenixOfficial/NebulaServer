package nebulaserver.network;

import javax.crypto.Cipher;
import javax.crypto.ShortBufferException;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Encrypts each written chunk immediately. The stream cipher keeps state
 * across packet boundaries.
 */
final class EncryptedOutputStream extends OutputStream {
    private final OutputStream output;
    private final Cipher cipher;
    private final byte[] single = new byte[1];

    EncryptedOutputStream(OutputStream output, Cipher cipher) {
        this.output = output;
        this.cipher = cipher;
    }

    @Override
    public void write(int value) throws IOException {
        single[0] = (byte) value;
        write(single, 0, 1);
    }

    @Override
    public synchronized void write(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return;
        }
        byte[] encrypted = new byte[length];
        try {
            int count = cipher.update(buffer, offset, length, encrypted, 0);
            if (count != length) {
                throw new IOException("Unexpected encrypted byte count: " + count);
            }
        } catch (ShortBufferException exception) {
            throw new IOException("Could not encrypt packet data", exception);
        }
        output.write(encrypted, 0, length);
    }

    @Override
    public synchronized void flush() throws IOException {
        output.flush();
    }
}
