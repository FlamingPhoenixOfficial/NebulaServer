package nebulaserver.network;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

public final class PacketFramingTest {
    private PacketFramingTest() {
    }

    public static void run() throws IOException {
        byte[] expected = {0, 3, 10, 20, 30};
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        PacketCodec.writePacket(encoded, expected);

        InputStream fragmented = new ByteArrayInputStream(encoded.toByteArray()) {
            @Override
            public int read(byte[] bytes, int offset, int length) {
                return super.read(bytes, offset, Math.min(length, 1));
            }
        };
        byte[] actual = PacketCodec.readPacket(fragmented);
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError("Framing failed when the packet arrived in pieces");
        }
        if (PacketCodec.readPacket(fragmented) != null) {
            throw new AssertionError("Expected end of stream after the packet");
        }

        expectIOException(new byte[]{0}, "zero-length frame");
        expectIOException(new byte[]{3, 1, 2}, "truncated frame");
    }

    private static void expectIOException(byte[] bytes, String description) throws IOException {
        try {
            PacketCodec.readPacket(new ByteArrayInputStream(bytes));
            throw new AssertionError("Expected IOException for " + description);
        } catch (IOException expected) {
            // Expected malformed frame.
        }
    }
}
