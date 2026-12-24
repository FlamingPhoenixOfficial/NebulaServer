package nebulaserver.network;

import nebulaserver.nbt.NbtCodec;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Builds clientbound play packets for player lists, player entities, movement, and chat.
 */
final class PlayPackets {
    private static final int CLIENTBOUND_ADD_ENTITY = 0x01;
    private static final int CLIENTBOUND_MOVE_ENTITY_POS = 0x37;
    private static final int CLIENTBOUND_MOVE_ENTITY_POS_ROT = 0x38;
    private static final int CLIENTBOUND_MOVE_ENTITY_ROT = 0x3A;
    private static final int CLIENTBOUND_PLAYER_INFO_REMOVE = 0x47;
    private static final int CLIENTBOUND_PLAYER_INFO_UPDATE = 0x48;
    private static final int CLIENTBOUND_REMOVE_ENTITIES = 0x4F;
    private static final int CLIENTBOUND_ROTATE_HEAD = 0x56;
    private static final int CLIENTBOUND_SYSTEM_CHAT = 0x7D;
    private static final int CLIENTBOUND_TELEPORT_ENTITY = 0x81;

    private static final int ALL_PLAYER_INFO_ACTIONS = 0xFF;
    private static final double DELTA_SCALE = 4096.0;

    private PlayPackets() {
    }

    static byte[] playerInfoUpdate(List<PlayerListEntry> entries) throws IOException {
        if (entries.isEmpty() || entries.size() > 1024) {
            throw new IOException("Invalid player list entry count: " + entries.size());
        }
        ByteArrayOutputStream output = packet(CLIENTBOUND_PLAYER_INFO_UPDATE);
        output.write(ALL_PLAYER_INFO_ACTIONS);
        PacketCodec.writeVarInt(output, entries.size());
        for (PlayerListEntry entry : entries) {
            writeUuid(output, entry.id());
            writeString(output, entry.name(), 16, "player name");
            writeProfileProperties(output, entry.properties());
            output.write(0); // no chat session
            PacketCodec.writeVarInt(output, 0); // survival game mode
            output.write(1); // listed
            PacketCodec.writeVarInt(output, 0); // latency
            output.write(0); // no custom display name
            PacketCodec.writeVarInt(output, 0); // list order
            output.write(1); // show hat layer
        }
        return output.toByteArray();
    }

    static byte[] playerInfoRemove(UUID playerId) throws IOException {
        ByteArrayOutputStream output = packet(CLIENTBOUND_PLAYER_INFO_REMOVE);
        PacketCodec.writeVarInt(output, 1);
        writeUuid(output, playerId);
        return output.toByteArray();
    }

    static byte[] addPlayerEntity(int entityId, UUID playerId, double x, double y, double z,
                                  float yaw, float pitch, int entityTypeId) throws IOException {
        ByteArrayOutputStream output = packet(CLIENTBOUND_ADD_ENTITY);
        PacketCodec.writeVarInt(output, entityId);
        writeUuid(output, playerId);
        PacketCodec.writeVarInt(output, entityTypeId);
        DataOutputStream data = new DataOutputStream(output);
        data.writeDouble(x);
        data.writeDouble(y);
        data.writeDouble(z);
        output.write(0); // low precision zero movement vector
        data.writeByte(packDegrees(pitch));
        data.writeByte(packDegrees(yaw));
        data.writeByte(packDegrees(yaw));
        PacketCodec.writeVarInt(output, 0); // entity data
        return output.toByteArray();
    }

    static byte[] removeEntities(int entityId) throws IOException {
        ByteArrayOutputStream output = packet(CLIENTBOUND_REMOVE_ENTITIES);
        PacketCodec.writeVarInt(output, 1);
        PacketCodec.writeVarInt(output, entityId);
        return output.toByteArray();
    }

    static boolean canEncodeMoveDelta(double dx, double dy, double dz) {
        return fitsShort(dx) && fitsShort(dy) && fitsShort(dz);
    }

    static byte[] moveEntityPos(int entityId, double dx, double dy, double dz, boolean onGround)
            throws IOException {
        ByteArrayOutputStream output = packet(CLIENTBOUND_MOVE_ENTITY_POS);
        writeMoveStart(output, entityId, dx, dy, dz, onGround);
        return output.toByteArray();
    }

    static byte[] moveEntityPosRot(int entityId, double dx, double dy, double dz,
                                   float yaw, float pitch, boolean onGround) throws IOException {
        ByteArrayOutputStream output = packet(CLIENTBOUND_MOVE_ENTITY_POS_ROT);
        writeMoveStart(output, entityId, dx, dy, dz, onGround);
        DataOutputStream data = new DataOutputStream(output);
        data.writeByte(packDegrees(yaw));
        data.writeByte(packDegrees(pitch));
        return output.toByteArray();
    }

    static byte[] moveEntityRot(int entityId, float yaw, float pitch, boolean onGround)
            throws IOException {
        ByteArrayOutputStream output = packet(CLIENTBOUND_MOVE_ENTITY_ROT);
        PacketCodec.writeVarInt(output, entityId);
        output.write(onGround ? 1 : 0);
        DataOutputStream data = new DataOutputStream(output);
        data.writeByte(packDegrees(yaw));
        data.writeByte(packDegrees(pitch));
        return output.toByteArray();
    }

    static byte[] rotateHead(int entityId, float yaw) throws IOException {
        ByteArrayOutputStream output = packet(CLIENTBOUND_ROTATE_HEAD);
        PacketCodec.writeVarInt(output, entityId);
        output.write(packDegrees(yaw));
        return output.toByteArray();
    }

    static byte[] teleportEntity(int entityId, double x, double y, double z,
                                 float yaw, float pitch, boolean onGround) throws IOException {
        ByteArrayOutputStream output = packet(CLIENTBOUND_TELEPORT_ENTITY);
        PacketCodec.writeVarInt(output, entityId);
        DataOutputStream data = new DataOutputStream(output);
        data.writeDouble(x);
        data.writeDouble(y);
        data.writeDouble(z);
        data.writeDouble(0.0);
        data.writeDouble(0.0);
        data.writeDouble(0.0);
        data.writeFloat(yaw);
        data.writeFloat(pitch);
        data.writeInt(0); // no relative fields
        output.write(onGround ? 1 : 0);
        return output.toByteArray();
    }

    static byte[] systemChat(String text) throws IOException {
        ByteArrayOutputStream output = packet(CLIENTBOUND_SYSTEM_CHAT);
        output.write(NbtCodec.writeAnonymous(Map.of("text", text)));
        output.write(0); // not an overlay message
        return output.toByteArray();
    }

    private static void writeMoveStart(ByteArrayOutputStream output, int entityId, double dx, double dy,
                                       double dz, boolean onGround) throws IOException {
        PacketCodec.writeVarInt(output, entityId);
        PacketCodec.writeVarInt(output, onGround ? 1 : 0);
        DataOutputStream data = new DataOutputStream(output);
        data.writeShort(quantizeDelta(dx));
        data.writeShort(quantizeDelta(dy));
        data.writeShort(quantizeDelta(dz));
    }

    private static boolean fitsShort(double delta) {
        long quantized = Math.round(delta * DELTA_SCALE);
        return quantized >= Short.MIN_VALUE && quantized <= Short.MAX_VALUE;
    }

    private static int quantizeDelta(double delta) {
        return (int) Math.round(delta * DELTA_SCALE);
    }

    private static void writeProfileProperties(ByteArrayOutputStream output, List<GameProfile.Property> properties)
            throws IOException {
        if (properties.size() > 16) {
            throw new IOException("Too many profile properties");
        }
        PacketCodec.writeVarInt(output, properties.size());
        for (GameProfile.Property property : properties) {
            writeString(output, property.name(), 64, "profile property name");
            writeString(output, property.value(), 32_767, "profile property value");
            if (property.signature() == null) {
                output.write(0);
            } else {
                output.write(1);
                writeString(output, property.signature(), 1024, "profile property signature");
            }
        }
    }

    private static ByteArrayOutputStream packet(int packetId) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PacketCodec.writeVarInt(output, packetId);
        return output;
    }

    private static void writeUuid(ByteArrayOutputStream output, UUID uuid) throws IOException {
        DataOutputStream data = new DataOutputStream(output);
        data.writeLong(uuid.getMostSignificantBits());
        data.writeLong(uuid.getLeastSignificantBits());
    }

    private static void writeString(ByteArrayOutputStream output, String value, int maxBytes, String field)
            throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IOException(field + " is too long");
        }
        PacketCodec.writeVarInt(output, bytes.length);
        output.write(bytes);
    }

    private static byte packDegrees(float degrees) {
        return (byte) (int) Math.floor(degrees * 256.0F / 360.0F);
    }

    record PlayerListEntry(UUID id, String name, List<GameProfile.Property> properties) {
    }
}
