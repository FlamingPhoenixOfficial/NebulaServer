package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;

public final class StartupFailureLoggingTest {
    private static final String REMOTE = "/127\\.0\\.0\\.1:\\d+";

    private StartupFailureLoggingTest() {
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("nebula-startup-logs-");
        try {
            LoginTestSupport.writeGameData(root);
            GameData gameData = GameData.load(root);
            ServerConfig config = new ServerConfig("127.0.0.1", 0, "Test", 1, 2, -1, false);
            try (LogCapture logs = new LogCapture();
                 var running = LoginTestSupport.start(config, gameData, root.resolve("world"), (username, serverId) -> {
                     throw new AssertionError("Offline login must not contact the session server");
                 })) {
                verifyLoginFailure(running.port(), logs);
                verifySanitizedUsernameFailure(running.port(), logs);
                verifyConfigurationFailure(running.port(), logs);
                verifyPlayStartFailure(running.port(), logs);
                if (running.error().get() != null) {
                    throw running.error().get();
                }
            }
        } finally {
            LoginTestSupport.deleteTree(root);
        }
    }

    private static void verifyLoginFailure(int port, LogCapture logs) throws Exception {
        logs.clear();
        try (Socket socket = connect(port)) {
            OutputStream output = socket.getOutputStream();
            PacketCodec.writePacket(output, LoginTestSupport.handshake(port));
            PacketCodec.writePacket(output, LoginTestSupport.loginStart("BadLogin!"));
            drainUntilClosed(socket);
        }
        LogRecord record = logs.awaitWarning("Login failed for player 'BadLogin!' from " + REMOTE
                + ": Invalid login start packet");
        requireReason(record, "Invalid login start packet");
    }

    private static void verifySanitizedUsernameFailure(int port, LogCapture logs) throws Exception {
        logs.clear();
        try (Socket socket = connect(port)) {
            OutputStream output = socket.getOutputStream();
            PacketCodec.writePacket(output, LoginTestSupport.handshake(port));
            PacketCodec.writePacket(output, LoginTestSupport.loginStart("Bad\nLogin"));
            drainUntilClosed(socket);
        }
        LogRecord record = logs.awaitWarning("Login failed for player 'Bad\\?Login' from " + REMOTE
                + ": Invalid login start packet");
        requireReason(record, "Invalid login start packet");
    }

    private static void verifyConfigurationFailure(int port, LogCapture logs) throws Exception {
        logs.clear();
        try (Socket socket = connect(port)) {
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            PacketCodec.writePacket(output, LoginTestSupport.handshake(port));
            PacketCodec.writePacket(output, LoginTestSupport.loginStart("CfgFail"));

            DataInputStream finished = LoginTestSupport.packetInput(PacketCodec.readPacket(input));
            if (PacketCodec.readVarInt(finished) != 2) {
                throw new AssertionError("Expected Login Finished before the configuration failure");
            }
            PacketCodec.writePacket(output, LoginTestSupport.packet(3).toByteArray());
            PacketCodec.writePacket(output, LoginTestSupport.packet(50).toByteArray());
            drainUntilClosed(socket);
        }
        LogRecord record = logs.awaitWarning("Configuration failed for player 'CfgFail' from " + REMOTE
                + ": Unknown configuration packet ID: 50");
        requireReason(record, "Unknown configuration packet ID: 50");
    }

    private static void verifyPlayStartFailure(int port, LogCapture logs) throws Exception {
        logs.clear();
        try (Socket first = connect(port)) {
            InputStream firstInput = first.getInputStream();
            OutputStream firstOutput = first.getOutputStream();
            loginAndAcknowledge(firstInput, firstOutput, port, "WatchOne");
            if (LoginTestSupport.readPlayPackets(firstInput, firstOutput, -1) == 0) {
                throw new AssertionError("First player did not receive configuration registries");
            }
            logs.await(record -> record.getLevel().equals(Level.INFO)
                            && record.getMessage() != null
                            && record.getMessage().contains("User WatchOne logged in"),
                    "INFO log for WatchOne entering play");

            try (Socket second = connect(port)) {
                InputStream secondInput = second.getInputStream();
                OutputStream secondOutput = second.getOutputStream();
                loginAndAcknowledge(secondInput, secondOutput, port, "WatchTwo");
                if (LoginTestSupport.readPlayPackets(secondInput, secondOutput, -1) == 0) {
                    throw new AssertionError("Second player did not receive configuration registries");
                }
                LogRecord record = logs.awaitWarning("Play start failed for player 'WatchTwo' from " + REMOTE
                        + ": the server is full \\(1 players\\)");
                if (record.getThrown() != null) {
                    throw new AssertionError("Server-full warning should not carry an exception");
                }
            }
        }
    }

    private static void loginAndAcknowledge(InputStream input, OutputStream output, int port,
                                            String username) throws IOException {
        PacketCodec.writePacket(output, LoginTestSupport.handshake(port));
        PacketCodec.writePacket(output, LoginTestSupport.loginStart(username));
        DataInputStream finished = LoginTestSupport.packetInput(PacketCodec.readPacket(input));
        if (PacketCodec.readVarInt(finished) != 2) {
            throw new AssertionError("Expected Login Finished for " + username);
        }
        PacketCodec.writePacket(output, LoginTestSupport.packet(3).toByteArray());
    }

    private static void drainUntilClosed(Socket socket) throws IOException {
        InputStream input = socket.getInputStream();
        byte[] buffer = new byte[1024];
        while (input.read(buffer) != -1) {
            // Wait for the server to close the connection after logging the failure.
        }
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(5_000);
        return socket;
    }

    private static void requireReason(LogRecord record, String expectedReason) {
        Throwable thrown = record.getThrown();
        if (thrown == null) {
            throw new AssertionError("Warning should include the failure exception for: " + record.getMessage());
        }
        if (!expectedReason.equals(thrown.getMessage())) {
            throw new AssertionError("Warning exception has wrong reason: " + thrown.getMessage());
        }
    }

    private static final class LogCapture extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger("NebulaServer");
        private final Level previousLevel = logger.getLevel();
        private final List<LogRecord> records = new ArrayList<>();

        private LogCapture() {
            setLevel(Level.ALL);
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }

        private synchronized void clear() {
            records.clear();
        }

        private synchronized LogRecord await(Predicate<LogRecord> condition, String description)
                throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                for (LogRecord record : records) {
                    if (condition.test(record)) {
                        return record;
                    }
                }
                wait(20);
            }
            StringBuilder seen = new StringBuilder();
            for (LogRecord record : records) {
                seen.append(System.lineSeparator()).append(record.getLevel()).append(": ")
                        .append(record.getMessage());
            }
            throw new AssertionError("Timed out waiting for " + description + ". Logs seen:" + seen);
        }

        private LogRecord awaitWarning(String regex) throws InterruptedException {
            Pattern pattern = Pattern.compile(regex);
            return await(record -> record.getLevel().equals(Level.WARNING)
                            && record.getMessage() != null
                            && pattern.matcher(record.getMessage()).matches(),
                    "WARNING matching " + regex);
        }

        @Override
        public synchronized void publish(LogRecord record) {
            records.add(record);
            notifyAll();
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
        }
    }
}
