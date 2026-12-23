package nebulaserver.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

public final class FirstRunSetup {
    private static final String DEFAULT_PROPERTIES = """
            server-ip=127.0.0.1
            server-port=25565
            motd=A server built from scratch
            max-players=20
            online-mode=false
            view-distance=8
            compression-threshold=256
            """;

    private FirstRunSetup() {
    }

    public static void initialize(Path root) throws IOException {
        Files.createDirectories(root);
        Files.createDirectories(root.resolve("world"));
        Files.createDirectories(root.resolve("logs"));
        Files.createDirectories(root.resolve("data"));

        createIfMissing(root.resolve("server.properties"), DEFAULT_PROPERTIES);
        createIfMissing(root.resolve("logs/latest.log"), "");
        createIfMissing(root.resolve("whitelist.json"), "[]\n");
        createIfMissing(root.resolve("ops.json"), "[]\n");
        createIfMissing(root.resolve("banned-players.json"), "[]\n");
    }

    private static void createIfMissing(Path file, String contents) throws IOException {
        try {
            Files.writeString(file, contents, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (java.nio.file.FileAlreadyExistsException ignored) {
            // Existing server data and administrator edits are intentionally preserved.
        }
    }
}
