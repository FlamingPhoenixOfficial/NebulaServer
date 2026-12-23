package nebulaserver.network;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public final class GameDataTest {
    private GameDataTest() {
    }

    public static void run() throws IOException {
        Path root = Files.createTempDirectory("nebula-game-data-");
        try {
            String missing = GameData.missingFiles(root);
            if (missing == null || !missing.contains("reports/registries.json")
                    || !missing.contains("data/")) {
                throw new AssertionError("Missing generated data was not reported precisely");
            }

            Files.createDirectories(root.resolve("reports"));
            Files.writeString(root.resolve("reports/registries.json"), """
                    {"minecraft:block":{"entries":{
                      "minecraft:air":{"protocol_id":0},
                      "minecraft:stone":{"protocol_id":1}
                    }}}
                    """);
            writeRegistryEntries(root);
            Files.createDirectories(root.resolve("data/minecraft/tags/block"));
            Files.writeString(root.resolve("data/minecraft/tags/block/solid.json"),
                    "{\"values\":[\"minecraft:stone\"]}");

            GameData data = GameData.load(root);
            if (data.overworldDimensionId() != 0) {
                throw new AssertionError("Unexpected overworld dimension ID");
            }
            if (data.registryPackets().size() < 1) {
                throw new AssertionError("No registry data packets were prepared");
            }
            assertTagPacket(data.tagsPacket());
        } finally {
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

    private static void assertTagPacket(byte[] packet) throws IOException {
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(packet));
        if (PacketCodec.readVarInt(input) != 0x0e) {
            throw new AssertionError("Expected Update Tags packet");
        }
        int registryCount = PacketCodec.readVarInt(input);
        if (registryCount != 1 || !"minecraft:block".equals(readString(input))) {
            throw new AssertionError("Unexpected tag registry group");
        }
        if (PacketCodec.readVarInt(input) != 1 || !"minecraft:solid".equals(readString(input))) {
            throw new AssertionError("Unexpected tag entry");
        }
        if (PacketCodec.readVarInt(input) != 1 || PacketCodec.readVarInt(input) != 1
                || input.available() != 0) {
            throw new AssertionError("Tag IDs were not resolved from the registry report");
        }
    }

    private static void writeRegistryEntries(Path root) throws IOException {
        for (String registry : GameData.synchronizedRegistries()) {
            String[] identifier = registry.split(":", 2);
            String entry = registry.equals("minecraft:dimension_type") ? "overworld" : "fixture";
            Path file = root.resolve("data").resolve(identifier[0]).resolve(identifier[1])
                    .resolve(entry + ".json");
            Files.createDirectories(file.getParent());
            Files.writeString(file, "{}");
        }
        Files.createDirectories(root.resolve("data/minecraft/tags"));
    }

    private static String readString(DataInputStream input) throws IOException {
        int length = PacketCodec.readVarInt(input);
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }
}
