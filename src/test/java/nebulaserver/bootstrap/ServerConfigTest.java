package nebulaserver.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public final class ServerConfigTest {
    private ServerConfigTest() {
    }

    public static void run() throws IOException {
        Path root = Files.createTempDirectory("nebula-config-");
        try {
            Path file = root.resolve("server.properties");
            Files.writeString(file, """
                    server-ip=127.0.0.1
                    server-port=25565
                    motd=Test
                    max-players=20
                    view-distance=12
                    compression-threshold=64
                    online-mode=false
                    """);
            ServerConfig config = ServerConfig.load(file);
            if (config.viewDistance() != 12 || config.compressionThreshold() != 64 || config.onlineMode()) {
                throw new AssertionError("Server configuration did not load M2 settings");
            }

            Files.writeString(file, "online-mode=maybe\n");
            try {
                ServerConfig.load(file);
                throw new AssertionError("Invalid online-mode value was accepted");
            } catch (IOException expected) {
                if (!expected.getMessage().contains("online-mode")) {
                    throw expected;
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
