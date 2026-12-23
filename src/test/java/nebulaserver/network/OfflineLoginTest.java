package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

public final class OfflineLoginTest {
    private OfflineLoginTest() {
    }

    public static void run() throws IOException {
        Path root = Files.createTempDirectory("nebula-offline-login-");
        StatusServer server = null;
        try {
            writeGameData(root);
            GameData gameData = GameData.load(root);
            ServerConfig config = new ServerConfig("127.0.0.1", 0, "Test", 20, 8, 32, false);
            server = new StatusServer(config, gameData);
            StatusServer runningServer = server;
            AtomicReference<IOException> serverError = new AtomicReference<>();
            Thread.startVirtualThread(() -> {
                try {
                    runningServer.run();
                } catch (IOException exception) {
                    serverError.set(exception);
                }
            });

            verifyLogin(runningServer.localPort(), gameData.registryPackets().size());
            if (serverError.get() != null) {
                throw serverError.get();
            }
        } finally {
            if (server != null) {
                server.close();
            }
            try (var paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.delete(path);
                    } catch (IOException exception) {
                        throw new java.io.UncheckedIOException(exception);
                    }
                });
            } catch (java.io.UncheckedIOException exception) {
                throw exception.getCause();
            }
        }
    }

    private static void verifyLogin(int port, int expectedRegistries) throws IOException {
        String username = "M2Tester";
        int threshold = 32;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            var input = socket.getInputStream();
            var output = socket.getOutputStream();
            PacketCodec.writePacket(output, handshake(port));
            PacketCodec.writePacket(output, loginStart());

            DataInputStream compression = packetInput(PacketCodec.readPacket(input));
            if (PacketCodec.readVarInt(compression) != 3 || PacketCodec.readVarInt(compression) != threshold) {
                throw new AssertionError("Server did not enable the configured compression threshold");
            }

            DataInputStream success = packetInput(PacketCodec.readPacket(input, threshold));
            if (PacketCodec.readVarInt(success) != 2) {
                throw new AssertionError("Expected Login Success");
            }
            UUID expectedUuid = UUID.nameUUIDFromBytes(
                    ("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            UUID actualUuid = new UUID(success.readLong(), success.readLong());
            if (!expectedUuid.equals(actualUuid) || !username.equals(readString(success))) {
                throw new AssertionError("Login Success did not contain the offline player identity");
            }
            if (PacketCodec.readVarInt(success) != 0) {
                throw new AssertionError("Offline Login Success unexpectedly contained properties");
            }
            success.readLong();
            success.readLong();
            success.readByte();
            if (success.available() != 0) {
                throw new AssertionError("Unexpected data in Login Success");
            }

            PacketCodec.writePacket(output, packet(3).toByteArray(), threshold);
            int registryCount = 0;
            boolean gotTags = false;
            while (true) {
                DataInputStream configuration = packetInput(PacketCodec.readPacket(input, threshold));
                int id = PacketCodec.readVarInt(configuration);
                if (id == 0x07) {
                    registryCount++;
                } else if (id == 0x0e) {
                    gotTags = true;
                } else if (id == 0x03) {
                    break;
                }
            }
            if (registryCount != expectedRegistries || !gotTags) {
                throw new AssertionError("Configuration did not send registries and tags");
            }

            PacketCodec.writePacket(output, packet(3).toByteArray(), threshold);
            List<Integer> playPackets = new java.util.ArrayList<>();
            while (!playPackets.contains(0x28)) {
                DataInputStream play = packetInput(PacketCodec.readPacket(input, threshold));
                playPackets.add(PacketCodec.readVarInt(play));
            }
            if (!playPackets.containsAll(List.of(0x33, 0x64, 0x4a))) {
                throw new AssertionError("Play login did not send login, spawn, and position packets");
            }
        }
    }

    private static byte[] handshake(int port) throws IOException {
        ByteArrayOutputStream packet = packet(0);
        PacketCodec.writeVarInt(packet, 779);
        writeString(packet, "127.0.0.1");
        new java.io.DataOutputStream(packet).writeShort(port);
        PacketCodec.writeVarInt(packet, 2);
        return packet.toByteArray();
    }

    private static byte[] loginStart() throws IOException {
        ByteArrayOutputStream loginStart = packet(0);
        writeString(loginStart, "M2Tester");
        UUID clientUuid = UUID.randomUUID();
        new java.io.DataOutputStream(loginStart).writeLong(clientUuid.getMostSignificantBits());
        new java.io.DataOutputStream(loginStart).writeLong(clientUuid.getLeastSignificantBits());
        return loginStart.toByteArray();
    }

    private static void writeGameData(Path root) throws IOException {
        Files.createDirectories(root.resolve("reports"));
        Files.writeString(root.resolve("reports/registries.json"), """
                {"minecraft:block":{"entries":{"minecraft:air":{"protocol_id":0}}}}
                """);
        for (String registry : GameData.synchronizedRegistries()) {
            String[] identifier = registry.split(":", 2);
            String entry = registry.equals("minecraft:dimension_type") ? "overworld" : "fixture";
            Path file = root.resolve("data").resolve(identifier[0]).resolve(identifier[1])
                    .resolve(entry + ".json");
            Files.createDirectories(file.getParent());
            Files.writeString(file, "{}");
        }
        Path tag = root.resolve("data/minecraft/tags/block/air.json");
        Files.createDirectories(tag.getParent());
        Files.writeString(tag, "{\"values\":[\"minecraft:air\"]}");
    }

    private static ByteArrayOutputStream packet(int id) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PacketCodec.writeVarInt(output, id);
        return output;
    }

    private static void writeString(ByteArrayOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        PacketCodec.writeVarInt(output, bytes.length);
        output.write(bytes);
    }

    private static String readString(DataInputStream input) throws IOException {
        int length = PacketCodec.readVarInt(input);
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static DataInputStream packetInput(byte[] packet) {
        return new DataInputStream(new ByteArrayInputStream(packet));
    }
}
