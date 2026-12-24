package nebulaserver.bootstrap;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Properties;

public final class Eula {
    public static final String FILE_NAME = "eula.txt";

    private static final String DEFAULT_EULA = """
            # NebulaServer needs you to accept the Minecraft EULA before it can run.
            # Read the EULA at https://aka.ms/MinecraftEULA
            # Change the line below to eula=true if you accept the EULA.
            eula=false
            """;

    private Eula() {
    }

    /**
     * Checks eula.txt. Creates it with eula=false when it is missing.
     *
     * @return true only when eula.txt has eula=true
     */
    public static boolean requireAccepted(Path root) throws IOException {
        Path file = root.resolve(FILE_NAME);
        if (!Files.exists(file)) {
            Files.writeString(file, DEFAULT_EULA, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return false;
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid " + FILE_NAME + ": " + exception.getMessage(), exception);
        }
        return "true".equalsIgnoreCase(properties.getProperty("eula", "").trim());
    }
}
