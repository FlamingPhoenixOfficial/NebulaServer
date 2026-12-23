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

        byte[] smallPacket = {0, 1, 2, 3};
        ByteArrayOutputStream uncompressed = new ByteArrayOutputStream();
        uncompressed.write(PacketCodec.encodePacket(smallPacket, 256));
        if (!Arrays.equals(smallPacket, PacketCodec.readPacket(
                new ByteArrayInputStream(uncompressed.toByteArray()), 256))) {
            throw new AssertionError("Compression framing changed a packet below the threshold");
        }

        byte[] largePacket = new byte[4096];
        Arrays.fill(largePacket, (byte) 42);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        compressed.write(PacketCodec.encodePacket(largePacket, 256));
        if (!Arrays.equals(largePacket, PacketCodec.readPacket(
                new ByteArrayInputStream(compressed.toByteArray()), 256))) {
            throw new AssertionError("Compressed packet did not round-trip");
        }

        expectIOException(new byte[]{0}, "zero-length frame");
        expectIOException(new byte[]{3, 1, 2}, "truncated frame");
        expectCompressedIOException(new byte[]{3, 0, 1, 2}, 2, "uncompressed packet at threshold");
    }

    private static void expectIOException(byte[] bytes, String description) throws IOException {
        try {
            PacketCodec.readPacket(new ByteArrayInputStream(bytes));
            throw new AssertionError("Expected IOException for " + description);
        } catch (IOException expected) {
            // Expected malformed frame.
        }
    }

    private static void expectCompressedIOException(byte[] bytes, int threshold, String description)
            throws IOException {
        try {
            PacketCodec.readPacket(new ByteArrayInputStream(bytes), threshold);
            throw new AssertionError("Expected IOException for " + description);
        } catch (IOException expected) {
            // Expected malformed frame.
        }
    }
}
