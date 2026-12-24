package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;
import nebulaserver.nbt.NbtCodec;
import nebulaserver.world.FlatWorld;
import nebulaserver.world.PlayerState;
import nebulaserver.world.WorldStorage;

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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class SavingTest {
    private static final int THRESHOLD = 32;
    private static final int VIEW_DISTANCE = 2;
    private static final int EXPECTED_CHUNKS = (VIEW_DISTANCE * 2 + 1) * (VIEW_DISTANCE * 2 + 1);

    private SavingTest() {
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("nebula-saving-");
        try {
            LoginTestSupport.writeGameData(root);
            GameData gameData = GameData.load(root);
            ServerConfig config = new ServerConfig("127.0.0.1", 0, "Test", 20, VIEW_DISTANCE, THRESHOLD, false);
            Path worldDirectory = root.resolve("world");
            UUID saverId = offlineUuid("Saver");
            UUID autoId = offlineUuid("AutoSaver");
            SessionAuthenticator authenticator = (username, serverId) -> {
                throw new AssertionError("Offline login must not contact the session server");
            };

            verifySaveBeforeExit(config, gameData, worldDirectory, saverId, authenticator);
            verifyRestartRestoresState(config, gameData, worldDirectory, authenticator);
            verifyAutosave(config, gameData, root.resolve("world-autosave"), autoId, authenticator);
        } finally {
            LoginTestSupport.deleteTree(root);
        }
    }

    private static void verifySaveBeforeExit(ServerConfig config, GameData gameData, Path worldDirectory,
                                             UUID saverId, SessionAuthenticator authenticator) throws Exception {
        try (var running = LoginTestSupport.start(config, gameData, worldDirectory, authenticator)) {
            SavingClient client = new SavingClient(running.port(), "Saver");
            try {
                requirePosition(client.initialPosition, PlayerState.DEFAULT, "fresh join position");
                requireCenter(client.initialCenter, 0, 0);
                if (client.initialChunkCount != EXPECTED_CHUNKS) {
                    throw new AssertionError("Fresh join sent " + client.initialChunkCount + " chunks");
                }
                if (!client.initialBlockUpdates.isEmpty()) {
                    throw new AssertionError("Fresh world should not send block updates");
                }
                if (!"Saver joined the game".equals(client.joinChat)) {
                    throw new AssertionError("Unexpected join chat: " + client.joinChat);
                }

                client.sendUseItemOn(0, 63, 0, 1, 7);
                BlockUpdate placed = client.readBlockUpdate();
                requireBlock(placed, 0, 64, 0, FlatWorld.STONE);
                client.readBlockChangedAck(7);

                client.sendMovePlayerPosRot(20.5, 64.0, 0.5, 90.0f, 15.0f, true);
                client.readChunkCacheCenter(1, 0);

                // The client is still connected. Closing the server must save the block and player state.
                running.server().close();
            } finally {
                client.close();
            }
            if (running.error().get() != null) {
                throw running.error().get();
            }
        }
        if (!Files.isRegularFile(worldDirectory.resolve("playerdata/" + saverId + ".dat"))) {
            throw new AssertionError("Player data was not saved before exit");
        }
        if (!Files.isRegularFile(worldDirectory.resolve("region/r.0.0.mca"))) {
            throw new AssertionError("World block changes were not saved before exit");
        }
    }

    private static void verifyRestartRestoresState(ServerConfig config, GameData gameData, Path worldDirectory,
                                                   SessionAuthenticator authenticator) throws Exception {
        try (var running = LoginTestSupport.start(config, gameData, worldDirectory, authenticator)) {
            SavingClient client = new SavingClient(running.port(), "Saver");
            try {
                requirePosition(client.initialPosition,
                        new PlayerState(20.5, 64.0, 0.5, 90.0f, 15.0f, true), "restored join position");
                requireCenter(client.initialCenter, 1, 0);
                if (client.initialChunkCount != EXPECTED_CHUNKS) {
                    throw new AssertionError("Restored join sent " + client.initialChunkCount + " chunks");
                }
                boolean foundBuild = client.initialBlockUpdates.stream()
                        .anyMatch(update -> update.x == 0 && update.y == 64 && update.z == 0
                                && update.state == FlatWorld.STONE);
                if (!foundBuild) {
                    throw new AssertionError("Restored join did not send the saved placed block: "
                            + client.initialBlockUpdates);
                }
                if (!"Saver joined the game".equals(client.joinChat)) {
                    throw new AssertionError("Unexpected join chat after restart: " + client.joinChat);
                }
            } finally {
                client.close();
            }
            if (running.error().get() != null) {
                throw running.error().get();
            }
        }
    }

    private static void verifyAutosave(ServerConfig config, GameData gameData, Path worldDirectory,
                                       UUID playerId, SessionAuthenticator authenticator) throws Exception {
        long autosaveInterval = 30;
        try (var running = LoginTestSupport.start(config, gameData, worldDirectory, authenticator, autosaveInterval)) {
            SavingClient client = new SavingClient(running.port(), "AutoSaver");
            try {
                client.sendUseItemOn(0, 63, 0, 1, 3);
                requireBlock(client.readBlockUpdate(), 0, 64, 0, FlatWorld.STONE);
                client.readBlockChangedAck(3);

                client.sendMovePlayerPosRot(5.5, 64.0, 1.5, 45.0f, 10.0f, true);
                client.sendChat("autosave marker");
                client.readSystemChat("<AutoSaver> autosave marker");

                WorldStorage storage = new WorldStorage(worldDirectory);
                waitFor(() -> {
                    try {
                        FlatWorld loaded = storage.loadWorld();
                        if (loaded.blockState(0, 64, 0) != FlatWorld.STONE) {
                            return false;
                        }
                        Optional<PlayerState> player = storage.loadPlayer(playerId);
                        return player.isPresent()
                                && player.get().x() == 5.5
                                && player.get().y() == 64.0
                                && player.get().z() == 1.5
                                && player.get().yaw() == 45.0f
                                && player.get().pitch() == 10.0f;
                    } catch (IOException exception) {
                        return false;
                    }
                }, "autosave to write the block and moved player");
            } finally {
                client.close();
            }
            if (running.error().get() != null) {
                throw running.error().get();
            }
        }
    }

    private static void requirePosition(Position actual, PlayerState expected, String field) {
        if (Double.doubleToLongBits(actual.x) != Double.doubleToLongBits(expected.x())
                || Double.doubleToLongBits(actual.y) != Double.doubleToLongBits(expected.y())
                || Double.doubleToLongBits(actual.z) != Double.doubleToLongBits(expected.z())
                || Float.floatToIntBits(actual.yaw) != Float.floatToIntBits(expected.yaw())
                || Float.floatToIntBits(actual.pitch) != Float.floatToIntBits(expected.pitch())) {
            throw new AssertionError(field + " expected (" + expected.x() + ", " + expected.y() + ", "
                    + expected.z() + ", " + expected.yaw() + ", " + expected.pitch() + ") but was " + actual);
        }
    }

    private static void requireCenter(Center actual, int x, int z) {
        if (actual.x != x || actual.z != z) {
            throw new AssertionError("Chunk cache center expected (" + x + ", " + z + ") but was " + actual);
        }
    }

    private static void requireBlock(BlockUpdate update, int x, int y, int z, int state) {
        if (update.x != x || update.y != y || update.z != z || update.state != state) {
            throw new AssertionError("Block update expected (" + x + ", " + y + ", " + z + ", " + state
                    + ") but was " + update);
        }
    }

    private static UUID offlineUuid(String username) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
    }

    private static void waitFor(Check check, String description) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (check.ok()) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for " + description);
    }

    @FunctionalInterface
    private interface Check {
        boolean ok() throws Exception;
    }

    private static final class SavingClient implements AutoCloseable {
        private final String username;
        private final UUID uuid;
        private final Socket socket;
        private final DataInputStream input;
        private final DataOutputStream output;
        private final Position initialPosition;
        private final Center initialCenter;
        private final int initialChunkCount;
        private final List<BlockUpdate> initialBlockUpdates = new ArrayList<>();
        private final String joinChat;

        private SavingClient(int port, String username) throws Exception {
            this.username = username;
            this.uuid = offlineUuid(username);
            socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(5_000);
            DataInputStream rawInput = new DataInputStream(socket.getInputStream());
            DataOutputStream rawOutput = new DataOutputStream(socket.getOutputStream());
            input = rawInput;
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
            if (finished.readUnsignedByte() != 2) {
                throw new AssertionError("Login Finished did not announce compression");
            }
            assertEmpty(finished, "Login Finished");
            PacketCodec.writePacket(rawOutput, LoginTestSupport.packet(3).toByteArray());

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
            playLogin.readInt();

            DataInputStream spawn = readPacket();
            assertVarInt(spawn, 0x64, "Default Spawn Position packet ID");

            DataInputStream position = readPacket();
            assertVarInt(position, 0x4A, "Player Position packet ID");
            assertVarInt(position, 0, "Player Position teleport id");
            double x = position.readDouble();
            double y = position.readDouble();
            double z = position.readDouble();
            position.readDouble();
            position.readDouble();
            position.readDouble();
            float yaw = position.readFloat();
            float pitch = position.readFloat();
            if (position.readInt() != 0) {
                throw new AssertionError("Player Position should not use relative flags");
            }
            assertEmpty(position, "Player Position");
            initialPosition = new Position(x, y, z, yaw, pitch);

            DataInputStream gameEvent = readPacket();
            assertVarInt(gameEvent, 0x28, "Game Event packet ID");
            DataInputStream center = readPacket();
            assertVarInt(center, 0x61, "Set Chunk Cache Center packet ID");
            int centerX = PacketCodec.readVarInt(center);
            int centerZ = PacketCodec.readVarInt(center);
            assertEmpty(center, "Set Chunk Cache Center");
            initialCenter = new Center(centerX, centerZ);
            DataInputStream batchStart = readPacket();
            assertVarInt(batchStart, 0x0D, "Chunk Batch Start packet ID");

            int chunkCount = 0;
            while (true) {
                DataInputStream next = readPacket();
                int id = PacketCodec.readVarInt(next);
                if (id == 0x0C) {
                    assertVarInt(next, chunkCount, "Chunk Batch Finished size");
                    break;
                }
                if (id != 0x2F) {
                    throw new AssertionError("Expected chunk packet during join, got 0x"
                            + Integer.toHexString(id));
                }
                chunkCount++;
            }
            initialChunkCount = chunkCount;

            boolean gotPlayerInfo = false;
            String joinText = null;
            while (!gotPlayerInfo || joinText == null) {
                DataInputStream next = readPacket();
                int id = PacketCodec.readVarInt(next);
                if (id == 0x09) {
                    long packed = next.readLong();
                    int state = PacketCodec.readVarInt(next);
                    assertEmpty(next, "Block Update");
                    initialBlockUpdates.add(new BlockUpdate(FlatWorld.blockX(packed), FlatWorld.blockY(packed),
                            FlatWorld.blockZ(packed), state));
                } else if (id == 0x48) {
                    gotPlayerInfo = true;
                } else if (id == 0x7D) {
                    joinText = readChatContent(next);
                } else {
                    throw new AssertionError("Unexpected play packet after join chunks: 0x"
                            + Integer.toHexString(id));
                }
            }
            joinChat = joinText;
            sendAcceptTeleportation(0, x, y, z, yaw, pitch);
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

        private void sendUseItemOn(int blockX, int blockY, int blockZ, int direction, int sequence)
                throws IOException {
            ByteArrayOutputStream packet = LoginTestSupport.packet(0x42);
            DataOutputStream data = new DataOutputStream(packet);
            PacketCodec.writeVarInt(packet, 0);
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
            packet.write(0);
            PacketCodec.writeVarInt(packet, 0);
            packet.write(new byte[]{0, 0, 0});
            packet.write(0);
            PacketCodec.writePacket(output, packet.toByteArray(), THRESHOLD);
        }

        private BlockUpdate readBlockUpdate() throws IOException {
            DataInputStream next = readPacket();
            assertVarInt(next, 0x09, "Block Update packet ID");
            long packed = next.readLong();
            int state = PacketCodec.readVarInt(next);
            assertEmpty(next, "Block Update");
            return new BlockUpdate(FlatWorld.blockX(packed), FlatWorld.blockY(packed), FlatWorld.blockZ(packed),
                    state);
        }

        private void readBlockChangedAck(int expectedSequence) throws IOException {
            DataInputStream next = readPacket();
            assertVarInt(next, 0x05, "Block Changed Ack packet ID");
            assertVarInt(next, expectedSequence, "Block Changed Ack sequence");
            assertEmpty(next, "Block Changed Ack");
        }

        private void readSystemChat(String expectedText) throws IOException {
            DataInputStream next = readPacket();
            assertVarInt(next, 0x7D, "System Chat packet ID");
            String actual = readChatContent(next);
            if (!expectedText.equals(actual)) {
                throw new AssertionError("System Chat expected '" + expectedText + "' but was '" + actual + "'");
            }
        }

        private void readChunkCacheCenter(int expectedX, int expectedZ) throws IOException {
            while (true) {
                DataInputStream next = readPacket();
                int id = PacketCodec.readVarInt(next);
                if (id == 0x61) {
                    int x = PacketCodec.readVarInt(next);
                    int z = PacketCodec.readVarInt(next);
                    assertEmpty(next, "Set Chunk Cache Center");
                    requireCenter(new Center(x, z), expectedX, expectedZ);
                    return;
                }
            }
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

        private static String readChatContent(DataInputStream input) throws IOException {
            byte[] content = input.readAllBytes();
            if (content.length == 0 || content[content.length - 1] != 0) {
                throw new AssertionError("System Chat should not be an overlay message");
            }
            Object decoded = NbtCodec.readAnonymous(Arrays.copyOf(content, content.length - 1));
            if (!(decoded instanceof Map<?, ?> map) || !(map.get("text") instanceof String text)) {
                throw new AssertionError("System Chat has no text: " + decoded);
            }
            return text;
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

        private static void assertEmpty(DataInputStream input, String packet) throws IOException {
            if (input.available() != 0) {
                throw new AssertionError(packet + " has " + input.available() + " unexpected trailing bytes");
            }
        }
    }

    private record Position(double x, double y, double z, float yaw, float pitch) {
    }

    private record Center(int x, int z) {
    }

    private record BlockUpdate(int x, int y, int z, int state) {
    }
}
