package nebulaserver.network;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

public final class VarNumbersTest {
    private VarNumbersTest() {
    }

    public static void run() throws IOException {
        int[] ints = {Integer.MIN_VALUE, Integer.MAX_VALUE, -1, 0, 1, 127, 128, -128};
        for (int value : ints) {
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            PacketCodec.writeVarInt(encoded, value);
            int decoded = PacketCodec.readVarInt(new ByteArrayInputStream(encoded.toByteArray()));
            check(decoded == value, "VarInt round trip failed for " + value);
        }
        expectIOException(new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                (byte) 0x80, 0}, "oversized VarInt");
        expectIOException(new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                0x10}, "overflowing VarInt");

        long[] longs = {Long.MIN_VALUE, Long.MAX_VALUE, -1L, 0L, 1L, 127L, 128L, -128L};
        for (long value : longs) {
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            PacketCodec.writeVarLong(encoded, value);
            long decoded = PacketCodec.readVarLong(new ByteArrayInputStream(encoded.toByteArray()));
            check(decoded == value, "VarLong round trip failed for " + value);
        }
        expectIOException(new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                (byte) 0x80, 0}, "oversized VarLong");
        expectIOException(new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                0x02}, "overflowing VarLong");
    }

    private static void expectIOException(byte[] bytes, String description) throws IOException {
        try {
            if (description.contains("VarLong")) {
                PacketCodec.readVarLong(new ByteArrayInputStream(bytes));
            } else {
                PacketCodec.readVarInt(new ByteArrayInputStream(bytes));
            }
            throw new AssertionError("Expected IOException for " + description);
        } catch (IOException expected) {
            // Expected malformed input.
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
