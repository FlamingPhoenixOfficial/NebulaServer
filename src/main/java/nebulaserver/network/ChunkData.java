package nebulaserver.network;

import nebulaserver.world.FlatWorld;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * Builds the initial 26.4.1 chunk packets for the flat spawn area.
 */
final class ChunkData {
    static final int CHUNK_PACKET_ID = 0x2F;
    static final int CHUNK_BATCH_START_PACKET_ID = 0x0D;
    static final int CHUNK_BATCH_FINISHED_PACKET_ID = 0x0C;
    static final int SET_CHUNK_CACHE_CENTER_PACKET_ID = 0x61;
    static final int FORGET_LEVEL_CHUNK_PACKET_ID = 0x27;
    static final int BLOCK_UPDATE_PACKET_ID = 0x09;
    static final int BLOCK_CHANGED_ACK_PACKET_ID = 0x05;

    private static final int OVERWORLD_MIN_Y = -64;
    private static final int SECTION_COUNT = 24; // 384 blocks / 16
    private static final int GROUND_SECTION = 7; // y = 48..63, top block y = 63
    private static final int STONE_BLOCK_STATE_ID = 1;
    private static final int AIR_BLOCK_STATE_ID = 0;
    private static final int HEIGHTMAP_LONG_COUNT = 37; // ceil(256 / floor(64 / 9))
    private static final int HEIGHTMAP_VALUE = 128; // y = 64 relative to min_y = -64
    private static final int[] HEIGHTMAP_TYPES = {4, 1, 5};
    private static final int LIGHT_ARRAY_LENGTH = 2048;
    private static final int SKY_LIGHT_ARRAY_COUNT = 8; // sections 0..7
    private static final byte[] DARK_LIGHT = new byte[LIGHT_ARRAY_LENGTH];
    private static final byte[] GROUND_SKY_LIGHT = buildGroundSkyLight();
    private static final byte[] DARK_SKY_MASK = {(byte) 0xFF}; // sections 0..7
    private static final byte[] EMPTY_MASK = {};
    private static final long[] HEIGHTMAP_LONGS = buildHeightmap();

    private ChunkData() {
    }

    static byte[] setChunkCacheCenter(int chunkX, int chunkZ) throws IOException {
        ByteArrayOutputStream packet = packet(SET_CHUNK_CACHE_CENTER_PACKET_ID);
        PacketCodec.writeVarInt(packet, chunkX);
        PacketCodec.writeVarInt(packet, chunkZ);
        return packet.toByteArray();
    }

    static byte[] chunkBatchStart() throws IOException {
        return packet(CHUNK_BATCH_START_PACKET_ID).toByteArray();
    }

    static byte[] chunkBatchFinished(int batchSize) throws IOException {
        ByteArrayOutputStream packet = packet(CHUNK_BATCH_FINISHED_PACKET_ID);
        PacketCodec.writeVarInt(packet, batchSize);
        return packet.toByteArray();
    }

    static byte[] forgetChunk(int chunkX, int chunkZ) throws IOException {
        ByteArrayOutputStream packet = packet(FORGET_LEVEL_CHUNK_PACKET_ID);
        new DataOutputStream(packet).writeLong(((long) chunkZ << 32) | (chunkX & 0xFFFFFFFFL));
        return packet.toByteArray();
    }

    static byte[] blockUpdate(int x, int y, int z, int stateId) throws IOException {
        ByteArrayOutputStream packet = packet(BLOCK_UPDATE_PACKET_ID);
        DataOutputStream data = new DataOutputStream(packet);
        data.writeLong(FlatWorld.packBlockPos(x, y, z));
        PacketCodec.writeVarInt(packet, stateId);
        return packet.toByteArray();
    }

    static byte[] blockChangedAck(int sequence) throws IOException {
        ByteArrayOutputStream packet = packet(BLOCK_CHANGED_ACK_PACKET_ID);
        PacketCodec.writeVarInt(packet, sequence);
        return packet.toByteArray();
    }

    static byte[] chunkPacket(int chunkX, int chunkZ, int biomeId) throws IOException {
        ByteArrayOutputStream packet = packet(CHUNK_PACKET_ID);
        DataOutputStream data = new DataOutputStream(packet);
        data.writeInt(chunkX);
        data.writeInt(chunkZ);

        PacketCodec.writeVarInt(packet, HEIGHTMAP_TYPES.length);
        for (int type : HEIGHTMAP_TYPES) {
            PacketCodec.writeVarInt(packet, type);
            PacketCodec.writeVarInt(packet, HEIGHTMAP_LONGS.length);
            for (long value : HEIGHTMAP_LONGS) {
                data.writeLong(value);
            }
        }

        byte[] sections = encodeSections(biomeId);
        PacketCodec.writeVarInt(packet, sections.length);
        packet.write(sections);

        PacketCodec.writeVarInt(packet, 0); // block entities

        writeBitSet(packet, DARK_SKY_MASK);
        writeBitSet(packet, EMPTY_MASK);
        writeBitSet(packet, EMPTY_MASK);
        writeBitSet(packet, DARK_SKY_MASK);

        PacketCodec.writeVarInt(packet, SKY_LIGHT_ARRAY_COUNT);
        for (int index = 0; index < SKY_LIGHT_ARRAY_COUNT; index++) {
            byte[] light = index == GROUND_SECTION ? GROUND_SKY_LIGHT : DARK_LIGHT;
            PacketCodec.writeVarInt(packet, light.length);
            packet.write(light);
        }
        PacketCodec.writeVarInt(packet, 0); // block light arrays
        return packet.toByteArray();
    }

    private static byte[] encodeSections(int biomeId) throws IOException {
        ByteArrayOutputStream sections = new ByteArrayOutputStream(SECTION_COUNT * 8);
        DataOutputStream output = new DataOutputStream(sections);
        for (int section = 0; section < SECTION_COUNT; section++) {
            boolean stone = section == GROUND_SECTION;
            output.writeShort(stone ? 4096 : 0); // non-empty block count
            output.writeShort(0); // fluid count
            output.writeByte(0); // block states: single-valued palette
            PacketCodec.writeVarInt(sections, stone ? STONE_BLOCK_STATE_ID : AIR_BLOCK_STATE_ID);
            output.writeByte(0); // biomes: single-valued palette
            PacketCodec.writeVarInt(sections, biomeId);
        }
        return sections.toByteArray();
    }

    private static byte[] buildGroundSkyLight() {
        byte[] light = new byte[LIGHT_ARRAY_LENGTH];
        // Local y=15 is world y=63, the top of the stone floor. Two blocks
        // share each byte, so the last 128 bytes hold the 16x16 top layer.
        int topLayerStart = (15 * 256) / 2;
        for (int index = topLayerStart; index < light.length; index++) {
            light[index] = (byte) 0xFF;
        }
        return light;
    }

    private static long[] buildHeightmap() {
        long[] values = new long[HEIGHTMAP_LONG_COUNT];
        for (int column = 0; column < 256; column++) {
            int cell = column / 7;
            int shift = (column % 7) * 9;
            values[cell] |= ((long) HEIGHTMAP_VALUE & 0x1FFL) << shift;
        }
        return values;
    }

    private static void writeBitSet(ByteArrayOutputStream packet, byte[] bits) throws IOException {
        PacketCodec.writeVarInt(packet, bits.length);
        packet.write(bits);
    }

    private static ByteArrayOutputStream packet(int packetId) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PacketCodec.writeVarInt(output, packetId);
        return output;
    }
}
