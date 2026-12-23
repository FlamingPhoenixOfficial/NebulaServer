package nebulaserver.network;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

public final class PacketCodec {
    public static final int MAX_PACKET_SIZE = 2 * 1024 * 1024;

    private PacketCodec() {
    }

    public static byte[] readPacket(InputStream input) throws IOException {
        return readPacket(input, -1);
    }

    public static byte[] readPacket(InputStream input, int compressionThreshold) throws IOException {
        validateCompressionThreshold(compressionThreshold);
        int firstByte = input.read();
        if (firstByte == -1) {
            return null;
        }

        int frameLength = readVarInt(input, firstByte);
        if (frameLength < 1 || frameLength > MAX_PACKET_SIZE) {
            throw new IOException("Invalid packet length: " + frameLength);
        }

        byte[] frame = input.readNBytes(frameLength);
        if (frame.length != frameLength) {
            throw new EOFException("Packet ended before its declared length");
        }
        if (compressionThreshold < 0) {
            return frame;
        }
        return decodeCompressedFrame(frame, compressionThreshold);
    }

    public static void writePacket(OutputStream output, byte[] packet) throws IOException {
        writePacket(output, packet, -1);
    }

    public static void writePacket(OutputStream output, byte[] packet, int compressionThreshold) throws IOException {
        output.write(encodePacket(packet, compressionThreshold));
        output.flush();
    }

    public static byte[] encodePacket(byte[] packet, int compressionThreshold) throws IOException {
        validateCompressionThreshold(compressionThreshold);
        if (packet.length < 1 || packet.length > MAX_PACKET_SIZE) {
            throw new IOException("Invalid packet length: " + packet.length);
        }
        ByteArrayOutputStream frame = new ByteArrayOutputStream(packet.length + 16);
        if (compressionThreshold < 0) {
            frame.write(packet);
        } else if (packet.length < compressionThreshold) {
            writeVarInt(frame, 0);
            frame.write(packet);
        } else {
            writeVarInt(frame, packet.length);
            frame.write(compress(packet));
        }
        if (frame.size() > MAX_PACKET_SIZE) {
            throw new IOException("Framed packet is too large: " + frame.size());
        }

        ByteArrayOutputStream encoded = new ByteArrayOutputStream(frame.size() + 5);
        writeVarInt(encoded, frame.size());
        frame.writeTo(encoded);
        return encoded.toByteArray();
    }

    private static byte[] decodeCompressedFrame(byte[] frame, int threshold) throws IOException {
        DataInputStream input = new DataInputStream(new java.io.ByteArrayInputStream(frame));
        int uncompressedLength = readVarInt(input);
        int compressedLength = input.available();
        if (uncompressedLength == 0) {
            if (compressedLength < 1 || compressedLength >= threshold) {
                throw new IOException("Invalid uncompressed packet size: " + compressedLength);
            }
            return input.readAllBytes();
        }
        if (uncompressedLength < 0 || uncompressedLength > MAX_PACKET_SIZE
                || uncompressedLength < threshold || compressedLength < 1) {
            throw new IOException("Invalid compressed packet lengths");
        }

        byte[] compressed = input.readAllBytes();
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream result = new ByteArrayOutputStream(uncompressedLength);
            byte[] buffer = new byte[8192];
            while (!inflater.finished()) {
                int count;
                try {
                    count = inflater.inflate(buffer);
                } catch (DataFormatException exception) {
                    throw new IOException("Invalid zlib-compressed packet", exception);
                }
                if (count > 0) {
                    if (result.size() + count > uncompressedLength) {
                        throw new IOException("Decompressed packet exceeds its declared size");
                    }
                    result.write(buffer, 0, count);
                } else if (inflater.needsDictionary() || inflater.needsInput()) {
                    throw new IOException("Truncated zlib-compressed packet");
                } else {
                    throw new IOException("Unable to decompress packet");
                }
            }
            if (result.size() != uncompressedLength || inflater.getRemaining() != 0) {
                throw new IOException("Decompressed packet size does not match its declaration");
            }
            return result.toByteArray();
        } finally {
            inflater.end();
        }
    }

    private static byte[] compress(byte[] packet) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            deflater.setInput(packet);
            deflater.finish();
            ByteArrayOutputStream output = new ByteArrayOutputStream(packet.length);
            byte[] buffer = new byte[8192];
            while (!deflater.finished()) {
                int count = deflater.deflate(buffer);
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static void validateCompressionThreshold(int threshold) throws IOException {
        if (threshold < -1) {
            throw new IOException("Compression threshold must be -1 or non-negative");
        }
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
