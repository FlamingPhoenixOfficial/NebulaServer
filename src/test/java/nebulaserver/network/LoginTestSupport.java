package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

final class LoginTestSupport {
    static final int PROTOCOL_VERSION = 779;

    private LoginTestSupport() {
    }

    static RunningServer start(ServerConfig config, GameData gameData, Path worldDirectory,
                               SessionAuthenticator authenticator) throws IOException {
        return start(config, gameData, worldDirectory, authenticator, Long.MAX_VALUE);
    }

    static RunningServer start(ServerConfig config, GameData gameData, Path worldDirectory,
                               SessionAuthenticator authenticator, long autosaveIntervalMillis) throws IOException {
        StatusServer server = new StatusServer(config, gameData, authenticator, worldDirectory,
                autosaveIntervalMillis);
        AtomicReference<IOException> error = new AtomicReference<>();
        Thread.startVirtualThread(() -> {
            try {
                server.run();
            } catch (IOException exception) {
                error.set(exception);
            }
        });
        return new RunningServer(server, error);
    }

    static void writeGameData(Path root) throws IOException {
        Files.createDirectories(root.resolve("reports"));
        Files.writeString(root.resolve("reports/registries.json"), """
                {"minecraft:block":{"entries":{"minecraft:air":{"protocol_id":0}}},
                 "minecraft:entity_type":{"entries":{"minecraft:player":{"protocol_id":161}}}}
                """);
        for (String registry : GameData.synchronizedRegistries()) {
            String[] identifier = registry.split(":", 2);
            String entry = registry.equals("minecraft:dimension_type") ? "overworld" : "fixture";
            Path file = root.resolve("data").resolve(identifier[0]).resolve(identifier[1])
                    .resolve(entry + ".json");
            Files.createDirectories(file.getParent());
            Files.writeString(file, "{}");
        }
        Path extraDimension = root.resolve("data/minecraft/dimension_type/aaa.json");
        Files.createDirectories(extraDimension.getParent());
        Files.writeString(extraDimension, "{}");
        Path tag = root.resolve("data/minecraft/tags/block/air.json");
        Files.createDirectories(tag.getParent());
        Files.writeString(tag, "{\"values\":[\"minecraft:air\"]}");
    }

    static byte[] handshake(int port) throws IOException {
        ByteArrayOutputStream packet = packet(0);
        PacketCodec.writeVarInt(packet, PROTOCOL_VERSION);
        writeString(packet, "127.0.0.1");
        new java.io.DataOutputStream(packet).writeShort(port);
        PacketCodec.writeVarInt(packet, 2);
        return packet.toByteArray();
    }

    static byte[] loginStart(String username) throws IOException {
        ByteArrayOutputStream loginStart = packet(0);
        writeString(loginStart, username);
        UUID clientUuid = UUID.randomUUID();
        new java.io.DataOutputStream(loginStart).writeLong(clientUuid.getMostSignificantBits());
        new java.io.DataOutputStream(loginStart).writeLong(clientUuid.getLeastSignificantBits());
        return loginStart.toByteArray();
    }

    static ByteArrayOutputStream packet(int id) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PacketCodec.writeVarInt(output, id);
        return output;
    }

    static void writeString(ByteArrayOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        PacketCodec.writeVarInt(output, bytes.length);
        output.write(bytes);
    }

    static String readString(DataInputStream input) throws IOException {
        int length = PacketCodec.readVarInt(input);
        if (length < 0 || length > input.available()) {
            throw new IOException("Invalid string length in test client: " + length);
        }
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static void writeByteArray(ByteArrayOutputStream output, byte[] bytes) throws IOException {
        PacketCodec.writeVarInt(output, bytes.length);
        output.write(bytes);
    }

    static byte[] readByteArray(DataInputStream input, int maxBytes) throws IOException {
        int length = PacketCodec.readVarInt(input);
        if (length < 0 || length > maxBytes || length > input.available()) {
            throw new IOException("Invalid byte array length in test client: " + length);
        }
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return bytes;
    }

    static DataInputStream packetInput(byte[] packet) {
        return new DataInputStream(new ByteArrayInputStream(packet));
    }

    static int readPlayPackets(InputStream input, OutputStream output, int threshold) throws IOException {
        int registryCount = 0;
        boolean gotTags = false;
        while (true) {
            DataInputStream configuration = packetInput(PacketCodec.readPacket(input, threshold));
            int id = PacketCodec.readVarInt(configuration);
            if (id == 0x0F) {
                ByteArrayOutputStream selection = packet(7);
                PacketCodec.writeVarInt(selection, 0);
                PacketCodec.writePacket(output, selection.toByteArray(), threshold);
            } else if (id == 0x07) {
                registryCount++;
            } else if (id == 0x0e) {
                gotTags = true;
            } else if (id == 0x03) {
                break;
            }
        }
        if (!gotTags) {
            throw new AssertionError("Configuration did not send registry tags");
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
        return registryCount;
    }

    static void deleteTree(Path root) throws IOException {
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

    record RunningServer(StatusServer server, AtomicReference<IOException> error) implements AutoCloseable {
        int port() {
            return server.localPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
