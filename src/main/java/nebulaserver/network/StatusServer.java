package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class StatusServer implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger("NebulaServer");
    private static final int PROTOCOL_VERSION = 779;
    private final ServerConfig config;
    private final GameData gameData;
    private final ServerSocket listener = new ServerSocket();
    private final AtomicInteger onlinePlayers = new AtomicInteger();
    private final AtomicInteger nextEntityId = new AtomicInteger();
    private volatile boolean running = true;

    public StatusServer(ServerConfig config, GameData gameData) throws IOException {
        this.config = config;
        this.gameData = gameData;
        listener.bind(new InetSocketAddress(config.address(), config.port()));
    }

    public void run() throws IOException {
        LOGGER.info(() -> "Listening on " + listener.getLocalSocketAddress());
        while (running) {
            try {
                Socket client = listener.accept();
                Thread.startVirtualThread(() -> handleClient(client));
            } catch (SocketException exception) {
                if (running) {
                    throw exception;
                }
            }
        }
    }

    int localPort() {
        return listener.getLocalPort();
    }

    private void handleClient(Socket client) {
        try (ClientConnection connection = new ClientConnection(client)) {
            client.setSoTimeout(40_000);
            handleConnection(connection);
        } catch (IOException exception) {
            LOGGER.log(Level.FINE, "Closed client connection: " + client.getRemoteSocketAddress(), exception);
        }
    }

    private void handleConnection(ClientConnection connection) throws IOException {
        DataInputStream handshake = packetInput(requirePacket(connection));
        int packetId = PacketCodec.readVarInt(handshake);
        if (packetId != 0) {
            throw new IOException("Expected handshake packet");
        }
        int protocolVersion = PacketCodec.readVarInt(handshake);
        readString(handshake, 255);
        handshake.readUnsignedShort();
        int nextState = PacketCodec.readVarInt(handshake);
        if (handshake.available() != 0) {
            throw new IOException("Unexpected data in handshake packet");
        }

        if (nextState == 1) {
            handleStatus(connection);
        } else if (nextState == 2) {
            if (protocolVersion != PROTOCOL_VERSION) {
                sendDisconnect(connection, 0, "This server requires Minecraft 26.4.1.");
                connection.flush();
                return;
            }
            handleLogin(connection);
        } else {
            throw new IOException("Unsupported handshake state: " + nextState);
        }
    }

    private void handleStatus(ClientConnection connection) throws IOException {
        while (true) {
            byte[] packet = connection.readPacket();
            if (packet == null) {
                return;
            }
            DataInputStream input = packetInput(packet);
            int id = PacketCodec.readVarInt(input);
            if (id == 0) {
                if (input.available() != 0) {
                    throw new IOException("Status request must not contain fields");
                }
                sendStatus(connection);
            } else if (id == 1) {
                if (input.available() != Long.BYTES) {
                    throw new IOException("Ping request must contain one long");
                }
                byte[] payload = input.readAllBytes();
                connection.send(prefixedPacket(1, payload));
                connection.flush();
                return;
            } else {
                throw new IOException("Unknown status packet ID: " + id);
            }
        }
    }

    private void handleLogin(ClientConnection connection) throws IOException {
        DataInputStream loginStart = packetInput(requirePacket(connection));
        if (PacketCodec.readVarInt(loginStart) != 0) {
            throw new IOException("Expected login start packet");
        }
        String username = readString(loginStart, 16);
        loginStart.readLong();
        loginStart.readLong();
        if (loginStart.available() != 0 || !username.matches("[A-Za-z0-9_]{1,16}")) {
            throw new IOException("Invalid login start packet");
        }

        if (gameData == null) {
            String missing = GameData.missingFiles(java.nio.file.Path.of("data"));
            sendDisconnect(connection, 0, missing == null
                    ? "Generated game data could not be loaded."
                    : missing);
            connection.flush();
            return;
        }

        if (config.compressionThreshold() >= 0) {
            ByteArrayOutputStream compression = packet(3);
            PacketCodec.writeVarInt(compression, config.compressionThreshold());
            connection.send(compression.toByteArray());
            connection.enableCompression(config.compressionThreshold());
        }

        UUID playerId = UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream success = packet(2);
        writeUuid(success, playerId);
        GameData.writeString(success, username);
        PacketCodec.writeVarInt(success, 0);
        writeUuid(success, UUID.randomUUID());
        success.write(0);
        connection.send(success.toByteArray());

        DataInputStream acknowledged = packetInput(requirePacket(connection));
        if (PacketCodec.readVarInt(acknowledged) != 3 || acknowledged.available() != 0) {
            throw new IOException("Expected login acknowledged packet");
        }

        sendConfiguration(connection);
        awaitConfigurationAcknowledgement(connection);
        sendPlayLogin(connection, nextEntityId.incrementAndGet());
        connection.enterPlay();
        connection.flush();

        int playerCount = onlinePlayers.incrementAndGet();
        if (playerCount > config.maxPlayers()) {
            onlinePlayers.decrementAndGet();
            sendDisconnect(connection, 0x21, "The server is full.");
            connection.flush();
            return;
        }
        try {
            handlePlay(connection);
        } finally {
            onlinePlayers.decrementAndGet();
        }
    }

    private void sendConfiguration(ClientConnection connection) throws IOException {
        for (byte[] registryPacket : gameData.registryPackets()) {
            connection.send(registryPacket);
        }
        connection.send(gameData.tagsPacket());
        connection.send(packet(0x03).toByteArray());
        connection.flush();
    }

    private static void awaitConfigurationAcknowledgement(ClientConnection connection) throws IOException {
        while (true) {
            byte[] packet = requirePacket(connection);
            DataInputStream input = packetInput(packet);
            int id = PacketCodec.readVarInt(input);
            if (id == 3) {
                if (input.available() != 0) {
                    throw new IOException("Finish configuration acknowledgement must be empty");
                }
                return;
            }
            if (id < 0 || id > 9) {
                throw new IOException("Unknown configuration packet ID: " + id);
            }
        }
    }

    private void sendPlayLogin(ClientConnection connection, int entityId) throws IOException {
        ByteArrayOutputStream login = packet(0x33);
        new DataOutputStream(login).writeInt(entityId);
        login.write(0);
        PacketCodec.writeVarInt(login, 1);
        GameData.writeString(login, "minecraft:overworld");
        PacketCodec.writeVarInt(login, config.maxPlayers());
        PacketCodec.writeVarInt(login, config.viewDistance());
        PacketCodec.writeVarInt(login, config.viewDistance());
        login.write(0);
        login.write(1);
        login.write(0);
        PacketCodec.writeVarInt(login, gameData.overworldDimensionId());
        GameData.writeString(login, "minecraft:overworld");
        PacketCodec.writeVarInt(login, 0);
        login.write(0);
        login.write(0);
        login.write(0);
        PacketCodec.writeVarInt(login, 0);
        PacketCodec.writeVarInt(login, 63);
        login.write(0);
        login.write(0);
        connection.send(login.toByteArray());

        ByteArrayOutputStream spawnPosition = packet(0x64);
        GameData.writeString(spawnPosition, "minecraft:overworld");
        new DataOutputStream(spawnPosition).writeLong(64L);
        new DataOutputStream(spawnPosition).writeFloat(0.0f);
        new DataOutputStream(spawnPosition).writeFloat(0.0f);
        connection.send(spawnPosition.toByteArray());

        ByteArrayOutputStream position = packet(0x4a);
        DataOutputStream positionData = new DataOutputStream(position);
        PacketCodec.writeVarInt(position, 0);
        positionData.writeDouble(0.5);
        positionData.writeDouble(64.0);
        positionData.writeDouble(0.5);
        positionData.writeDouble(0.0);
        positionData.writeDouble(0.0);
        positionData.writeDouble(0.0);
        positionData.writeFloat(0.0f);
        positionData.writeFloat(0.0f);
        positionData.writeInt(0);
        connection.send(position.toByteArray());

        ByteArrayOutputStream startWaitingForChunks = packet(0x28);
        startWaitingForChunks.write(13);
        new DataOutputStream(startWaitingForChunks).writeFloat(0.0f);
        connection.send(startWaitingForChunks.toByteArray());
    }

    private static void handlePlay(ClientConnection connection) throws IOException {
        while (true) {
            byte[] packet = connection.readPacket();
            if (packet == null) {
                return;
            }
            DataInputStream input = packetInput(packet);
            int id = PacketCodec.readVarInt(input);
            if (id == 0x1c) {
                if (input.available() != Long.BYTES) {
                    throw new IOException("Keep-alive response must contain one long");
                }
                connection.acknowledgeKeepAlive(input.readLong());
            }
        }
    }

    private static byte[] requirePacket(ClientConnection connection) throws IOException {
        byte[] packet = connection.readPacket();
        if (packet == null) {
            throw new EOFException("Client closed before sending a packet");
        }
        return packet;
    }

    private static DataInputStream packetInput(byte[] packet) {
        return new DataInputStream(new ByteArrayInputStream(packet));
    }

    private void sendStatus(ClientConnection connection) throws IOException {
        String json = "{\"version\":{\"name\":\"26.4.1\",\"protocol\":" + PROTOCOL_VERSION
                + "},\"players\":{\"max\":" + config.maxPlayers()
                + ",\"online\":" + onlinePlayers.get()
                + "},\"description\":{\"text\":\"" + escapeJson(config.motd()) + "\"}}";
        byte[] jsonBytes = json.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream response = packet(0);
        PacketCodec.writeVarInt(response, jsonBytes.length);
        response.write(jsonBytes);
        connection.send(response.toByteArray());
    }

    private static void sendDisconnect(ClientConnection connection, int packetId, String reason)
            throws IOException {
        ByteArrayOutputStream disconnect = packet(packetId);
        GameData.writeString(disconnect, "{\"text\":\"" + escapeJson(reason) + "\"}");
        connection.send(disconnect.toByteArray());
    }

    private static ByteArrayOutputStream packet(int packetId) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PacketCodec.writeVarInt(output, packetId);
        return output;
    }

    private static byte[] prefixedPacket(int packetId, byte[] payload) throws IOException {
        ByteArrayOutputStream packet = packet(packetId);
        packet.write(payload);
        return packet.toByteArray();
    }

    private static void writeUuid(ByteArrayOutputStream output, UUID uuid) throws IOException {
        DataOutputStream data = new DataOutputStream(output);
        data.writeLong(uuid.getMostSignificantBits());
        data.writeLong(uuid.getLeastSignificantBits());
    }

    private static String readString(DataInputStream input, int maxBytes) throws IOException {
        int length = PacketCodec.readVarInt(input);
        if (length < 0 || length > maxBytes || length > input.available()) {
            throw new IOException("Invalid string length: " + length);
        }
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException exception) {
            throw new IOException("Malformed UTF-8 in protocol string", exception);
        }
    }

    private static String escapeJson(String value) {
        StringBuilder escaped = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (character < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) character));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.toString();
    }

    @Override
    public void close() throws IOException {
        running = false;
        listener.close();
    }
}
