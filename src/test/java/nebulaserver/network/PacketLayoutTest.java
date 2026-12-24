package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;

import java.io.DataInputStream;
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
            verifyOfflineLoginFinishedAndPlayStart(gameData);
            verifyOnlineApplyOptionsAndLoginFinished(gameData);
        } finally {
            LoginTestSupport.deleteTree(root);
        }
    }

    private static void verifyOfflineLoginFinishedAndPlayStart(GameData gameData) throws Exception {
        String username = "LayoutOffline";
        ServerConfig config = new ServerConfig("127.0.0.1", 0, "Test", 20, 8, THRESHOLD, false);
        try (var running = LoginTestSupport.start(config, gameData, (name, serverId) -> {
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

                java.util.Set<Long> chunkCoordinates = new java.util.HashSet<>();
                for (int index = 0; index < 9; index++) {
                    DataInputStream chunk = readPacket(input, THRESHOLD);
                    assertVarInt(chunk, 0x2F, "Level Chunk With Light packet ID");
                    int chunkX = chunk.readInt();
                    int chunkZ = chunk.readInt();
                    chunkCoordinates.add(((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL));
                }
                if (chunkCoordinates.size() != 9 || !chunkCoordinates.contains(0L)) {
                    throw new AssertionError("Spawn chunks did not cover the 3x3 area around (0, 0)");
                }

                DataInputStream batchFinished = readPacket(input, THRESHOLD);
                assertVarInt(batchFinished, 0x0C, "Chunk Batch Finished packet ID");
                assertVarInt(batchFinished, 9, "Chunk Batch Finished size");
                assertEmpty(batchFinished, "Chunk Batch Finished");
            }
            if (running.error().get() != null) {
                throw running.error().get();
            }
        }
    }

    private static void verifyOnlineApplyOptionsAndLoginFinished(GameData gameData) throws Exception {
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
        try (var running = LoginTestSupport.start(config, gameData, authenticator)) {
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
