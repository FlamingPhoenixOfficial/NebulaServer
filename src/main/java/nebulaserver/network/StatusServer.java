package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;
import nebulaserver.nbt.NbtCodec;
import nebulaserver.world.FlatWorld;
import nebulaserver.world.PlayerState;
import nebulaserver.world.WorldStorage;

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
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class StatusServer implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger("NebulaServer");
    static final int PROTOCOL_VERSION = 779;
    private static final byte OPTION_ENCRYPTION = 1;
    private static final byte OPTION_COMPRESSION = 2;
    private static final String KNOWN_PACK_NAMESPACE = "minecraft";
    private static final String KNOWN_PACK_ID = "core";
    private static final String KNOWN_PACK_VERSION = "26.4.1";
    private static final long AUTOSAVE_INTERVAL_MILLIS = 5 * 60 * 1000L;

    private final ServerConfig config;
    private final GameData gameData;
    private final SessionAuthenticator authenticator;
    private final ServerSocket listener = new ServerSocket();
    private final AtomicInteger onlinePlayers = new AtomicInteger();
    private final AtomicInteger nextEntityId = new AtomicInteger();
    private final WorldStorage storage;
    private final FlatWorld world;
    private final Set<PlaySession> playSessions = ConcurrentHashMap.newKeySet();
    private final Object socialLock = new Object();
    private final Object saveLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Thread autosaveThread;
    private final SecureRandom secureRandom = new SecureRandom();
    private volatile boolean running = true;

    public StatusServer(ServerConfig config, GameData gameData, Path worldDirectory) throws IOException {
        this(config, gameData, new HttpSessionAuthenticator(), worldDirectory, AUTOSAVE_INTERVAL_MILLIS);
    }

    StatusServer(ServerConfig config, GameData gameData, SessionAuthenticator authenticator,
                 Path worldDirectory) throws IOException {
        this(config, gameData, authenticator, worldDirectory, AUTOSAVE_INTERVAL_MILLIS);
    }

    StatusServer(ServerConfig config, GameData gameData, SessionAuthenticator authenticator,
                 Path worldDirectory, long autosaveIntervalMillis) throws IOException {
        this.config = config;
        this.gameData = gameData;
        this.authenticator = authenticator;
        this.storage = new WorldStorage(worldDirectory);
        this.world = storage.loadWorld();
        listener.bind(new InetSocketAddress(config.address(), config.port()));
        this.autosaveThread = Thread.ofVirtual().name("autosave").unstarted(
                () -> autosaveLoop(autosaveIntervalMillis));
        this.autosaveThread.start();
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
        SessionTrace trace = new SessionTrace(client);
        try (ClientConnection connection = new ClientConnection(client)) {
            client.setSoTimeout(40_000);
            handleConnection(connection, trace);
        } catch (IOException | RuntimeException exception) {
            logConnectionFailure(trace, exception);
        }
    }

    private static void logConnectionFailure(SessionTrace trace, Exception exception) {
        if ("status".equals(trace.stage) || "play".equals(trace.stage)) {
            LOGGER.log(Level.FINE, "Closed client connection from " + trace.remote + ": "
                    + describeFailure(exception), exception);
            return;
        }
        String task = switch (trace.stage) {
            case "configuration" -> "Configuration";
            case "play start" -> "Play start";
            default -> "Login";
        };
        LOGGER.log(Level.WARNING, task + " failed for player '" + printable(trace.username) + "' from "
                + trace.remote + ": " + describeFailure(exception), exception);
    }

    private static String describeFailure(Throwable failure) {
        if (failure instanceof SocketTimeoutException) {
            return "timed out waiting for the client";
        }
        if (failure instanceof EOFException) {
            return "client closed the connection before sending the next packet";
        }
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message;
    }

    private void handleConnection(ClientConnection connection, SessionTrace trace) throws IOException {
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
            trace.stage = "status";
            handleStatus(connection);
        } else if (nextState == 2) {
            if (protocolVersion != PROTOCOL_VERSION) {
                LOGGER.warning("Login failed for connection from " + trace.remote + ": client protocol "
                        + protocolVersion + " is not supported; this server requires Minecraft 26.4.1 (protocol "
                        + PROTOCOL_VERSION + ")");
                sendLoginDisconnect(connection, "This server requires Minecraft 26.4.1.");
                connection.flush();
                return;
            }
            handleLogin(connection, trace);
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

    private void handleLogin(ClientConnection connection, SessionTrace trace) throws IOException {
        DataInputStream loginStart = packetInput(requirePacket(connection));
        if (PacketCodec.readVarInt(loginStart) != 0) {
            throw new IOException("Expected login start packet");
        }
        String username = readString(loginStart, 16);
        trace.username = username;
        loginStart.readLong();
        loginStart.readLong();
        if (loginStart.available() != 0 || !username.matches("[A-Za-z0-9_]{1,16}")) {
            throw new IOException("Invalid login start packet");
        }

        if (gameData == null) {
            String missing = GameData.missingFiles(Path.of("data"));
            String reason = missing == null ? "Generated game data could not be loaded." : missing;
            LOGGER.warning("Login failed for player '" + username + "' from " + trace.remote + ": " + reason);
            sendLoginDisconnect(connection, reason);
            connection.flush();
            return;
        }

        GameProfile profile;
        if (config.onlineMode()) {
            profile = onlineLogin(connection, username, trace);
            if (profile == null) {
                return;
            }
        } else {
            UUID playerId = UUID.nameUUIDFromBytes(
                    ("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            profile = new GameProfile(playerId, username, List.of());
        }

        boolean compression = config.compressionThreshold() >= 0;
        if (compression) {
            ByteArrayOutputStream setupCompression = packet(0x03);
            PacketCodec.writeVarInt(setupCompression, config.compressionThreshold());
            connection.send(setupCompression.toByteArray());
        }

        ByteArrayOutputStream loginFinished = packet(0x02);
        writeGameProfile(loginFinished, profile);
        writeUuid(loginFinished, UUID.randomUUID());
        loginFinished.write(compression ? OPTION_COMPRESSION : 0);
        connection.send(loginFinished.toByteArray());
        connection.flush();

        DataInputStream acknowledged = packetInput(requirePacket(connection));
        int acknowledgedId = PacketCodec.readVarInt(acknowledged);
        if (acknowledgedId != 0x03 || acknowledged.available() != 0) {
            throw new IOException(acknowledgedId == 0x03
                    ? "Login acknowledged packet must not contain extra data"
                    : "Expected login acknowledged packet (0x03), got 0x" + Integer.toHexString(acknowledgedId));
        }
        if (compression) {
            connection.enableCompression(config.compressionThreshold());
        }

        trace.stage = "configuration";
        sendConfiguration(connection);
        awaitConfigurationAcknowledgement(connection);
        trace.stage = "play start";
        int entityId = nextEntityId.incrementAndGet();
        PlayerState initialState = loadPlayerState(profile);
        PlaySession session = new PlaySession(this, connection, gameData, config, world, entityId, profile,
                initialState);
        sendPlayLogin(connection, entityId, profile, initialState);
        session.sendInitialChunks();
        connection.enterPlay();
        connection.flush();
        trace.stage = "play";

        int playerCount = onlinePlayers.incrementAndGet();
        if (playerCount > config.maxPlayers()) {
            onlinePlayers.decrementAndGet();
            LOGGER.warning("Play start failed for player '" + profile.name() + "' from " + trace.remote
                    + ": the server is full (" + config.maxPlayers() + " players)");
            sendPlayDisconnect(connection, "The server is full.");
            connection.flush();
            return;
        }
        LOGGER.info(() -> "User " + profile.name() + " logged in with UUID " + profile.id()
                + (config.onlineMode() ? " (online mode)" : " (offline mode)"));
        boolean joined = false;
        try {
            synchronized (socialLock) {
                playSessions.add(session);
                joined = true;
                announceJoin(session);
            }
            session.handlePlay();
        } finally {
            if (joined) {
                savePlayerQuietly(session);
                synchronized (socialLock) {
                    playSessions.remove(session);
                    try {
                        announceLeave(session);
                    } catch (IOException exception) {
                        LOGGER.log(Level.FINE, "Could not announce player leave", exception);
                    }
                }
            }
            onlinePlayers.decrementAndGet();
        }
    }

    private void announceJoin(PlaySession joining) throws IOException {
        List<PlaySession> sessions = List.copyOf(playSessions);
        List<PlayPackets.PlayerListEntry> entries = new ArrayList<>();
        for (PlaySession session : sessions) {
            entries.add(playerListEntry(session));
        }
        joining.sendPacket(PlayPackets.playerInfoUpdate(entries));

        for (PlaySession existing : sessions) {
            if (existing == joining) {
                continue;
            }
            try {
                existing.sendPacket(PlayPackets.playerInfoUpdate(List.of(playerListEntry(joining))));
                existing.sendPacket(playerEntityPacket(joining));
            } catch (IOException exception) {
                closeQuietly(existing);
            }
        }
        for (PlaySession existing : sessions) {
            if (existing == joining) {
                continue;
            }
            joining.sendPacket(playerEntityPacket(existing));
        }

        byte[] joinMessage = PlayPackets.systemChat(joining.profile().name() + " joined the game");
        joining.sendPacket(joinMessage);
        for (PlaySession existing : sessions) {
            if (existing == joining) {
                continue;
            }
            try {
                existing.sendPacket(joinMessage);
            } catch (IOException exception) {
                closeQuietly(existing);
            }
        }
    }

    private void announceLeave(PlaySession leaving) throws IOException {
        List<PlaySession> remaining = List.copyOf(playSessions);
        if (remaining.isEmpty()) {
            return;
        }
        byte[] removeEntity = PlayPackets.removeEntities(leaving.entityId());
        byte[] removeInfo = PlayPackets.playerInfoRemove(leaving.profile().id());
        byte[] leaveMessage = PlayPackets.systemChat(leaving.profile().name() + " left the game");
        for (PlaySession session : remaining) {
            try {
                session.sendPacket(removeEntity);
                session.sendPacket(removeInfo);
                session.sendPacket(leaveMessage);
            } catch (IOException exception) {
                closeQuietly(session);
            }
        }
    }

    private static PlayPackets.PlayerListEntry playerListEntry(PlaySession session) {
        GameProfile profile = session.profile();
        return new PlayPackets.PlayerListEntry(profile.id(), profile.name(), profile.properties());
    }

    private byte[] playerEntityPacket(PlaySession session) throws IOException {
        PlayerState state = session.snapshot();
        return PlayPackets.addPlayerEntity(session.entityId(), session.profile().id(),
                state.x(), state.y(), state.z(), state.yaw(), state.pitch(), gameData.playerEntityTypeId());
    }

    private GameProfile onlineLogin(ClientConnection connection, String username, SessionTrace trace)
            throws IOException {
        KeyPair serverKeys;
        try {
            serverKeys = LoginCrypto.generateKeyPair();
        } catch (GeneralSecurityException exception) {
            throw new IOException("Could not create the server encryption key", exception);
        }
        long salt = secureRandom.nextLong();

        ByteArrayOutputStream keyRequest = packet(0x01);
        new DataOutputStream(keyRequest).writeLong(salt);
        GameData.writeString(keyRequest, LoginCrypto.SERVER_NAME);
        writeByteArray(keyRequest, serverKeys.getPublic().getEncoded());
        keyRequest.write(1);
        connection.send(keyRequest.toByteArray());
        connection.flush();

        byte[] keyResponse = requirePacket(connection);
        PublicKey clientKey;
        byte[] signature;
        try {
            DataInputStream input = packetInput(keyResponse);
            if (PacketCodec.readVarInt(input) != 0x01) {
                throw new IOException("Expected key packet");
            }
            byte[] encodedClientKey = readByteArray(input, LoginCrypto.MAX_PUBLIC_KEY_BYTES);
            signature = new byte[LoginCrypto.INTEGRITY_SIGNATURE_BYTES];
            input.readFully(signature);
            if (input.available() != 0) {
                throw new IOException("Unexpected data in key packet");
            }
            clientKey = LoginCrypto.decodePublicKey(encodedClientKey);
        } catch (IOException | GeneralSecurityException invalid) {
            LOGGER.log(Level.WARNING, "Login failed for player '" + username + "' from " + trace.remote
                    + ": invalid key packet: " + describeFailure(invalid), invalid);
            sendLoginDisconnect(connection, "Failed to verify username!");
            connection.flush();
            return null;
        }

        LoginCrypto.SessionKeys keys;
        try {
            keys = LoginCrypto.createServerKeys(serverKeys, salt, username, clientKey, true, PROTOCOL_VERSION);
        } catch (GeneralSecurityException | IOException invalid) {
            LOGGER.log(Level.WARNING, "Login failed for player '" + username + "' from " + trace.remote
                    + ": invalid key exchange: " + describeFailure(invalid), invalid);
            sendLoginDisconnect(connection, "Failed to verify username!");
            connection.flush();
            return null;
        }
        if (!MessageDigest.isEqual(keys.integrityDigest(), signature)) {
            LOGGER.warning("Login failed for player '" + username + "' from " + trace.remote
                    + ": key exchange signature is invalid");
            sendLoginDisconnect(connection, "Failed to verify username!");
            connection.flush();
            return null;
        }

        GameProfile profile = null;
        boolean authServerFailed = false;
        try {
            profile = authenticator.authenticate(username, keys.authenticationDigest());
        } catch (IOException failure) {
            authServerFailed = true;
            LOGGER.log(Level.WARNING, "Login failed for player '" + username + "' from " + trace.remote
                    + ": authentication servers are unavailable: " + describeFailure(failure), failure);
        }
        if (profile == null) {
            if (authServerFailed) {
                sendLoginDisconnect(connection, "Authentication servers are unavailable. Please try again later.");
            } else {
                LOGGER.warning("Login failed for player '" + username + "' from " + trace.remote
                        + ": invalid session (Mojang did not confirm this account)");
                sendLoginDisconnect(connection, "Failed to verify username!");
            }
            connection.flush();
            return null;
        }

        ByteArrayOutputStream applyOptions = packet(0x06);
        applyOptions.write(OPTION_ENCRYPTION);
        connection.send(applyOptions.toByteArray());
        connection.flush();

        DataInputStream applied = packetInput(requirePacket(connection));
        int appliedId = PacketCodec.readVarInt(applied);
        if (appliedId != 0x05 || applied.available() != 0) {
            throw new IOException(appliedId == 0x05
                    ? "Options applied packet must not contain extra data"
                    : "Expected options applied packet (0x05), got 0x" + Integer.toHexString(appliedId));
        }
        try {
            connection.enableEncryption(keys.serverInboundCipher(), keys.serverOutboundCipher());
        } catch (GeneralSecurityException exception) {
            throw new IOException("Could not enable encryption", exception);
        }
        return profile;
    }

    private void sendConfiguration(ClientConnection connection) throws IOException {
        ByteArrayOutputStream brand = packet(0x01);
        GameData.writeString(brand, "minecraft:brand");
        writeByteArray(brand, "vanilla".getBytes(StandardCharsets.UTF_8));
        connection.send(brand.toByteArray());

        ByteArrayOutputStream enabledFeatures = packet(0x0D);
        PacketCodec.writeVarInt(enabledFeatures, 1);
        GameData.writeString(enabledFeatures, "minecraft:vanilla");
        connection.send(enabledFeatures.toByteArray());

        ByteArrayOutputStream knownPacks = packet(0x0F);
        PacketCodec.writeVarInt(knownPacks, 1);
        GameData.writeString(knownPacks, KNOWN_PACK_NAMESPACE);
        GameData.writeString(knownPacks, KNOWN_PACK_ID);
        GameData.writeString(knownPacks, KNOWN_PACK_VERSION);
        connection.send(knownPacks.toByteArray());
        connection.flush();

        awaitKnownPacksSelection(connection);

        for (byte[] registryPacket : gameData.registryPackets()) {
            connection.send(registryPacket);
        }
        connection.send(gameData.tagsPacket());
        connection.send(packet(0x03).toByteArray());
        connection.flush();
    }

    private static void awaitKnownPacksSelection(ClientConnection connection) throws IOException {
        while (true) {
            byte[] packet = requirePacket(connection);
            DataInputStream input = packetInput(packet);
            int id = PacketCodec.readVarInt(input);
            if (id == 7) {
                int count = PacketCodec.readVarInt(input);
                if (count < 0 || count > 64) {
                    throw new IOException("Invalid known pack count: " + count);
                }
                for (int index = 0; index < count; index++) {
                    readString(input, 32_767);
                    readString(input, 32_767);
                    readString(input, 32_767);
                }
                if (input.available() != 0) {
                    throw new IOException("Select known packs packet has unexpected trailing data");
                }
                return;
            }
            if (id < 0 || id > 9) {
                throw new IOException("Unknown configuration packet ID: " + id);
            }
            LOGGER.fine(() -> "Ignored configuration packet ID " + id + " while waiting for known packs");
        }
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
            LOGGER.fine(() -> "Ignored configuration packet ID " + id + " while waiting for finish configuration");
        }
    }

    private void sendPlayLogin(ClientConnection connection, int entityId, GameProfile profile, PlayerState state)
            throws IOException {
        ByteArrayOutputStream login = packet(0x33);
        new DataOutputStream(login).writeInt(entityId);
        login.write(0);
        PacketCodec.writeVarInt(login, 3);
        GameData.writeString(login, "minecraft:overworld");
        GameData.writeString(login, "minecraft:the_end");
        GameData.writeString(login, "minecraft:the_nether");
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
        login.write(config.onlineMode() ? 1 : 0);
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
        positionData.writeDouble(state.x());
        positionData.writeDouble(state.y());
        positionData.writeDouble(state.z());
        positionData.writeDouble(0.0);
        positionData.writeDouble(0.0);
        positionData.writeDouble(0.0);
        positionData.writeFloat(state.yaw());
        positionData.writeFloat(state.pitch());
        positionData.writeInt(0);
        connection.send(position.toByteArray());

        ByteArrayOutputStream startWaitingForChunks = packet(0x28);
        startWaitingForChunks.write(13);
        new DataOutputStream(startWaitingForChunks).writeFloat(0.0f);
        connection.send(startWaitingForChunks.toByteArray());
    }

    void broadcastChat(String text) {
        byte[] packet;
        try {
            packet = PlayPackets.systemChat(text);
        } catch (IOException exception) {
            LOGGER.log(Level.FINE, "Could not build chat message", exception);
            return;
        }
        for (PlaySession session : playSessions) {
            try {
                session.sendPacket(packet);
            } catch (IOException exception) {
                closeQuietly(session);
            }
        }
    }

    void broadcastEntityMove(PlaySession mover, byte[]... packets) {
        for (PlaySession session : playSessions) {
            if (session == mover) {
                continue;
            }
            try {
                for (byte[] packet : packets) {
                    session.sendPacket(packet);
                }
            } catch (IOException exception) {
                closeQuietly(session);
            }
        }
    }

    private static void closeQuietly(PlaySession session) {
        try {
            session.close();
        } catch (IOException ignored) {
            // The connection is already failing.
        }
    }

    void broadcastBlockUpdate(int x, int y, int z, int stateId) throws IOException {
        byte[] packet = ChunkData.blockUpdate(x, y, z, stateId);
        for (PlaySession session : playSessions) {
            try {
                session.sendBlockUpdateIfLoaded(x, y, z, packet);
            } catch (IOException exception) {
                try {
                    session.close();
                } catch (IOException ignored) {
                    // The connection is already failing.
                }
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

    private static void sendLoginDisconnect(ClientConnection connection, String reason) throws IOException {
        ByteArrayOutputStream disconnect = packet(0x00);
        GameData.writeString(disconnect, "{\"text\":\"" + escapeJson(reason) + "\"}");
        connection.send(disconnect.toByteArray());
    }

    private static void sendPlayDisconnect(ClientConnection connection, String reason) throws IOException {
        ByteArrayOutputStream disconnect = packet(0x21);
        disconnect.write(NbtCodec.writeAnonymous(Map.of("text", reason)));
        connection.send(disconnect.toByteArray());
    }

    private static void writeGameProfile(ByteArrayOutputStream output, GameProfile profile) throws IOException {
        writeUuid(output, profile.id());
        writeProtocolString(output, profile.name(), 16);
        List<GameProfile.Property> properties = profile.properties();
        if (properties.size() > 16) {
            throw new IOException("Too many profile properties");
        }
        PacketCodec.writeVarInt(output, properties.size());
        for (GameProfile.Property property : properties) {
            writeProtocolString(output, property.name(), 64);
            writeProtocolString(output, property.value(), 32_767);
            if (property.signature() == null) {
                output.write(0);
            } else {
                output.write(1);
                writeProtocolString(output, property.signature(), 1024);
            }
        }
    }

    private static void writeByteArray(ByteArrayOutputStream output, byte[] bytes) throws IOException {
        PacketCodec.writeVarInt(output, bytes.length);
        output.write(bytes);
    }

    private static byte[] readByteArray(DataInputStream input, int maxBytes) throws IOException {
        int length = PacketCodec.readVarInt(input);
        if (length < 0 || length > maxBytes || length > input.available()) {
            throw new IOException("Invalid byte array length: " + length);
        }
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return bytes;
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

    private static void writeProtocolString(ByteArrayOutputStream output, String value, int maxBytes)
            throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IOException("Protocol string is too long");
        }
        PacketCodec.writeVarInt(output, bytes.length);
        output.write(bytes);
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

    private static String printable(String value) {
        StringBuilder safe = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            safe.append(character < 0x20 || character == 0x7F ? '?' : character);
        }
        return safe.toString();
    }

    private static final class SessionTrace {
        private final String remote;
        private String username = "unknown";
        private String stage = "login";

        private SessionTrace(Socket socket) {
            this.remote = String.valueOf(socket.getRemoteSocketAddress());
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

    private void autosaveLoop(long intervalMillis) {
        while (running) {
            try {
                Thread.sleep(intervalMillis);
            } catch (InterruptedException exception) {
                return;
            }
            if (!running) {
                return;
            }
            try {
                saveAll();
            } catch (IOException exception) {
                LOGGER.log(Level.WARNING, "Autosave failed: " + exception.getMessage(), exception);
            }
        }
    }

    private PlayerState loadPlayerState(GameProfile profile) {
        try {
            return storage.loadPlayer(profile.id()).orElse(PlayerState.DEFAULT);
        } catch (IOException exception) {
            LOGGER.log(Level.WARNING, "Could not load saved data for player '" + profile.name() + "': "
                    + exception.getMessage() + ". The player starts at the spawn position.", exception);
            return PlayerState.DEFAULT;
        }
    }

    private void savePlayerQuietly(PlaySession session) {
        synchronized (saveLock) {
            try {
                storage.savePlayer(session.profile().id(), session.snapshot());
            } catch (IOException exception) {
                LOGGER.log(Level.WARNING, "Could not save player data for '" + session.profile().name()
                        + "': " + exception.getMessage(), exception);
            }
        }
    }

    void saveAll() throws IOException {
        synchronized (saveLock) {
            IOException failure = null;
            for (PlaySession session : List.copyOf(playSessions)) {
                try {
                    storage.savePlayer(session.profile().id(), session.snapshot());
                } catch (IOException exception) {
                    LOGGER.log(Level.WARNING, "Could not save player data for '" + session.profile().name()
                            + "': " + exception.getMessage(), exception);
                    if (failure == null) {
                        failure = exception;
                    } else {
                        failure.addSuppressed(exception);
                    }
                }
            }
            try {
                storage.saveWorld(world);
            } catch (IOException exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running = false;
        autosaveThread.interrupt();
        IOException failure = null;
        try {
            saveAll();
        } catch (IOException exception) {
            failure = exception;
        }
        try {
            listener.close();
        } catch (IOException exception) {
            if (failure == null) {
                failure = exception;
            } else {
                failure.addSuppressed(exception);
            }
        }
        for (PlaySession session : List.copyOf(playSessions)) {
            closeQuietly(session);
        }
        if (failure != null) {
            throw failure;
        }
    }
}
