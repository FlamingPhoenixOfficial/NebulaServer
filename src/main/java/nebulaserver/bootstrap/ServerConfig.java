package nebulaserver.bootstrap;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public record ServerConfig(String address, int port, String motd, int maxPlayers) {
    public static ServerConfig load(Path file) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }

        String address = properties.getProperty("server-ip", "127.0.0.1").trim();
        String motd = properties.getProperty("motd", "A server built from scratch");
        int port = parseInt(properties, "server-port", 25565, 1, 65535);
        int maxPlayers = parseInt(properties, "max-players", 20, 1, Integer.MAX_VALUE);
        return new ServerConfig(address, port, motd, maxPlayers);
    }

    private static int parseInt(Properties properties, String key, int defaultValue, int min, int max)
            throws IOException {
        String value = properties.getProperty(key, Integer.toString(defaultValue)).trim();
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < min || parsed > max) {
                throw new IOException("Property " + key + " must be between " + min + " and " + max);
            }
            return parsed;
        } catch (NumberFormatException exception) {
            throw new IOException("Property " + key + " must be an integer", exception);
        }
    }
}
