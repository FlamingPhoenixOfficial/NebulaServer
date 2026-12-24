package nebulaserver.network;

import nebulaserver.json.Json;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class HttpSessionAuthenticator implements SessionAuthenticator {
    private static final String SESSION_SERVER =
            "https://sessionserver.mojang.com/session/minecraft/hasJoined";
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;

    private final HttpClient client;

    public HttpSessionAuthenticator() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
    }

    HttpSessionAuthenticator(HttpClient client) {
        this.client = client;
    }

    @Override
    public GameProfile authenticate(String username, String serverId) throws IOException {
        URI uri = URI.create(SESSION_SERVER
                + "?username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                + "&serverId=" + URLEncoder.encode(serverId, StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<byte[]> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while contacting the session server", exception);
        } catch (RuntimeException exception) {
            throw new IOException("Could not contact the session server", exception);
        }
        int status = response.statusCode();
        if (status == 204) {
            return null;
        }
        if (status != 200) {
            throw new IOException("Session server returned HTTP " + status);
        }
        byte[] body = response.body();
        if (body == null || body.length > MAX_RESPONSE_BYTES) {
            throw new IOException("Session server response is missing or too large");
        }
        return parseProfile(new String(body, StandardCharsets.UTF_8), username);
    }

    static GameProfile parseProfile(String json, String requestedUsername) throws IOException {
        Map<String, Object> root = requireObject(Json.parse(json), "session response");
        String idText = requireString(root.get("id"), "session response id").replace("-", "");
        if (!idText.matches("[0-9a-fA-F]{32}")) {
            throw new IOException("Session server returned an invalid profile id");
        }
        UUID id = new UUID(Long.parseUnsignedLong(idText.substring(0, 16), 16),
                Long.parseUnsignedLong(idText.substring(16), 16));
        String name = requireString(root.get("name"), "session response name");
        if (!name.equalsIgnoreCase(requestedUsername)) {
            throw new IOException("Session server returned a different username");
        }

        List<GameProfile.Property> properties = new ArrayList<>();
        Object rawProperties = root.get("properties");
        if (rawProperties != null) {
            if (!(rawProperties instanceof List<?> list) || list.size() > 16) {
                throw new IOException("Session server returned an invalid property list");
            }
            for (Object item : list) {
                Map<String, Object> property = requireObject(item, "profile property");
                String propertyName = requireString(property.get("name"), "profile property name");
                String value = requireString(property.get("value"), "profile property value");
                Object rawSignature = property.get("signature");
                String signature = rawSignature == null ? null
                        : requireString(rawSignature, "profile property signature");
                if (propertyName.getBytes(StandardCharsets.UTF_8).length > 64
                        || value.getBytes(StandardCharsets.UTF_8).length > 32_767
                        || signature != null && signature.getBytes(StandardCharsets.UTF_8).length > 1024) {
                    throw new IOException("Session server returned an oversized profile property");
                }
                properties.add(new GameProfile.Property(propertyName, value, signature));
            }
        }
        return new GameProfile(id, name, properties);
    }

    private static Map<String, Object> requireObject(Object value, String description) throws IOException {
        if (!(value instanceof Map<?, ?> raw)) {
            throw new IOException("Expected JSON object in " + description);
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IOException("Expected string key in " + description);
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static String requireString(Object value, String description) throws IOException {
        if (!(value instanceof String string)) {
            throw new IOException("Expected string in " + description);
        }
        return string;
    }
}
