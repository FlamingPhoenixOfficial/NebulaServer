package nebulaserver.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public final class FirstRunSetupTest {
    private FirstRunSetupTest() {
    }

    public static void run() throws IOException {
        Path root = Files.createTempDirectory("nebula-first-run-");
        try {
            FirstRunSetup.initialize(root);
            Path properties = root.resolve("server.properties");
            Files.writeString(properties, "motd=Administrator's server\n");
            FirstRunSetup.initialize(root);
            if (!Files.readString(properties).equals("motd=Administrator's server\n")) {
                throw new AssertionError("First-run setup overwrote an edited properties file");
            }
            for (String file : new String[]{"logs/latest.log", "whitelist.json", "ops.json",
                    "banned-players.json"}) {
                if (!Files.exists(root.resolve(file))) {
                    throw new AssertionError("First-run setup did not create " + file);
                }
            }
            for (String directory : new String[]{"world", "logs", "data"}) {
                if (!Files.isDirectory(root.resolve(directory))) {
                    throw new AssertionError("First-run setup did not create " + directory);
                }
            }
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
}
