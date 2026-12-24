package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;
import nebulaserver.nbt.NbtCodec;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class MultiplayerTest {
    private static final int THRESHOLD = 32;
    private static final int VIEW_DISTANCE = 2;

    private MultiplayerTest() {
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("nebula-multiplayer-");
        try {
            LoginTestSupport.writeGameData(root);
            GameData gameData = GameData.load(root);
            ServerConfig config = new ServerConfig("127.0.0.1", 0, "Test", 20, VIEW_DISTANCE, THRESHOLD, false);
            try (var running = LoginTestSupport.start(config, gameData, root.resolve("world"), (username, serverId) -> {
                throw new AssertionError("Offline login must not contact the session server");
            })) {
                int port = running.port();
                PlayClient alice = new PlayClient(port, "Alice", gameData);
                try {
                    List<PlayerListEntry> self = alice.readPlayerList(1);
                    requireEntry(self, alice.uuid, "Alice");
                    alice.readSystemChat("Alice joined the game");

                    PlayClient bob = new PlayClient(port, "Bob", gameData);
                    try {
                        List<PlayerListEntry> bobList = bob.readPlayerList(2);
                        requireEntry(bobList, alice.uuid, "Alice");
                        requireEntry(bobList, bob.uuid, "Bob");
                        bob.readAddEntity(alice.entityId, alice.uuid);
                        bob.readSystemChat("Bob joined the game");

                        List<PlayerListEntry> aliceList = alice.readPlayerList(1);
                        requireEntry(aliceList, bob.uuid, "Bob");
                        alice.readAddEntity(bob.entityId, bob.uuid);
                        alice.readSystemChat("Bob joined the game");

                        bob.sendMovePlayerPosRot(2.5, 64.0, 1.5, 90.0f, 15.0f, true);
                        alice.readMoveEntityPosRot(bob.entityId, 2.0, 0.0, 1.0, 90.0f, 15.0f, true);
                        alice.readRotateHead(bob.entityId, 90.0f);

                        alice.sendChat("Hello from Alice");
                        alice.readSystemChat("<Alice> Hello from Alice");
                        bob.readSystemChat("<Alice> Hello from Alice");

                        bob.sendChat("Hi from Bob");
                        alice.readSystemChat("<Bob> Hi from Bob");
                        bob.readSystemChat("<Bob> Hi from Bob");

                        bob.close();
                        alice.readRemoveEntity(bob.entityId);
                        alice.readPlayerInfoRemove(bob.uuid);
                        alice.readSystemChat("Bob left the game");
                    } finally {
                        bob.close();
                    }
                } finally {
                    alice.close();
                }
                if (running.error().get() != null) {
                    throw running.error().get();
                }
            }
        } finally {
            LoginTestSupport.deleteTree(root);
        }
    }

    private static void requireEntry(List<PlayerListEntry> entries, UUID id, String name) {
        boolean found = entries.stream().anyMatch(entry -> entry.id.equals(id) && entry.name.equals(name));
        if (!found) {
            throw new AssertionError("Player list is missing " + name);
        }
    }

    private static final class PlayClient implements AutoCloseable {
        private final String username;
        private final UUID uuid;
        private final Socket socket;
        private final java.io.InputStream input;
        private final java.io.OutputStream output;
        private final int entityId;

        private PlayClient(int port, String username, GameData gameData) throws Exception {
            this.username = username;
            this.uuid = UUID.nameUUIDFromBytes(
                    ("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(5_000);
            java.io.InputStream rawInput = socket.getInputStream();
            java.io.OutputStream rawOutput = socket.getOutputStream();
            output = rawOutput;
            PacketCodec.writePacket(rawOutput, LoginTestSupport.handshake(port));
            PacketCodec.writePacket(rawOutput, LoginTestSupport.loginStart(username));

            DataInputStream compression = LoginTestSupport.packetInput(PacketCodec.readPacket(rawInput));
            assertVarInt(compression, 0x03, "Setup Compression packet ID");
            assertVarInt(compression, THRESHOLD, "Setup Compression threshold");
            assertEmpty(compression, "Setup Compression");

            DataInputStream finished = LoginTestSupport.packetInput(PacketCodec.readPacket(rawInput));
            assertVarInt(finished, 0x02, "Login Finished packet ID");
            UUID profileId = new UUID(finished.readLong(), finished.readLong());
            if (!uuid.equals(profileId)) {
                throw new AssertionError("Unexpected offline profile UUID");
            }
            assertString(finished, username, "Login Finished name");
            int properties = PacketCodec.readVarInt(finished);
            for (int index = 0; index < properties; index++) {
                LoginTestSupport.readString(finished);
                LoginTestSupport.readString(finished);
                if (finished.readBoolean()) {
                    LoginTestSupport.readString(finished);
                }
            }
            finished.readLong();
            finished.readLong();
            int options = finished.readUnsignedByte();
            if (options != 2) {
                throw new AssertionError("Login Finished compression flag mismatch: " + options);
            }
            assertEmpty(finished, "Login Finished");
            PacketCodec.writePacket(rawOutput, LoginTestSupport.packet(3).toByteArray());

            this.input = rawInput;
            while (true) {
                DataInputStream configuration = readPacket();
                int id = PacketCodec.readVarInt(configuration);
                if (id == 0x0F) {
                    ByteArrayOutputStream selection = LoginTestSupport.packet(7);
                    PacketCodec.writeVarInt(selection, 0);
                    PacketCodec.writePacket(rawOutput, selection.toByteArray(), THRESHOLD);
                } else if (id == 0x03) {
                    break;
                }
            }
            PacketCodec.writePacket(rawOutput, LoginTestSupport.packet(3).toByteArray(), THRESHOLD);

            DataInputStream playLogin = readPacket();
            assertVarInt(playLogin, 0x33, "Play Login packet ID");
            entityId = playLogin.readInt();

            DataInputStream spawn = readPacket();
            assertVarInt(spawn, 0x64, "Default Spawn Position packet ID");
            DataInputStream position = readPacket();
            assertVarInt(position, 0x4A, "Player Position packet ID");
            DataInputStream gameEvent = readPacket();
            assertVarInt(gameEvent, 0x28, "Game Event packet ID");
            DataInputStream cacheCenter = readPacket();
            assertVarInt(cacheCenter, 0x61, "Set Chunk Cache Center packet ID");
            DataInputStream batchStart = readPacket();
            assertVarInt(batchStart, 0x0D, "Chunk Batch Start packet ID");

            int expectedChunks = (VIEW_DISTANCE * 2 + 1) * (VIEW_DISTANCE * 2 + 1);
            int chunkCount = 0;
            while (true) {
                DataInputStream next = readPacket();
                int id = PacketCodec.readVarInt(next);
                if (id == 0x0C) {
                    assertVarInt(next, chunkCount, "Chunk Batch Finished size");
                    break;
                }
                if (id != 0x2F) {
                    throw new AssertionError("Expected chunk packet during login, got 0x"
                            + Integer.toHexString(id));
                }
                chunkCount++;
            }
            if (chunkCount != expectedChunks) {
                throw new AssertionError("Expected " + expectedChunks + " spawn chunks but got " + chunkCount);
            }
            if (gameData.playerEntityTypeId() != 161) {
                throw new AssertionError("Fixture player entity type id mismatch");
            }
            sendAcceptTeleportation(0, 0.5, 64.0, 0.5, 0.0f, 0.0f);
        }

        private List<PlayerListEntry> readPlayerList(int expectedCount) throws IOException {
            DataInputStream input = readPacket();
            assertVarInt(input, 0x48, "Player Info Update packet ID");
            int actions = input.readUnsignedByte();
            if (actions != 0xFF) {
                throw new AssertionError("Player Info Update actions mismatch: " + actions);
            }
            int count = PacketCodec.readVarInt(input);
            if (count != expectedCount) {
                throw new AssertionError("Player Info Update entry count expected " + expectedCount
                        + " but was " + count);
            }
            List<PlayerListEntry> entries = new ArrayList<>();
            for (int index = 0; index < count; index++) {
                UUID id = new UUID(input.readLong(), input.readLong());
                String name = LoginTestSupport.readString(input);
                int properties = PacketCodec.readVarInt(input);
                for (int property = 0; property < properties; property++) {
                    LoginTestSupport.readString(input);
                    LoginTestSupport.readString(input);
                    if (input.readBoolean()) {
                        LoginTestSupport.readString(input);
                    }
                }
                assertBoolean(input, false, "Player Info Update chat session");
                assertVarInt(input, 0, "Player Info Update game mode");
                assertBoolean(input, true, "Player Info Update listed");
                assertVarInt(input, 0, "Player Info Update latency");
                assertBoolean(input, false, "Player Info Update display name");
                assertVarInt(input, 0, "Player Info Update list order");
                assertBoolean(input, true, "Player Info Update hat");
                entries.add(new PlayerListEntry(id, name));
            }
            assertEmpty(input, "Player Info Update");
            return entries;
        }

        private void readAddEntity(int expectedEntityId, UUID expectedUuid) throws IOException {
            DataInputStream input = readPacket();
            assertVarInt(input, 0x01, "Add Entity packet ID");
            assertVarInt(input, expectedEntityId, "Add Entity id");
            UUID actualUuid = new UUID(input.readLong(), input.readLong());
            if (!expectedUuid.equals(actualUuid)) {
                throw new AssertionError("Add Entity UUID mismatch: " + actualUuid);
            }
            assertVarInt(input, 161, "Add Entity player type");
            assertDouble(input, 0.5, "Add Entity x");
            assertDouble(input, 64.0, "Add Entity y");
            assertDouble(input, 0.5, "Add Entity z");
            int movement = input.readUnsignedByte();
            if (movement != 0) {
                throw new AssertionError("Add Entity movement should be zero");
            }
            assertByte(input, 0, "Add Entity pitch");
            assertByte(input, 0, "Add Entity yaw");
            assertByte(input, 0, "Add Entity head yaw");
            assertVarInt(input, 0, "Add Entity data");
            assertEmpty(input, "Add Entity");
        }

        private void readMoveEntityPosRot(int expectedEntityId, double dx, double dy, double dz,
                                          float yaw, float pitch, boolean onGround) throws IOException {
            DataInputStream input = readPacket();
            assertVarInt(input, 0x38, "Move Entity Pos Rot packet ID");
            assertVarInt(input, expectedEntityId, "Move Entity id");
            assertVarInt(input, onGround ? 1 : 0, "Move Entity properties");
            assertShort(input, quantize(dx), "Move Entity delta x");
            assertShort(input, quantize(dy), "Move Entity delta y");
            assertShort(input, quantize(dz), "Move Entity delta z");
            assertByte(input, packDegrees(yaw), "Move Entity yaw");
            assertByte(input, packDegrees(pitch), "Move Entity pitch");
            assertEmpty(input, "Move Entity Pos Rot");
        }

        private void readRotateHead(int expectedEntityId, float yaw) throws IOException {
            DataInputStream input = readPacket();
            assertVarInt(input, 0x56, "Rotate Head packet ID");
            assertVarInt(input, expectedEntityId, "Rotate Head entity id");
            assertByte(input, packDegrees(yaw), "Rotate Head yaw");
            assertEmpty(input, "Rotate Head");
        }

        private void readSystemChat(String expectedText) throws IOException {
            DataInputStream input = readPacket();
            assertVarInt(input, 0x7D, "System Chat packet ID");
            byte[] content = input.readAllBytes();
            if (content.length == 0 || content[content.length - 1] != 0) {
                throw new AssertionError("System Chat should not be an overlay message");
            }
            Object decoded = NbtCodec.readAnonymous(Arrays.copyOf(content, content.length - 1));
            if (!(decoded instanceof Map<?, ?> map) || !expectedText.equals(map.get("text"))) {
                throw new AssertionError("System Chat expected '" + expectedText + "' but was " + decoded);
            }
        }

        private void readRemoveEntity(int expectedEntityId) throws IOException {
            DataInputStream input = readPacket();
            assertVarInt(input, 0x4F, "Remove Entities packet ID");
            assertVarInt(input, 1, "Remove Entities count");
            assertVarInt(input, expectedEntityId, "Remove Entities id");
            assertEmpty(input, "Remove Entities");
        }

        private void readPlayerInfoRemove(UUID expectedId) throws IOException {
            DataInputStream input = readPacket();
            assertVarInt(input, 0x47, "Player Info Remove packet ID");
            assertVarInt(input, 1, "Player Info Remove count");
            UUID actual = new UUID(input.readLong(), input.readLong());
            if (!expectedId.equals(actual)) {
                throw new AssertionError("Player Info Remove UUID mismatch: " + actual);
            }
            assertEmpty(input, "Player Info Remove");
        }

        private void sendAcceptTeleportation(int teleportId, double x, double y, double z,
                                             float yaw, float pitch) throws IOException {
            ByteArrayOutputStream packet = LoginTestSupport.packet(0x00);
            PacketCodec.writeVarInt(packet, teleportId);
            DataOutputStream data = new DataOutputStream(packet);
            data.writeDouble(x);
            data.writeDouble(y);
            data.writeDouble(z);
            data.writeFloat(yaw);
            data.writeFloat(pitch);
            PacketCodec.writePacket(output, packet.toByteArray(), THRESHOLD);
        }

        private void sendMovePlayerPosRot(double x, double y, double z, float yaw, float pitch,
                                          boolean onGround) throws IOException {
            ByteArrayOutputStream packet = LoginTestSupport.packet(0x1F);
            DataOutputStream data = new DataOutputStream(packet);
            data.writeDouble(x);
            data.writeDouble(y);
            data.writeDouble(z);
            data.writeFloat(yaw);
            data.writeFloat(pitch);
            data.writeByte(onGround ? 1 : 0);
            PacketCodec.writePacket(output, packet.toByteArray(), THRESHOLD);
        }

        private void sendChat(String message) throws IOException {
            ByteArrayOutputStream packet = LoginTestSupport.packet(0x09);
            LoginTestSupport.writeString(packet, message);
            DataOutputStream data = new DataOutputStream(packet);
            data.writeLong(System.currentTimeMillis());
            data.writeLong(0L);
            packet.write(0); // no signature
            PacketCodec.writeVarInt(packet, 0); // last-seen offset
            packet.write(new byte[]{0, 0, 0}); // 20-bit acknowledged bitset
            packet.write(0); // last-seen checksum
            PacketCodec.writePacket(output, packet.toByteArray(), THRESHOLD);
        }

        private DataInputStream readPacket() throws IOException {
            return LoginTestSupport.packetInput(PacketCodec.readPacket(input, THRESHOLD));
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // The client is closing.
            }
        }

        private static int quantize(double delta) {
            return (int) Math.round(delta * 4096.0);
        }

        private static byte packDegrees(float degrees) {
            return (byte) (int) Math.floor(degrees * 256.0F / 360.0F);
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
                throw new AssertionError(field + " expected " + expectedByte + " but was " + actual);
            }
        }

        private static void assertByte(DataInputStream input, int expected, String field) throws IOException {
            int actual = input.readUnsignedByte();
            if (actual != expected) {
                throw new AssertionError(field + " expected " + expected + " but was " + actual);
            }
        }

        private static void assertShort(DataInputStream input, int expected, String field) throws IOException {
            short actual = input.readShort();
            if (actual != (short) expected) {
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

    private record PlayerListEntry(UUID id, String name) {
    }
}
