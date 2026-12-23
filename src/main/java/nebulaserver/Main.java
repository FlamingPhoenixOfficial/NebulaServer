package nebulaserver;

import nebulaserver.bootstrap.FirstRunSetup;
import nebulaserver.bootstrap.ServerConfig;
import nebulaserver.network.GameData;
import nebulaserver.network.StatusServer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.logging.ConsoleHandler;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

public final class Main {
    private static final Logger LOGGER = Logger.getLogger("NebulaServer");

    private Main() {
    }

    public static void main(String[] args) throws IOException {
        Path root = Path.of(".").toAbsolutePath().normalize();
        FirstRunSetup.initialize(root);
        configureLogging(root.resolve("logs/latest.log"));

        ServerConfig config = ServerConfig.load(root.resolve("server.properties"));
        if (config.onlineMode()) {
            throw new IOException("online-mode=true is not supported until milestone 3");
        }
        Path dataDirectory = root.resolve("data");
        String missingData = GameData.missingFiles(dataDirectory);
        GameData gameData = missingData == null ? GameData.load(dataDirectory) : null;
        if (missingData != null) {
            LOGGER.warning(missingData);
        }
        StatusServer server = new StatusServer(config, gameData);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.close();
            } catch (IOException exception) {
                LOGGER.log(Level.SEVERE, "Could not close the server socket", exception);
            }
        }, "shutdown"));

        LOGGER.info("Starting NebulaServer for Minecraft 26.4.1");
        server.run();
    }

    private static void configureLogging(Path logFile) throws IOException {
        Logger rootLogger = Logger.getLogger("");
        for (var handler : rootLogger.getHandlers()) {
            rootLogger.removeHandler(handler);
        }

        ConsoleHandler console = new ConsoleHandler();
        console.setFormatter(new SimpleFormatter());
        rootLogger.addHandler(console);

        FileHandler file = new FileHandler(logFile.toString(), true);
        file.setFormatter(new SimpleFormatter());
        rootLogger.addHandler(file);
        rootLogger.setLevel(Level.INFO);
    }
}
