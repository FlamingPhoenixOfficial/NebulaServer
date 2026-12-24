package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;
import nebulaserver.nbt.NbtCodec;
import nebulaserver.world.FlatWorld;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.List;
import java.util.UUID;

public final class PacketLayoutTest {
    private static final int PROTOCOL_VERSION = 779;
    private static final int THRESHOLD = 32;

    private PacketLayoutTest() {
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("nebula-packet-layout-");
        try {
            LoginTestSupport.writeGameData(root);
            GameData gameData = GameData.load(root);
            if (gameData.overworldDimensionId() == 0) {
                throw new AssertionError("Fixture should use a nonzero overworld dimension id");
            }
            Path worldDirectory = root.resolve("world");
            verifyOfflineLoginFinishedAndPlayStart(gameData, worldDirectory);
            verifyOnlineApplyOptionsAndLoginFinished(gameData, worldDirectory);
        } finally {
            LoginTestSupport.deleteTree(root);
        }
    }

    private static void verifyOfflineLoginFinishedAndPlayStart(GameData gameData, Path worldDirectory)
            throws Exception {
        String username = "LayoutOffline";
        ServerConfig config = new ServerConfig("127.0.0.1", 0, "Test", 20, 8, THRESHOLD, false);
        try (var running = LoginTestSupport.start(config, gameData, worldDirectory, (name, serverId) -> {
            throw new AssertionError("Offline login must not contact the session server");
        })) {
            int port = running.port();
            try (Socket socket = connect(port)) {
                InputStream input = socket.getInputStream();
                OutputStream output = socket.getOutputStream();
                PacketCodec.writePacket(output, LoginTestSupport.handshake(port));
                PacketCodec.writePacket(output, LoginTestSupport.loginStart(username));

                DataInputStream setupCompression = packetInput(PacketCodec.readPacket(input));
                assertVarInt(setupCompression, 0x03, "Setup Compression packet ID");
                assertVarInt(setupCompression, THRESHOLD, "Setup Compression threshold");
                assertEmpty(setupCompression, "Setup Compression");

                DataInputStream loginFinished = packetInput(PacketCodec.readPacket(input));
                assertVarInt(loginFinished, 0x02, "Login Finished packet ID");
                UUID expectedId = UUID.nameUUIDFromBytes(
                        ("OfflinePlayer:" + username).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                assertGameProfile(loginFinished, expectedId, username, List.of());
                UUID sessionId = readUuid(loginFinished, "Login Finished session id");
                if (sessionId.equals(new UUID(0L, 0L))) {
                    throw new AssertionError("Login Finished session id is empty");
                }
                assertByte(loginFinished, 2, "Login Finished options");
                assertEmpty(loginFinished, "Login Finished");

                PacketCodec.writePacket(output, LoginTestSupport.packet(3).toByteArray());
                readConfigurationUntilFinish(input, output);
                PacketCodec.writePacket(output, LoginTestSupport.packet(3).toByteArray(), THRESHOLD);

                DataInputStream playLogin = readPacket(input, THRESHOLD);
                assertVarInt(playLogin, 0x33, "Play Login packet ID");
                assertInt(playLogin, 1, "Play Login player id");
                assertBoolean(playLogin, false, "Play Login hardcore");
                assertVarInt(playLogin, 3, "Play Login level count");
                assertString(playLogin, "minecraft:overworld", "Play Login level 1");
                assertString(playLogin, "minecraft:the_end", "Play Login level 2");
                assertString(playLogin, "minecraft:the_nether", "Play Login level 3");
                assertVarInt(playLogin, 20, "Play Login max players");
                assertVarInt(playLogin, 8, "Play Login chunk radius");
                assertVarInt(playLogin, 8, "Play Login simulation distance");
                assertBoolean(playLogin, false, "Play Login reduced debug info");
                assertBoolean(playLogin, true, "Play Login show death screen");
                assertBoolean(playLogin, false, "Play Login limited crafting");
                assertVarInt(playLogin, gameData.overworldDimensionId(), "Play Login dimension type id");
                assertString(playLogin, "minecraft:overworld", "Play Login dimension");
                assertVarInt(playLogin, 0, "Play Login game mode");
                assertVarInt(playLogin, 0, "Play Login previous game mode");
                assertBoolean(playLogin, false, "Play Login is flat");
                assertBoolean(playLogin, false, "Play Login has last death location");
                assertVarInt(playLogin, 0, "Play Login portal cooldown");
                assertVarInt(playLogin, 63, "Play Login sea level");
                assertBoolean(playLogin, false, "Play Login online mode");
                assertBoolean(playLogin, false, "Play Login enforces secure chat");
                assertEmpty(playLogin, "Play Login");

                DataInputStream spawn = readPacket(input, THRESHOLD);
                assertVarInt(spawn, 0x64, "Default Spawn Position packet ID");
                assertString(spawn, "minecraft:overworld", "Spawn Position dimension");
                if (spawn.readLong() != 64L) {
                    throw new AssertionError("Spawn Position block position should be (0, 64, 0)");
                }
                assertFloat(spawn, 0.0f, "Spawn Position yaw");
                assertFloat(spawn, 0.0f, "Spawn Position pitch");
                assertEmpty(spawn, "Default Spawn Position");

                DataInputStream position = readPacket(input, THRESHOLD);
                assertVarInt(position, 0x4A, "Player Position packet ID");
                assertVarInt(position, 0, "Player Position teleport id");
                assertDouble(position, 0.5, "Player Position x");
                assertDouble(position, 64.0, "Player Position y");
                assertDouble(position, 0.5, "Player Position z");
                assertDouble(position, 0.0, "Player Position delta x");
                assertDouble(position, 0.0, "Player Position delta y");
                assertDouble(position, 0.0, "Player Position delta z");
                assertFloat(position, 0.0f, "Player Position yaw");
                assertFloat(position, 0.0f, "Player Position pitch");
                assertInt(position, 0, "Player Position relative flags");
                assertEmpty(position, "Player Position");

                DataInputStream gameEvent = readPacket(input, THRESHOLD);
                assertVarInt(gameEvent, 0x28, "Game Event packet ID");
                assertByte(gameEvent, 13, "Game Event type (level chunks load start)");
                assertFloat(gameEvent, 0.0f, "Game Event parameter");
                assertEmpty(gameEvent, "Game Event");

                DataInputStream cacheCenter = readPacket(input, THRESHOLD);
                assertVarInt(cacheCenter, 0x61, "Set Chunk Cache Center packet ID");
                assertVarInt(cacheCenter, 0, "chunk cache center x");
                assertVarInt(cacheCenter, 0, "chunk cache center z");
                assertEmpty(cacheCenter, "Set Chunk Cache Center");

                DataInputStream batchStart = readPacket(input, THRESHOLD);
                assertVarInt(batchStart, 0x0D, "Chunk Batch Start packet ID");
                assertEmpty(batchStart, "Chunk Batch Start");

                int expectedRadius = 8;
                int expectedChunkCount = (expectedRadius * 2 + 1) * (expectedRadius * 2 + 1);
                java.util.Set<Long> chunkCoordinates = new java.util.HashSet<>();
                int chunkCount = 0;
                while (true) {
                    DataInputStream next = readPacket(input, THRESHOLD);
                    int packetId = PacketCodec.readVarInt(next);
                    if (packetId == 0x0C) {
                        assertVarInt(next, chunkCount, "Chunk Batch Finished size");
                        assertEmpty(next, "Chunk Batch Finished");
                        break;
                    }
                    if (packetId != 0x2F) {
                        throw new AssertionError("Expected chunk packet, got 0x" + Integer.toHexString(packetId));
                    }
                    int chunkX = next.readInt();
                    int chunkZ = next.readInt();
                    if (chunkX < -expectedRadius || chunkX > expectedRadius
                            || chunkZ < -expectedRadius || chunkZ > expectedRadius) {
                        throw new AssertionError("Chunk outside the configured view distance: "
                                + chunkX + ", " + chunkZ);
                    }
                    chunkCoordinates.add(((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL));
                    chunkCount++;
                }
                if (chunkCount != expectedChunkCount || chunkCoordinates.size() != expectedChunkCount
                        || !chunkCoordinates.contains(0L)) {
                    throw new AssertionError("Spawn chunks did not cover the configured view distance");
                }

                DataInputStream playerInfo = readPacket(input, THRESHOLD);
                assertVarInt(playerInfo, 0x48, "Player Info Update packet ID");
                assertByte(playerInfo, 0xFF, "Player Info Update actions");
                assertVarInt(playerInfo, 1, "Player Info Update entry count");
                if (!expectedId.equals(readUuid(playerInfo, "Player Info Update id"))) {
                    throw new AssertionError("Player Info Update id mismatch");
                }
                assertString(playerInfo, username, "Player Info Update name");
                assertVarInt(playerInfo, 0, "Player Info Update property count");
                assertBoolean(playerInfo, false, "Player Info Update chat session");
                assertVarInt(playerInfo, 0, "Player Info Update game mode");
                assertBoolean(playerInfo, true, "Player Info Update listed");
                assertVarInt(playerInfo, 0, "Player Info Update latency");
                assertBoolean(playerInfo, false, "Player Info Update display name");
                assertVarInt(playerInfo, 0, "Player Info Update list order");
                assertBoolean(playerInfo, true, "Player Info Update hat");
                assertEmpty(playerInfo, "Player Info Update");
                assertSystemChat(input, username + " joined the game");

                sendUseItemOn(output, 0, 63, 0, 1, 7);
                assertBlockUpdate(input, 0, 64, 0, FlatWorld.STONE);
                assertBlockChangedAck(input, 7);

                sendPlayerAction(output, 3, 0, 64, 0, 1, 8);
                assertBlockUpdate(input, 0, 64, 0, FlatWorld.AIR);
                assertBlockChangedAck(input, 8);

                sendPlayerAction(output, 0, 1, 63, 1, 1, 9);
                assertBlockUpdate(input, 1, 63, 1, FlatWorld.AIR);
                assertBlockChangedAck(input, 9);

                sendMovePlayerPos(output, 20.5, 64.0, 0.5, true);
                DataInputStream movedCenter = readPacket(input, THRESHOLD);
                assertVarInt(movedCenter, 0x61, "Moved chunk cache center packet ID");
                assertVarInt(movedCenter, 1, "Moved chunk cache center x");
                assertVarInt(movedCenter, 0, "Moved chunk cache center z");
                assertEmpty(movedCenter, "Moved chunk cache center");

                java.util.Set<Integer> forgottenZ = new java.util.HashSet<>();
                for (int index = 0; index < 17; index++) {
                    DataInputStream forgotten = readPacket(input, THRESHOLD);
                    assertVarInt(forgotten, 0x27, "Forget Level Chunk packet ID");
                    long packedChunk = forgotten.readLong();
                    if ((int) packedChunk != -8) {
                        throw new AssertionError("Forgot a chunk outside the old view edge: " + (int) packedChunk);
                    }
                    forgottenZ.add((int) (packedChunk >> 32));
                    assertEmpty(forgotten, "Forget Level Chunk");
                }
                if (forgottenZ.size() != 17) {
                    throw new AssertionError("Expected 17 forgotten chunks for one old chunk column");
                }

                DataInputStream movedBatchStart = readPacket(input, THRESHOLD);
                assertVarInt(movedBatchStart, 0x0D, "Moved chunk batch start packet ID");
                assertEmpty(movedBatchStart, "Moved chunk batch start");
                java.util.Set<Integer> loadedZ = new java.util.HashSet<>();
                for (int index = 0; index < 17; index++) {
                    DataInputStream chunk = readPacket(input, THRESHOLD);
                    assertVarInt(chunk, 0x2F, "Moved Level Chunk With Light packet ID");
                    int chunkX = chunk.readInt();
                    int chunkZ = chunk.readInt();
                    if (chunkX != 9) {
                        throw new AssertionError("New chunk column had unexpected x: " + chunkX);
                    }
                    loadedZ.add(chunkZ);
                }
                if (loadedZ.size() != 17) {
                    throw new AssertionError("Expected 17 new chunks for one new chunk column");
                }
                DataInputStream movedBatchFinished = readPacket(input, THRESHOLD);
                assertVarInt(movedBatchFinished, 0x0C, "Moved chunk batch finished packet ID");
                assertVarInt(movedBatchFinished, 17, "Moved chunk batch finished size");
                assertEmpty(movedBatchFinished, "Moved chunk batch finished");
            }
            if (running.error().get() != null) {
                throw running.error().get();
            }
        }
    }

    private static void verifyOnlineApplyOptionsAndLoginFinished(GameData gameData, Path worldDirectory)
            throws Exception {
        String username = "LayoutOnline";
        UUID playerId = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        List<GameProfile.Property> properties = List.of(
                new GameProfile.Property("textures", "dGV4dHVyZQ==", "c2lnbmF0dXJl"),
                new GameProfile.Property("unsigned", "dmFsdWU=", null));
        SessionAuthenticator authenticator = (name, serverId) -> {
            if (!username.equals(name)) {
                return null;
            }
            return new GameProfile(playerId, username, properties);
        };
        ServerConfig config = new ServerConfig("127.0.0.1", 0, "Test", 20, 8, THRESHOLD, true);
        try (var running = LoginTestSupport.start(config, gameData, worldDirectory, authenticator)) {
            int port = running.port();
            try (Socket socket = connect(port)) {
                InputStream rawInput = socket.getInputStream();
                OutputStream rawOutput = socket.getOutputStream();
                PacketCodec.writePacket(rawOutput, LoginTestSupport.handshake(port));
                PacketCodec.writePacket(rawOutput, LoginTestSupport.loginStart(username));

                DataInputStream keyPacket = packetInput(PacketCodec.readPacket(rawInput));
                assertVarInt(keyPacket, 0x01, "Key packet ID");
                long salt = keyPacket.readLong();
                assertString(keyPacket, LoginCrypto.SERVER_NAME, "Key packet server name");
                byte[] serverKeyBytes = LoginTestSupport.readByteArray(keyPacket, LoginCrypto.MAX_PUBLIC_KEY_BYTES);
                assertBoolean(keyPacket, true, "Key packet should authenticate");
                assertEmpty(keyPacket, "Key packet");
                PublicKey serverKey = LoginCrypto.decodePublicKey(serverKeyBytes);
                KeyPair clientKeys = LoginCrypto.generateKeyPair();
                LoginCrypto.SessionKeys keys = LoginCrypto.createClientKeys(clientKeys, salt,
                        LoginCrypto.SERVER_NAME, serverKey, username, true, PROTOCOL_VERSION);
                var keyResponse = LoginTestSupport.packet(0x01);
                LoginTestSupport.writeByteArray(keyResponse, clientKeys.getPublic().getEncoded());
                keyResponse.write(keys.integrityDigest());
                PacketCodec.writePacket(rawOutput, keyResponse.toByteArray());

                DataInputStream applyOptions = packetInput(PacketCodec.readPacket(rawInput));
                assertVarInt(applyOptions, 0x06, "Apply Options packet ID");
                assertByte(applyOptions, 1, "Apply Options flags (encryption)");
                assertEmpty(applyOptions, "Apply Options");
                PacketCodec.writePacket(rawOutput, LoginTestSupport.packet(5).toByteArray());

                InputStream input = new EncryptedInputStream(rawInput, keys.clientInboundCipher());
                OutputStream output = new EncryptedOutputStream(rawOutput, keys.clientOutboundCipher());

                DataInputStream setupCompression = packetInput(PacketCodec.readPacket(input));
                assertVarInt(setupCompression, 0x03, "Setup Compression packet ID");
                assertVarInt(setupCompression, THRESHOLD, "Setup Compression threshold");
                assertEmpty(setupCompression, "Setup Compression");

                DataInputStream loginFinished = packetInput(PacketCodec.readPacket(input));
                assertVarInt(loginFinished, 0x02, "Login Finished packet ID");
                assertGameProfile(loginFinished, playerId, username, properties);
                UUID sessionId = readUuid(loginFinished, "Login Finished session id");
                if (sessionId.equals(new UUID(0L, 0L))) {
                    throw new AssertionError("Login Finished session id is empty");
                }
                assertByte(loginFinished, 2, "Login Finished options");
                assertEmpty(loginFinished, "Login Finished");

                PacketCodec.writePacket(output, LoginTestSupport.packet(3).toByteArray());
                if (LoginTestSupport.readPlayPackets(input, output, THRESHOLD)
                        != gameData.registryPackets().size()) {
                    throw new AssertionError("Online login did not complete configuration");
                }
            }
            if (running.error().get() != null) {
                throw running.error().get();
            }
        }
    }

    private static void assertGameProfile(DataInputStream input, UUID expectedId, String expectedName,
                                          List<GameProfile.Property> expectedProperties) throws IOException {
        UUID id = readUuid(input, "profile id");
        if (!expectedId.equals(id)) {
            throw new AssertionError("Game profile id mismatch: " + id);
        }
        assertString(input, expectedName, "profile name");
        assertVarInt(input, expectedProperties.size(), "profile properties count");
        for (GameProfile.Property expected : expectedProperties) {
            assertString(input, expected.name(), "profile property name");
            assertString(input, expected.value(), "profile property value");
            boolean signed = expected.signature() != null;
            assertBoolean(input, signed, "profile property signature flag");
            if (signed) {
                assertString(input, expected.signature(), "profile property signature");
            }
        }
    }

    private static void readConfigurationUntilFinish(InputStream input, OutputStream output) throws IOException {
        int prelude = 0;
        while (true) {
            DataInputStream configuration = readPacket(input, THRESHOLD);
            int id = PacketCodec.readVarInt(configuration);
            if (prelude < 3) {
                int expectedId = switch (prelude) {
                    case 0 -> 0x01;
                    case 1 -> 0x0D;
                    default -> 0x0F;
                };
                if (id != expectedId) {
                    throw new AssertionError("Configuration prelude packet " + prelude + " expected 0x"
                            + Integer.toHexString(expectedId) + " but was 0x" + Integer.toHexString(id));
                }
                if (prelude == 0) {
                    assertString(configuration, "minecraft:brand", "Brand payload channel");
                    byte[] brand = LoginTestSupport.readByteArray(configuration, 256);
                    if (!"vanilla".equals(new String(brand, java.nio.charset.StandardCharsets.UTF_8))) {
                        throw new AssertionError("Unexpected brand payload");
                    }
                } else if (prelude == 1) {
                    assertVarInt(configuration, 1, "Enabled feature count");
                    assertString(configuration, "minecraft:vanilla", "Enabled feature");
                } else {
                    assertVarInt(configuration, 1, "Known pack count");
                    assertString(configuration, "minecraft", "Known pack namespace");
                    assertString(configuration, "core", "Known pack id");
                    assertString(configuration, "26.4.1", "Known pack version");
                }
                assertEmpty(configuration, "Configuration prelude packet");
                prelude++;
                if (id == 0x0F) {
                    var selection = LoginTestSupport.packet(7);
                    PacketCodec.writeVarInt(selection, 0);
                    PacketCodec.writePacket(output, selection.toByteArray(), THRESHOLD);
                }
            } else if (id == 0x03) {
                if (prelude != 3) {
                    throw new AssertionError("Configuration prelude was incomplete");
                }
                return;
            }
        }
    }

    private static DataInputStream readPacket(InputStream input, int threshold) throws IOException {
        return packetInput(PacketCodec.readPacket(input, threshold));
    }

    private static DataInputStream packetInput(byte[] packet) {
        return LoginTestSupport.packetInput(packet);
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(5_000);
        return socket;
    }

    private static UUID readUuid(DataInputStream input, String field) throws IOException {
        return new UUID(input.readLong(), input.readLong());
    }

    private static void sendUseItemOn(OutputStream output, int blockX, int blockY, int blockZ,
                                      int direction, int sequence) throws IOException {
        var packet = LoginTestSupport.packet(0x42);
        DataOutputStream data = new DataOutputStream(packet);
        PacketCodec.writeVarInt(packet, 0); // main hand
        data.writeLong(FlatWorld.packBlockPos(blockX, blockY, blockZ));
        PacketCodec.writeVarInt(packet, direction);
        data.writeFloat(0.5f);
        data.writeFloat(1.0f);
        data.writeFloat(0.5f);
        data.writeBoolean(false);
        data.writeBoolean(false);
        PacketCodec.writeVarInt(packet, sequence);
        PacketCodec.writePacket(output, packet.toByteArray(), THRESHOLD);
    }

    private static void sendPlayerAction(OutputStream output, int action, int blockX, int blockY, int blockZ,
                                         int direction, int sequence) throws IOException {
        var packet = LoginTestSupport.packet(0x29);
        PacketCodec.writeVarInt(packet, action);
        DataOutputStream data = new DataOutputStream(packet);
        data.writeLong(FlatWorld.packBlockPos(blockX, blockY, blockZ));
        data.writeByte(direction);
        PacketCodec.writeVarInt(packet, sequence);
        PacketCodec.writePacket(output, packet.toByteArray(), THRESHOLD);
    }

    private static void sendMovePlayerPos(OutputStream output, double x, double y, double z, boolean onGround)
            throws IOException {
        var packet = LoginTestSupport.packet(0x1E);
        DataOutputStream data = new DataOutputStream(packet);
        data.writeDouble(x);
        data.writeDouble(y);
        data.writeDouble(z);
        data.writeByte(onGround ? 1 : 0);
        PacketCodec.writePacket(output, packet.toByteArray(), THRESHOLD);
    }

    private static void assertSystemChat(InputStream input, String expectedText) throws IOException {
        DataInputStream chat = readPacket(input, THRESHOLD);
        assertVarInt(chat, 0x7D, "System Chat packet ID");
        byte[] content = chat.readAllBytes();
        if (content.length == 0 || content[content.length - 1] != 0) {
            throw new AssertionError("System Chat should not be an overlay message");
        }
        Object decoded = NbtCodec.readAnonymous(java.util.Arrays.copyOf(content, content.length - 1));
        if (!(decoded instanceof java.util.Map<?, ?> map) || !expectedText.equals(map.get("text"))) {
            throw new AssertionError("System Chat text mismatch: " + decoded);
        }
    }

    private static void assertBlockUpdate(InputStream input, int x, int y, int z, int state) throws IOException {
        DataInputStream update = readPacket(input, THRESHOLD);
        assertVarInt(update, 0x09, "Block Update packet ID");
        long packed = update.readLong();
        if (FlatWorld.blockX(packed) != x || FlatWorld.blockY(packed) != y || FlatWorld.blockZ(packed) != z) {
            throw new AssertionError("Block Update position mismatch");
        }
        assertVarInt(update, state, "Block Update state");
        assertEmpty(update, "Block Update");
    }

    private static void assertBlockChangedAck(InputStream input, int sequence) throws IOException {
        DataInputStream ack = readPacket(input, THRESHOLD);
        assertVarInt(ack, 0x05, "Block Changed Ack packet ID");
        assertVarInt(ack, sequence, "Block Changed Ack sequence");
        assertEmpty(ack, "Block Changed Ack");
    }

    private static void assertVarInt(DataInputStream input, int expected, String field) throws IOException {
        int actual = PacketCodec.readVarInt(input);
        if (actual != expected) {
            throw new AssertionError(field + " expected " + expected + " but was " + actual);
        }
    }

    private static void assertString(DataInputStream input, String expected, String field) throws IOException {
        String actual = LoginTestSupport.readString(input);
        if (!expected.equals(actual)) {
            throw new AssertionError(field + " expected '" + expected + "' but was '" + actual + "'");
        }
    }

    private static void assertBoolean(DataInputStream input, boolean expected, String field) throws IOException {
        int actual = input.readUnsignedByte();
        int expectedByte = expected ? 1 : 0;
        if (actual != expectedByte) {
            throw new AssertionError(field + " expected byte " + expectedByte + " but was " + actual);
        }
    }

    private static void assertByte(DataInputStream input, int expected, String field) throws IOException {
        int actual = input.readUnsignedByte();
        if (actual != expected) {
            throw new AssertionError(field + " expected " + expected + " but was " + actual);
        }
    }

    private static void assertInt(DataInputStream input, int expected, String field) throws IOException {
        int actual = input.readInt();
        if (actual != expected) {
            throw new AssertionError(field + " expected " + expected + " but was " + actual);
        }
    }

    private static void assertFloat(DataInputStream input, float expected, String field) throws IOException {
        float actual = input.readFloat();
        if (Float.floatToIntBits(actual) != Float.floatToIntBits(expected)) {
            throw new AssertionError(field + " expected " + expected + " but was " + actual);
        }
    }

    private static void assertDouble(DataInputStream input, double expected, String field) throws IOException {
        double actual = input.readDouble();
        if (Double.doubleToLongBits(actual) != Double.doubleToLongBits(expected)) {
            throw new AssertionError(field + " expected " + expected + " but was " + actual);
        }
    }

    private static void assertEmpty(DataInputStream input, String packet) throws IOException {
        if (input.available() != 0) {
            throw new AssertionError(packet + " has " + input.available() + " unexpected trailing bytes");
        }
    }
}
