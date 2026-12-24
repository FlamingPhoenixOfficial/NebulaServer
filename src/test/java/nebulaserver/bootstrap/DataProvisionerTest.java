package nebulaserver.bootstrap;

import nebulaserver.network.GameData;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class DataProvisionerTest {
    private static final String VERSION_JSON_URL =
            "https://piston-meta.mojang.com/v1/packages/2e78ccd27d8b41f8450ba452a9d47689ee544578/26.4.1.json";
    private static final String SERVER_JAR_URL =
            "https://piston-data.mojang.com/v1/objects/20079a472e74225dc17f924ae69eb7710b372f58/server.jar";
    private static final String SERVER_JAR_SHA1 = "20079a472e74225dc17f924ae69eb7710b372f58";

    private DataProvisionerTest() {
    }

    public static void run() throws IOException {
        checkManifestParsing();
        checkInstallAndLoad();
    }

    private static void checkManifestParsing() throws IOException {
        String manifest = """
                {"latest":{"release":"26.4.1","snapshot":"26.4.1"},"versions":[
                  {"id":"26.4","type":"release","url":"https://piston-meta.mojang.com/v1/packages/aaa/26.4.json"},
                  {"id":"26.4.1","type":"release","url":"%s"}
                ]}
                """.formatted(VERSION_JSON_URL);
        if (!DataProvisioner.findVersionUrl(manifest, "26.4.1").equals(VERSION_JSON_URL)) {
            throw new AssertionError("Version manifest lookup returned the wrong version URL");
        }
        expectFailure(() -> DataProvisioner.findVersionUrl(manifest, "26.4.2"),
                "Missing Minecraft version should fail manifest lookup");

        String version = """
                {"id":"26.4.1","downloads":{"client":{"url":"https://piston-data.mojang.com/x/client.jar"},
                 "server":{"sha1":"%s","size":64187408,"url":"%s"}}}
                """.formatted(SERVER_JAR_SHA1, SERVER_JAR_URL);
        DataProvisioner.ServerDownload download = DataProvisioner.parseServerDownload(version, "26.4.1");
        if (!download.url().equals(SERVER_JAR_URL) || !download.sha1().equals(SERVER_JAR_SHA1)) {
            throw new AssertionError("Version description lookup returned the wrong server download");
        }
        expectFailure(() -> DataProvisioner.parseServerDownload(version, "26.4.2"),
                "Wrong version id should fail version description lookup");
        String badHash = version.replace(SERVER_JAR_SHA1, "not-a-sha1");
        expectFailure(() -> DataProvisioner.parseServerDownload(badHash, "26.4.1"),
                "Invalid SHA-1 should fail version description lookup");
        String badUrl = version.replace(SERVER_JAR_URL, "http://example.com/server.jar");
        expectFailure(() -> DataProvisioner.parseServerDownload(badUrl, "26.4.1"),
                "Non-Mojang download URL should fail version description lookup");
    }

    private static void expectFailure(ThrowingAction action, String message) throws IOException {
        try {
            action.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws IOException;
    }

    private static void checkInstallAndLoad() throws IOException {
        Path root = Files.createTempDirectory("nebula-provision-");
        try {
            Path generated = root.resolve("generated");
            Files.createDirectories(generated.resolve("reports"));
            Files.writeString(generated.resolve("reports/registries.json"), """
                    {"minecraft:block":{"entries":{"minecraft:air":{"protocol_id":0}}}}
                    """);
            for (String registry : GameData.synchronizedRegistries()) {
                String[] identifier = registry.split(":", 2);
                String entry = registry.equals("minecraft:dimension_type") ? "overworld" : "fixture";
                Path file = generated.resolve("data").resolve(identifier[0]).resolve(identifier[1])
                        .resolve(entry + ".json");
                Files.createDirectories(file.getParent());
                Files.writeString(file, "{}");
            }
            Path tag = generated.resolve("data/minecraft/tags/block/air.json");
            Files.createDirectories(tag.getParent());
            Files.writeString(tag, "{\"values\":[\"minecraft:air\"]}");

            Path dataDirectory = root.resolve("data");
            Files.createDirectories(dataDirectory.resolve("data"));
            Files.writeString(dataDirectory.resolve("data/stale.txt"), "old");

            DataProvisioner.installGeneratedData(generated, dataDirectory);
            if (Files.exists(dataDirectory.resolve("data/stale.txt"))) {
                throw new AssertionError("Installing generated data did not replace old partial data");
            }
            if (Files.exists(dataDirectory.resolve("data.tmp"))
                    || Files.exists(dataDirectory.resolve("reports/registries.json.tmp"))) {
                throw new AssertionError("Temporary data files were left behind");
            }
            GameData data = GameData.load(dataDirectory);
            if (data.registryPackets().isEmpty()) {
                throw new AssertionError("Installed generated data could not be loaded");
            }
        } finally {
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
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
}
