package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

public final class OfflineLoginTest {
    private OfflineLoginTest() {
    }

    public static void run() throws IOException {
        Path root = Files.createTempDirectory("nebula-offline-login-");
        try {
            LoginTestSupport.writeGameData(root);
            GameData gameData = GameData.load(root);
            ServerConfig config = new ServerConfig("127.0.0.1", 0, "Test", 20, 8, 32, false);
            try (var running = LoginTestSupport.start(config, gameData, root.resolve("world"), (username, serverId) -> {
                throw new AssertionError("Offline login must not contact the session server");
            })) {
                verifyLogin(running.port(), gameData.registryPackets().size());
                if (running.error().get() != null) {
                    throw running.error().get();
                }
            }
        } finally {
            LoginTestSupport.deleteTree(root);
        }
    }

    private static void verifyLogin(int port, int expectedRegistries) throws IOException {
        String username = "M2Tester";
        int threshold = 32;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            var input = socket.getInputStream();
            var output = socket.getOutputStream();
            PacketCodec.writePacket(output, LoginTestSupport.handshake(port));
            PacketCodec.writePacket(output, LoginTestSupport.loginStart(username));

            DataInputStream compression = LoginTestSupport.packetInput(PacketCodec.readPacket(input));
            if (PacketCodec.readVarInt(compression) != 3
                    || PacketCodec.readVarInt(compression) != threshold
                    || compression.available() != 0) {
                throw new AssertionError("Server did not announce the configured compression threshold");
            }

            DataInputStream finished = LoginTestSupport.packetInput(PacketCodec.readPacket(input));
            if (PacketCodec.readVarInt(finished) != 2) {
                throw new AssertionError("Expected Login Finished");
            }
            UUID expectedUuid = UUID.nameUUIDFromBytes(
                    ("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            UUID actualUuid = new UUID(finished.readLong(), finished.readLong());
            if (!expectedUuid.equals(actualUuid) || !username.equals(LoginTestSupport.readString(finished))) {
                throw new AssertionError("Login Finished did not contain the offline player identity");
            }
            if (PacketCodec.readVarInt(finished) != 0) {
                throw new AssertionError("Offline Login Finished unexpectedly contained properties");
            }
            finished.readLong();
            finished.readLong();
            if (finished.readUnsignedByte() != 2) {
                throw new AssertionError("Login Finished did not announce compression");
            }
            if (finished.available() != 0) {
                throw new AssertionError("Unexpected data in Login Finished");
            }

            PacketCodec.writePacket(output, LoginTestSupport.packet(3).toByteArray());
            int registryCount = LoginTestSupport.readPlayPackets(input, output, threshold);
            if (registryCount != expectedRegistries) {
                throw new AssertionError("Configuration did not send all registries");
            }
        }
    }
}
