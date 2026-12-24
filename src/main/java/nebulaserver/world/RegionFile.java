package nebulaserver.world;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Reads and writes Anvil region files (.mca). Each region holds up to 32x32 chunks
 * in 4 KiB sectors, with zlib-compressed NBT chunk data.
 */
final class RegionFile {
    static final int SECTOR_BYTES = 4096;
    static final int HEADER_BYTES = SECTOR_BYTES * 2;
    private static final int CHUNKS_PER_REGION = 1024;
    private static final int MAX_CHUNK_NBT_BYTES = 16 * 1024 * 1024;
    private static final int COMPRESSION_GZIP = 1;
    private static final int COMPRESSION_ZLIB = 2;
    private static final int COMPRESSION_NONE = 3;

    private RegionFile() {
    }

    static Map<Integer, byte[]> read(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length < HEADER_BYTES) {
            throw new IOException("Region file is shorter than its header");
        }
        Map<Integer, byte[]> chunks = new LinkedHashMap<>();
        for (int index = 0; index < CHUNKS_PER_REGION; index++) {
            int location = readInt(bytes, index * 4);
            if (location == 0) {
                continue;
            }
            int offset = location >>> 8;
            int sectorCount = location & 0xFF;
            long start = (long) offset * SECTOR_BYTES;
            if (offset < 2 || sectorCount == 0 || start + 5 > bytes.length) {
                throw new IOException("Invalid chunk location for slot " + index);
            }
            int dataLength = readInt(bytes, (int) start);
            int compression = bytes[(int) start + 4] & 0xFF;
            if (dataLength < 1 || dataLength > sectorCount * SECTOR_BYTES - 4
                    || start + 4 + dataLength > bytes.length) {
                throw new IOException("Invalid chunk length for slot " + index);
            }
            byte[] compressed = java.util.Arrays.copyOfRange(bytes, (int) start + 5, (int) start + 4 + dataLength);
            chunks.put(index, decompress(compressed, compression));
        }
        return chunks;
    }

    static void write(Path file, Map<Integer, byte[]> chunks) throws IOException {
        byte[] header = new byte[HEADER_BYTES];
        List<byte[]> sectors = new ArrayList<>();
        int nextSector = 2;
        int timestamp = (int) (System.currentTimeMillis() / 1000L);
        for (int index = 0; index < CHUNKS_PER_REGION; index++) {
            byte[] nbt = chunks.get(index);
            if (nbt == null) {
                continue;
            }
            byte[] compressed = compress(nbt);
            int length = compressed.length + 1;
            int sectorCount = (length + 4 + SECTOR_BYTES - 1) / SECTOR_BYTES;
            if (sectorCount > 0xFF) {
                throw new IOException("Chunk is too large for one region sector count");
            }
            if (nextSector + sectorCount > 0xFFFFFF) {
                throw new IOException("Region file is too large");
            }
            writeInt(header, index * 4, (nextSector << 8) | sectorCount);
            writeInt(header, SECTOR_BYTES + index * 4, timestamp);
            byte[] payload = new byte[sectorCount * SECTOR_BYTES];
            writeInt(payload, 0, length);
            payload[4] = COMPRESSION_ZLIB;
            System.arraycopy(compressed, 0, payload, 5, compressed.length);
            sectors.add(payload);
            nextSector += sectorCount;
        }

        int totalBytes = HEADER_BYTES + sectors.size() * SECTOR_BYTES;
        byte[] fileBytes = new byte[totalBytes];
        System.arraycopy(header, 0, fileBytes, 0, header.length);
        int position = HEADER_BYTES;
        for (byte[] payload : sectors) {
            System.arraycopy(payload, 0, fileBytes, position, payload.length);
            position += payload.length;
        }
        writeAtomically(file, fileBytes);
    }

    private static byte[] compress(byte[] data) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            deflater.setInput(data);
            deflater.finish();
            ByteArrayOutputStream output = new ByteArrayOutputStream(Math.max(64, data.length / 2));
            byte[] buffer = new byte[4096];
            while (!deflater.finished()) {
                int count = deflater.deflate(buffer);
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] decompress(byte[] data, int compression) throws IOException {
        return switch (compression) {
            case COMPRESSION_GZIP -> readLimited(new GZIPInputStream(new ByteArrayInputStream(data)));
            case COMPRESSION_ZLIB -> readLimited(new InflaterInputStream(new ByteArrayInputStream(data)));
            case COMPRESSION_NONE -> {
                if (data.length > MAX_CHUNK_NBT_BYTES) {
                    throw new IOException("Chunk data is too large");
                }
                yield data;
            }
            default -> throw new IOException("Unsupported chunk compression type: " + compression);
        };
    }

    private static byte[] readLimited(InputStream input) throws IOException {
        try (input) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_CHUNK_NBT_BYTES) {
                    throw new IOException("Chunk data is too large");
                }
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static int readInt(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24)
                | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8)
                | (bytes[offset + 3] & 0xFF);
    }

    private static void writeInt(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value >>> 24);
        bytes[offset + 1] = (byte) (value >>> 16);
        bytes[offset + 2] = (byte) (value >>> 8);
        bytes[offset + 3] = (byte) value;
    }

    private static void writeAtomically(Path file, byte[] data) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temp, data, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
