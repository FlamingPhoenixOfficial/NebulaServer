package nebulaserver.network;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public final class PacketCodec {
    public static final int MAX_PACKET_SIZE = 2 * 1024 * 1024;

    private PacketCodec() {
    }

    public static byte[] readPacket(InputStream input) throws IOException {
        int firstByte = input.read();
        if (firstByte == -1) {
            return null;
        }

        int length = readVarInt(input, firstByte);
        if (length < 1 || length > MAX_PACKET_SIZE) {
            throw new IOException("Invalid packet length: " + length);
        }

        byte[] packet = input.readNBytes(length);
        if (packet.length != length) {
            throw new EOFException("Packet ended before its declared length");
        }
        return packet;
    }

    public static void writePacket(OutputStream output, byte[] packet) throws IOException {
        if (packet.length < 1 || packet.length > MAX_PACKET_SIZE) {
            throw new IOException("Invalid packet length: " + packet.length);
        }
        writeVarInt(output, packet.length);
        output.write(packet);
        output.flush();
    }

    public static int readVarInt(InputStream input) throws IOException {
        return readVarInt(input, input.read());
    }

    private static int readVarInt(InputStream input, int firstByte) throws IOException {
        if (firstByte == -1) {
            throw new EOFException("Unexpected end of stream while reading VarInt");
        }
        int result = 0;
        int current = firstByte;
        for (int index = 0; index < 5; index++) {
            if (index > 0) {
                current = input.read();
                if (current == -1) {
                    throw new EOFException("Unexpected end of stream while reading VarInt");
                }
            }
            if (index == 4 && (current & 0xF0) != 0) {
                throw new IOException("VarInt is too big");
            }
            result |= (current & 0x7F) << (index * 7);
            if ((current & 0x80) == 0) {
                return result;
            }
        }
        throw new IOException("VarInt is too big");
    }

    public static long readVarLong(InputStream input) throws IOException {
        long result = 0;
        for (int index = 0; index < 10; index++) {
            int current = input.read();
            if (current == -1) {
                throw new EOFException("Unexpected end of stream while reading VarLong");
            }
            if (index == 9 && (current & 0xFE) != 0) {
                throw new IOException("VarLong is too big");
            }
            result |= (long) (current & 0x7F) << (index * 7);
            if ((current & 0x80) == 0) {
                return result;
            }
        }
        throw new IOException("VarLong is too big");
    }

    public static void writeVarInt(OutputStream output, int value) throws IOException {
        while ((value & 0xFFFFFF80) != 0) {
            output.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        output.write(value);
    }

    public static void writeVarLong(OutputStream output, long value) throws IOException {
        while ((value & 0xFFFFFFFFFFFFFF80L) != 0) {
            output.write((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        output.write((int) value);
    }

    public static byte[] varIntBytes(int value) {
        ByteArrayOutputStream output = new ByteArrayOutputStream(5);
        try {
            writeVarInt(output, value);
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        return output.toByteArray();
    }
}
