package nebulaserver.network;

import nebulaserver.bootstrap.ServerConfig;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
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
import java.util.logging.Level;
import java.util.logging.Logger;

public final class StatusServer implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger("NebulaServer");
    private static final int PROTOCOL_VERSION = 779;
    private final ServerConfig config;
    private final ServerSocket listener = new ServerSocket();
    private volatile boolean running = true;

    public StatusServer(ServerConfig config) throws IOException {
        this.config = config;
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

    private void handleClient(Socket client) {
        try (client) {
            client.setSoTimeout(10_000);
            handleConnection(client);
        } catch (IOException exception) {
            LOGGER.log(Level.FINE, "Closed client connection: " + client.getRemoteSocketAddress(), exception);
        }
    }

    private void handleConnection(Socket client) throws IOException {
        ByteArrayInputStream framed = new ByteArrayInputStream(requirePacket(client));
        DataInputStream handshake = new DataInputStream(framed);
        int packetId = PacketCodec.readVarInt(handshake);
        if (packetId != 0) {
            throw new IOException("Expected handshake packet");
        }
        PacketCodec.readVarInt(handshake);
        readString(handshake, 255);
        handshake.readUnsignedShort();
        int nextState = PacketCodec.readVarInt(handshake);
        if (handshake.available() != 0 || nextState != 1) {
            throw new IOException("Only status connections are supported");
        }

        while (true) {
            byte[] packet = PacketCodec.readPacket(client.getInputStream());
            if (packet == null) {
                return;
            }
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(packet));
            int id = PacketCodec.readVarInt(input);
            if (id == 0) {
                if (input.available() != 0) {
                    throw new IOException("Status request must not contain fields");
                }
                sendStatus(client);
            } else if (id == 1) {
                if (input.available() != Long.BYTES) {
                    throw new IOException("Ping request must contain one long");
                }
                byte[] payload = new byte[Long.BYTES];
                input.readFully(payload);
                sendPacket(client, prefixedPacket(1, payload));
                return;
            } else {
                throw new IOException("Unknown status packet ID: " + id);
            }
        }
    }

    private byte[] requirePacket(Socket client) throws IOException {
        byte[] packet = PacketCodec.readPacket(client.getInputStream());
        if (packet == null) {
            throw new EOFException("Client closed before sending handshake");
        }
        return packet;
    }

    private void sendStatus(Socket client) throws IOException {
        String json = "{\"version\":{\"name\":\"26.4.1\",\"protocol\":" + PROTOCOL_VERSION
                + "},\"players\":{\"max\":" + config.maxPlayers()
                + ",\"online\":0},\"description\":{\"text\":\"" + escapeJson(config.motd()) + "\"}}";
        byte[] jsonBytes = json.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream response = new ByteArrayOutputStream(jsonBytes.length + 5);
        PacketCodec.writeVarInt(response, 0);
        PacketCodec.writeVarInt(response, jsonBytes.length);
        response.write(jsonBytes);
        sendPacket(client, response.toByteArray());
    }

    private static void sendPacket(Socket client, byte[] packet) throws IOException {
        PacketCodec.writePacket(client.getOutputStream(), packet);
    }

    private static byte[] prefixedPacket(int packetId, byte[] payload) throws IOException {
        ByteArrayOutputStream packet = new ByteArrayOutputStream(payload.length + 5);
        PacketCodec.writeVarInt(packet, packetId);
        packet.write(payload);
        return packet.toByteArray();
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
            throw new IOException("Malformed UTF-8 in handshake", exception);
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
