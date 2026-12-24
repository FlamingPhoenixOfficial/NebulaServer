package nebulaserver.network;

import nebulaserver.world.FlatWorld;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;

public final class ChunkDataTest {
    private static final int BIOME_ID = 42;

    private ChunkDataTest() {
    }

    public static void run() throws IOException {
        verifyBatchPackets();
        verifyChunkPacket();
        verifyBlockAndChunkUpdatePackets();
    }

    private static void verifyBatchPackets() throws IOException {
        DataInputStream center = packetInput(ChunkData.setChunkCacheCenter(0, 0));
        assertVarInt(center, 0x61, "Set Chunk Cache Center packet ID");
        assertVarInt(center, 0, "center x");
        assertVarInt(center, 0, "center z");
        assertEmpty(center, "Set Chunk Cache Center");

        DataInputStream start = packetInput(ChunkData.chunkBatchStart());
        assertVarInt(start, 0x0D, "Chunk Batch Start packet ID");
        assertEmpty(start, "Chunk Batch Start");

        DataInputStream finished = packetInput(ChunkData.chunkBatchFinished(9));
        assertVarInt(finished, 0x0C, "Chunk Batch Finished packet ID");
        assertVarInt(finished, 9, "batch size");
        assertEmpty(finished, "Chunk Batch Finished");
    }

    private static void verifyChunkPacket() throws IOException {
        DataInputStream packet = packetInput(ChunkData.chunkPacket(3, -2, BIOME_ID));
        assertVarInt(packet, 0x2F, "Level Chunk With Light packet ID");
        if (packet.readInt() != 3 || packet.readInt() != -2) {
            throw new AssertionError("Chunk coordinates were not encoded correctly");
        }

        int heightmapCount = PacketCodec.readVarInt(packet);
        assertInt(heightmapCount, 3, "heightmap count");
        int[] expectedTypes = {4, 1, 5};
        for (int heightmap = 0; heightmap < heightmapCount; heightmap++) {
            assertInt(PacketCodec.readVarInt(packet), expectedTypes[heightmap], "heightmap type");
            int longCount = PacketCodec.readVarInt(packet);
            assertInt(longCount, 37, "heightmap long count");
            long[] values = new long[longCount];
            for (int index = 0; index < longCount; index++) {
                values[index] = packet.readLong();
            }
            for (int column = 0; column < 256; column++) {
                int cell = column / 7;
                int shift = (column % 7) * 9;
                int height = (int) ((values[cell] >>> shift) & 0x1FFL);
                assertInt(height, 128, "heightmap column " + column);
            }
        }

        int sectionBytes = PacketCodec.readVarInt(packet);
        byte[] sections = new byte[sectionBytes];
        packet.readFully(sections);
        DataInputStream sectionData = new DataInputStream(new ByteArrayInputStream(sections));
        for (int section = 0; section < 24; section++) {
            int nonEmpty = sectionData.readUnsignedShort();
            assertInt(nonEmpty, section == 7 ? 4096 : 0, "section " + section + " non-empty count");
            assertInt(sectionData.readUnsignedShort(), 0, "section " + section + " fluid count");
            assertInt(sectionData.readUnsignedByte(), 0, "section " + section + " block palette bits");
            assertInt(PacketCodec.readVarInt(sectionData), section == 7 ? 1 : 0,
                    "section " + section + " block state");
            assertInt(sectionData.readUnsignedByte(), 0, "section " + section + " biome palette bits");
            assertInt(PacketCodec.readVarInt(sectionData), BIOME_ID, "section " + section + " biome");
        }
        assertEmpty(sectionData, "section data");

        assertInt(PacketCodec.readVarInt(packet), 0, "block entity count");

        assertMask(packet, 0xFF, "sky mask");
        assertMask(packet, 0, "block mask");
        assertMask(packet, 0, "empty sky mask");
        assertMask(packet, 0xFF, "empty block mask");

        int skyArrays = PacketCodec.readVarInt(packet);
        assertInt(skyArrays, 8, "sky light array count");
        byte[] light = new byte[2048];
        for (int index = 0; index < skyArrays; index++) {
            int length = PacketCodec.readVarInt(packet);
            assertInt(length, 2048, "sky light array length");
            packet.readFully(light);
            if (index == 7) {
                for (int byteIndex = 0; byteIndex < light.length; byteIndex++) {
                    int expected = byteIndex >= 1920 ? 0xFF : 0;
                    assertInt(light[byteIndex] & 0xFF, expected,
                            "ground sky light byte " + byteIndex);
                }
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        assertInt(skyLight(light, x, 15, z), 15,
                                "sky light at world y=63 (" + x + ", " + z + ")");
                        assertInt(skyLight(light, x, 14, z), 0,
                                "sky light below world y=63 (" + x + ", " + z + ")");
                    }
                }
            } else {
                for (byte value : light) {
                    if (value != 0) {
                        throw new AssertionError("Expected dark sky light array for section " + index);
                    }
                }
            }
        }
        assertInt(PacketCodec.readVarInt(packet), 0, "block light array count");
        assertEmpty(packet, "Level Chunk With Light");
    }

    private static void verifyBlockAndChunkUpdatePackets() throws IOException {
        DataInputStream update = packetInput(ChunkData.blockUpdate(-12, 63, 34, 1));
        assertVarInt(update, 0x09, "Block Update packet ID");
        long packed = update.readLong();
        assertInt(FlatWorld.blockX(packed), -12, "block update x");
        assertInt(FlatWorld.blockY(packed), 63, "block update y");
        assertInt(FlatWorld.blockZ(packed), 34, "block update z");
        assertVarInt(update, 1, "block update state");
        assertEmpty(update, "Block Update");

        DataInputStream forget = packetInput(ChunkData.forgetChunk(-3, 5));
        assertVarInt(forget, 0x27, "Forget Level Chunk packet ID");
        long chunk = forget.readLong();
        assertInt((int) chunk, -3, "forget chunk x");
        assertInt((int) (chunk >> 32), 5, "forget chunk z");
        assertEmpty(forget, "Forget Level Chunk");

        DataInputStream ack = packetInput(ChunkData.blockChangedAck(42));
        assertVarInt(ack, 0x05, "Block Changed Ack packet ID");
        assertVarInt(ack, 42, "block changed sequence");
        assertEmpty(ack, "Block Changed Ack");
    }

    private static int skyLight(byte[] light, int x, int y, int z) {
        int blockIndex = x + z * 16 + y * 256;
        int value = light[blockIndex / 2] & 0xFF;
        return (blockIndex & 1) == 0 ? value & 0x0F : value >>> 4;
    }

    private static void assertMask(DataInputStream packet, int expectedByte, String field) throws IOException {
        int length = PacketCodec.readVarInt(packet);
        if (length == 0) {
            assertInt(expectedByte, 0, field);
            return;
        }
        assertInt(length, 1, field + " length");
        assertInt(packet.readUnsignedByte(), expectedByte, field);
    }

    private static DataInputStream packetInput(byte[] packet) {
        return LoginTestSupport.packetInput(packet);
    }

    private static void assertVarInt(DataInputStream input, int expected, String field) throws IOException {
        assertInt(PacketCodec.readVarInt(input), expected, field);
    }

    private static void assertInt(int actual, int expected, String field) {
        if (actual != expected) {
            throw new AssertionError(field + " expected " + expected + " but was " + actual);
        }
    }

    private static void assertEmpty(DataInputStream input, String packet) throws IOException {
        if (input.available() != 0) {
            throw new AssertionError(packet + " has " + input.available() + " unexpected trailing bytes");
        }
    }
}
