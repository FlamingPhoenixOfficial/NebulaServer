package nebulaserver;

import nebulaserver.bootstrap.DataProvisioner;
import nebulaserver.bootstrap.Eula;
import nebulaserver.bootstrap.FirstRunSetup;
import nebulaserver.bootstrap.ServerConfig;
import nebulaserver.network.GameData;
import nebulaserver.network.StatusServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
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
        if (!Eula.requireAccepted(root)) {
            System.out.println("NebulaServer cannot start until you accept the Minecraft EULA.");
            System.out.println("Open eula.txt in this folder, set eula=true, and save it.");
            System.out.println("Read the EULA at https://aka.ms/MinecraftEULA");
            System.out.println("Then run NebulaServer again.");
            return;
        }
        FirstRunSetup.initialize(root);
        configureLogging(root.resolve("logs/latest.log"));

        ServerConfig config = ServerConfig.load(root.resolve("server.properties"));
        Path dataDirectory = root.resolve("data");
        GameData gameData = loadGameData(dataDirectory);
        if (gameData == null) {
            LOGGER.info("Game data is missing or unreadable. Preparing it automatically.");
            try {
                DataProvisioner.provision(root, LOGGER);
                gameData = GameData.load(dataDirectory);
            } catch (IOException exception) {
                LOGGER.log(Level.WARNING, "Could not prepare game data automatically: " + exception.getMessage()
                        + ". Players cannot log in until the data is available. "
                        + "Check the internet connection and restart the server.", exception);
            }
        }
        StatusServer server = new StatusServer(config, gameData, root.resolve("world"));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.close();
            } catch (IOException exception) {
                LOGGER.log(Level.SEVERE, "Could not save the world and close the server", exception);
            }
        }, "shutdown"));
        startConsole(server);

        LOGGER.info("Starting NebulaServer for Minecraft 26.4.1");
        server.run();
    }

    private static void startConsole(StatusServer server) {
        Thread.startVirtualThread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if ("stop".equalsIgnoreCase(line.trim())) {
                        LOGGER.info("Stopping the server");
                        try {
                            server.close();
                        } catch (IOException exception) {
                            LOGGER.log(Level.SEVERE, "Could not save the world before exit", exception);
                        }
                        return;
                    }
                }
            } catch (IOException exception) {
                LOGGER.log(Level.FINE, "Console input could not be read", exception);
            }
        });
    }

    private static GameData loadGameData(Path dataDirectory) {
        if (GameData.missingFiles(dataDirectory) != null) {
            return null;
        }
        try {
            return GameData.load(dataDirectory);
        } catch (IOException exception) {
            LOGGER.log(Level.WARNING, "Existing game data could not be loaded: " + exception.getMessage());
            return null;
        }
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
