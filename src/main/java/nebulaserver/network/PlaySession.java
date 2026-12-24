package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;
import nebulaserver.world.FlatWorld;
import nebulaserver.world.PlayerState;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Handles one player in the play state: movement, chunk loading, and block changes.
 */
final class PlaySession {
    private static final int SERVERBOUND_ACCEPT_TELEPORTATION = 0x00;
    private static final int SERVERBOUND_CHAT = 0x09;
    private static final int SERVERBOUND_CHUNK_BATCH_RECEIVED = 0x0B;
    private static final int SERVERBOUND_KEEP_ALIVE = 0x1C;
    private static final int SERVERBOUND_MOVE_PLAYER_POS = 0x1E;
    private static final int SERVERBOUND_MOVE_PLAYER_POS_ROT = 0x1F;
    private static final int SERVERBOUND_MOVE_PLAYER_ROT = 0x20;
    private static final int SERVERBOUND_MOVE_PLAYER_STATUS_ONLY = 0x21;
    private static final int SERVERBOUND_PLAYER_ACTION = 0x29;
    private static final int SERVERBOUND_USE_ITEM_ON = 0x42;

    private static final int ACTION_START_DESTROY_BLOCK = 0;
    private static final int ACTION_STOP_DESTROY_BLOCK = 3;
    private static final int[] DIRECTION_X = {0, 0, 0, 0, -1, 1};
    private static final int[] DIRECTION_Y = {-1, 1, 0, 0, 0, 0};
    private static final int[] DIRECTION_Z = {0, 0, -1, 1, 0, 0};

    private final StatusServer server;
    private final ClientConnection connection;
    private final GameData gameData;
    private final FlatWorld world;
    private final int viewDistance;
    private final int entityId;
    private final GameProfile profile;
    private final Set<Long> loadedChunks = new HashSet<>();
    private int centerChunkX = Integer.MIN_VALUE;
    private int centerChunkZ = Integer.MIN_VALUE;
    private double x;
    private double y;
    private double z;
    private float yaw;
    private float pitch;
    private boolean onGround;

    PlaySession(StatusServer server, ClientConnection connection, GameData gameData,
                ServerConfig config, FlatWorld world, int entityId, GameProfile profile,
                PlayerState initial) {
        this.server = server;
        this.connection = connection;
        this.gameData = gameData;
        this.world = world;
        this.viewDistance = config.viewDistance();
        this.entityId = entityId;
        this.profile = profile;
        this.x = initial.x();
        this.y = initial.y();
        this.z = initial.z();
        this.yaw = initial.yaw();
        this.pitch = initial.pitch();
        this.onGround = initial.onGround();
    }

    int entityId() {
        return entityId;
    }

    GameProfile profile() {
        return profile;
    }

    synchronized PlayerState snapshot() {
        return new PlayerState(x, y, z, yaw, pitch, onGround);
    }

    synchronized void sendPacket(byte[] packet) throws IOException {
        connection.send(packet);
    }

    synchronized void sendInitialChunks() throws IOException {
        centerChunkX = Math.floorDiv((int) Math.floor(x), 16);
        centerChunkZ = Math.floorDiv((int) Math.floor(z), 16);
        List<ChunkPosition> chunks = chunksAround(centerChunkX, centerChunkZ);
        connection.send(ChunkData.setChunkCacheCenter(centerChunkX, centerChunkZ));
        sendChunkBatch(chunks);
        loadedChunks.clear();
        for (ChunkPosition chunk : chunks) {
            loadedChunks.add(chunk.key());
        }
    }

    synchronized void sendBlockUpdateIfLoaded(int x, int y, int z, byte[] packet) throws IOException {
        int chunkX = Math.floorDiv(x, 16);
        int chunkZ = Math.floorDiv(z, 16);
        if (loadedChunks.contains(chunkKey(chunkX, chunkZ))) {
            connection.send(packet);
        }
    }

    void close() throws IOException {
        connection.close();
    }

    void handlePlay() throws IOException {
        while (true) {
            byte[] packet = connection.readPacket();
            if (packet == null) {
                return;
            }
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(packet));
            int id = PacketCodec.readVarInt(input);
            switch (id) {
                case SERVERBOUND_ACCEPT_TELEPORTATION -> {
                    int teleportId = PacketCodec.readVarInt(input);
                    if (teleportId < 0) {
                        throw new IOException("Teleport id must not be negative");
                    }
                    if (input.available() != 32) {
                        throw new IOException("Invalid accept teleportation packet");
                    }
                    double newX = input.readDouble();
                    double newY = input.readDouble();
                    double newZ = input.readDouble();
                    float newYaw = input.readFloat();
                    float newPitch = input.readFloat();
                    validatePosition(newX, newY, newZ);
                    validateRotation(newYaw, newPitch);
                    requireEmpty(input, "Accept Teleportation");
                    yaw = newYaw;
                    pitch = newPitch;
                    movePlayer(newX, newY, newZ);
                }
                case SERVERBOUND_CHAT -> handleChat(input);
                case SERVERBOUND_CHUNK_BATCH_RECEIVED -> {
                    if (input.available() != Float.BYTES) {
                        throw new IOException("Invalid chunk batch received packet");
                    }
                    float desiredChunksPerTick = input.readFloat();
                    if (!Float.isFinite(desiredChunksPerTick)) {
                        throw new IOException("Invalid desired chunks per tick value");
                    }
                    requireEmpty(input, "Chunk Batch Received");
                }
                case SERVERBOUND_KEEP_ALIVE -> {
                    if (input.available() != Long.BYTES) {
                        throw new IOException("Keep-alive response must contain one long");
                    }
                    connection.acknowledgeKeepAlive(input.readLong());
                }
                case SERVERBOUND_MOVE_PLAYER_POS -> handleMovePlayerPos(input);
                case SERVERBOUND_MOVE_PLAYER_POS_ROT -> handleMovePlayerPosRot(input);
                case SERVERBOUND_MOVE_PLAYER_ROT -> handleMovePlayerRot(input);
                case SERVERBOUND_MOVE_PLAYER_STATUS_ONLY -> handleMovePlayerStatus(input);
                case SERVERBOUND_PLAYER_ACTION -> handlePlayerAction(input);
                case SERVERBOUND_USE_ITEM_ON -> handleUseItemOn(input);
                default -> {
                    // Unknown or unsupported play packets are ignored.
                }
            }
        }
    }

    private void handleMovePlayerPos(DataInputStream input) throws IOException {
        if (input.available() != 25) {
            throw new IOException("Invalid move player position packet");
        }
        double newX = input.readDouble();
        double newY = input.readDouble();
        double newZ = input.readDouble();
        int flags = input.readUnsignedByte();
        validatePosition(newX, newY, newZ);
        requireEmpty(input, "Move Player Position");
        double oldX = x;
        double oldY = y;
        double oldZ = z;
        onGround = (flags & 1) != 0;
        movePlayer(newX, newY, newZ);
        broadcastPositionMove(oldX, oldY, oldZ, newX, newY, newZ, false);
    }

    private void handleMovePlayerPosRot(DataInputStream input) throws IOException {
        if (input.available() != 33) {
            throw new IOException("Invalid move player position and rotation packet");
        }
        double newX = input.readDouble();
        double newY = input.readDouble();
        double newZ = input.readDouble();
        float newYaw = input.readFloat();
        float newPitch = input.readFloat();
        int flags = input.readUnsignedByte();
        validatePosition(newX, newY, newZ);
        validateRotation(newYaw, newPitch);
        requireEmpty(input, "Move Player Position and Rotation");
        double oldX = x;
        double oldY = y;
        double oldZ = z;
        yaw = newYaw;
        pitch = newPitch;
        onGround = (flags & 1) != 0;
        movePlayer(newX, newY, newZ);
        broadcastPositionMove(oldX, oldY, oldZ, newX, newY, newZ, true);
    }

    private void handleMovePlayerRot(DataInputStream input) throws IOException {
        if (input.available() != 9) {
            throw new IOException("Invalid move player rotation packet");
        }
        float newYaw = input.readFloat();
        float newPitch = input.readFloat();
        int flags = input.readUnsignedByte();
        validateRotation(newYaw, newPitch);
        requireEmpty(input, "Move Player Rotation");
        yaw = newYaw;
        pitch = newPitch;
        onGround = (flags & 1) != 0;
        server.broadcastEntityMove(this,
                PlayPackets.moveEntityRot(entityId, yaw, pitch, onGround),
                PlayPackets.rotateHead(entityId, yaw));
    }

    private void handleMovePlayerStatus(DataInputStream input) throws IOException {
        if (input.available() != 1) {
            throw new IOException("Invalid move player status packet");
        }
        onGround = (input.readUnsignedByte() & 1) != 0;
        requireEmpty(input, "Move Player Status");
    }

    private void handleChat(DataInputStream input) throws IOException {
        String message = readChatMessage(input);
        input.readLong(); // timestamp
        input.readLong(); // salt
        if (input.readBoolean()) {
            input.skipNBytes(256); // signed message signature
        }
        int lastSeenOffset = PacketCodec.readVarInt(input);
        if (lastSeenOffset < 0) {
            throw new IOException("Invalid last-seen message offset: " + lastSeenOffset);
        }
        input.skipNBytes(3); // 20-bit acknowledged message bitset
        input.skipNBytes(1); // checksum
        requireEmpty(input, "Chat");
        if (message.isEmpty()) {
            throw new IOException("Chat message must not be empty");
        }
        server.broadcastChat("<" + profile.name() + "> " + message);
    }

    private void broadcastPositionMove(double oldX, double oldY, double oldZ, double newX, double newY,
                                       double newZ, boolean includeRotation) throws IOException {
        double dx = newX - oldX;
        double dy = newY - oldY;
        double dz = newZ - oldZ;
        if (PlayPackets.canEncodeMoveDelta(dx, dy, dz)) {
            byte[] packet = includeRotation
                    ? PlayPackets.moveEntityPosRot(entityId, dx, dy, dz, yaw, pitch, onGround)
                    : PlayPackets.moveEntityPos(entityId, dx, dy, dz, onGround);
            if (includeRotation) {
                server.broadcastEntityMove(this, packet, PlayPackets.rotateHead(entityId, yaw));
            } else {
                server.broadcastEntityMove(this, packet);
            }
        } else {
            server.broadcastEntityMove(this,
                    PlayPackets.teleportEntity(entityId, newX, newY, newZ, yaw, pitch, onGround),
                    PlayPackets.rotateHead(entityId, yaw));
        }
    }

    private void handlePlayerAction(DataInputStream input) throws IOException {
        int action = PacketCodec.readVarInt(input);
        long blockPos = input.readLong();
        int direction = input.readUnsignedByte();
        int sequence = PacketCodec.readVarInt(input);
        requireEmpty(input, "Player Action");
        if (action < 0 || action > 9) {
            throw new IOException("Unknown player action: " + action);
        }
        if (direction > 5) {
            throw new IOException("Invalid block direction: " + direction);
        }
        if (action == ACTION_START_DESTROY_BLOCK || action == ACTION_STOP_DESTROY_BLOCK) {
            breakBlock(FlatWorld.blockX(blockPos), FlatWorld.blockY(blockPos), FlatWorld.blockZ(blockPos));
        }
        connection.send(ChunkData.blockChangedAck(sequence));
    }

    private void handleUseItemOn(DataInputStream input) throws IOException {
        int hand = PacketCodec.readVarInt(input);
        if (hand < 0 || hand > 1) {
            throw new IOException("Invalid hand: " + hand);
        }
        long blockPos = input.readLong();
        int direction = PacketCodec.readVarInt(input);
        if (direction < 0 || direction > 5) {
            throw new IOException("Invalid block direction: " + direction);
        }
        float cursorX = input.readFloat();
        float cursorY = input.readFloat();
        float cursorZ = input.readFloat();
        if (!Float.isFinite(cursorX) || !Float.isFinite(cursorY) || !Float.isFinite(cursorZ)) {
            throw new IOException("Invalid block cursor");
        }
        input.readBoolean(); // inside block
        input.readBoolean(); // world border hit
        int sequence = PacketCodec.readVarInt(input);
        requireEmpty(input, "Use Item On");

        int targetX = FlatWorld.blockX(blockPos) + DIRECTION_X[direction];
        int targetY = FlatWorld.blockY(blockPos) + DIRECTION_Y[direction];
        int targetZ = FlatWorld.blockZ(blockPos) + DIRECTION_Z[direction];
        placeBlock(targetX, targetY, targetZ);
        connection.send(ChunkData.blockChangedAck(sequence));
    }

    private void breakBlock(int blockX, int blockY, int blockZ) throws IOException {
        if (FlatWorld.isInWorld(blockX, blockY, blockZ)
                && world.breakIfStone(blockX, blockY, blockZ)) {
            server.broadcastBlockUpdate(blockX, blockY, blockZ, FlatWorld.AIR);
        }
    }

    private void placeBlock(int blockX, int blockY, int blockZ) throws IOException {
        if (FlatWorld.isInWorld(blockX, blockY, blockZ)
                && world.placeIfAir(blockX, blockY, blockZ)) {
            server.broadcastBlockUpdate(blockX, blockY, blockZ, FlatWorld.STONE);
        }
    }

    private void movePlayer(double newX, double newY, double newZ) throws IOException {
        x = newX;
        y = newY;
        z = newZ;
        int chunkX = Math.floorDiv((int) Math.floor(x), 16);
        int chunkZ = Math.floorDiv((int) Math.floor(z), 16);
        updateChunksForPosition(chunkX, chunkZ);
    }

    private static String readChatMessage(DataInputStream input) throws IOException {
        int length = PacketCodec.readVarInt(input);
        if (length < 0 || length > 1024 || length > input.available()) {
            throw new IOException("Invalid chat message length: " + length);
        }
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        String message = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        if (message.codePointCount(0, message.length()) > 256) {
            throw new IOException("Chat message is too long");
        }
        for (int index = 0; index < message.length(); index++) {
            char character = message.charAt(index);
            if (character < 0x20 || character == 0x7F) {
                throw new IOException("Chat message contains a control character");
            }
        }
        return message;
    }

    private synchronized void updateChunksForPosition(int chunkX, int chunkZ) throws IOException {
        if (chunkX == centerChunkX && chunkZ == centerChunkZ) {
            return;
        }
        centerChunkX = chunkX;
        centerChunkZ = chunkZ;
        List<ChunkPosition> desired = chunksAround(chunkX, chunkZ);
        Set<Long> desiredKeys = new HashSet<>();
        for (ChunkPosition chunk : desired) {
            desiredKeys.add(chunk.key());
        }

        List<ChunkPosition> forgotten = new ArrayList<>();
        for (long key : loadedChunks) {
            if (!desiredKeys.contains(key)) {
                forgotten.add(new ChunkPosition((int) key, (int) (key >>> 32)));
            }
        }
        List<ChunkPosition> added = new ArrayList<>();
        for (ChunkPosition chunk : desired) {
            if (!loadedChunks.contains(chunk.key())) {
                added.add(chunk);
            }
        }

        connection.send(ChunkData.setChunkCacheCenter(chunkX, chunkZ));
        for (ChunkPosition chunk : forgotten) {
            connection.send(ChunkData.forgetChunk(chunk.x, chunk.z));
        }
        sendChunkBatch(added);
        for (ChunkPosition chunk : forgotten) {
            loadedChunks.remove(chunk.key());
        }
        for (ChunkPosition chunk : added) {
            loadedChunks.add(chunk.key());
        }
    }

    private void sendChunkBatch(List<ChunkPosition> chunks) throws IOException {
        if (chunks.isEmpty()) {
            return;
        }
        connection.send(ChunkData.chunkBatchStart());
        for (ChunkPosition chunk : chunks) {
            connection.send(ChunkData.chunkPacket(chunk.x, chunk.z, gameData.plainsBiomeId()));
        }
        connection.send(ChunkData.chunkBatchFinished(chunks.size()));
        for (ChunkPosition chunk : chunks) {
            for (FlatWorld.Change change : world.changesInChunk(chunk.x, chunk.z)) {
                connection.send(ChunkData.blockUpdate(change.x(), change.y(), change.z(), change.state()));
            }
        }
    }

    private List<ChunkPosition> chunksAround(int chunkX, int chunkZ) {
        List<ChunkPosition> chunks = new ArrayList<>();
        for (int z = chunkZ - viewDistance; z <= chunkZ + viewDistance; z++) {
            for (int x = chunkX - viewDistance; x <= chunkX + viewDistance; x++) {
                chunks.add(new ChunkPosition(x, z));
            }
        }
        return chunks;
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkZ << 32) | (chunkX & 0xFFFFFFFFL);
    }

    private static void validatePosition(double x, double y, double z) throws IOException {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || Math.abs(x) > 30_000_000.0 || Math.abs(z) > 30_000_000.0
                || y < FlatWorld.MIN_Y - 64 || y > FlatWorld.MAX_Y + 64) {
            throw new IOException("Invalid player position");
        }
    }

    private static void validateRotation(float yaw, float pitch) throws IOException {
        if (!Float.isFinite(yaw) || !Float.isFinite(pitch)) {
            throw new IOException("Invalid player rotation");
        }
    }

    private static void requireEmpty(DataInputStream input, String packet) throws IOException {
        if (input.available() != 0) {
            throw new IOException(packet + " has unexpected trailing data");
        }
    }

    private record ChunkPosition(int x, int z) {
        private long key() {
            return chunkKey(x, z);
        }
    }
}
