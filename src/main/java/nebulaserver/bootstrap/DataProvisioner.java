package nebulaserver.bootstrap;

import nebulaserver.json.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Performs the first-launch setup: looks up Minecraft 26.4.1 in Mojang's
 * version manifest, downloads and verifies the official server jar into
 * cache/, and runs only its data generator to fill data/.
 */
public final class DataProvisioner {
    public static final String MINECRAFT_VERSION = "26.4.1";
    public static final String VERSION_MANIFEST_URL =
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final int MAX_JSON_BYTES = 4 * 1024 * 1024;
    private static final Duration GENERATOR_TIMEOUT = Duration.ofMinutes(5);

    private DataProvisioner() {
    }

    public static void provision(Path root, Logger logger) throws IOException {
        Path cache = root.resolve("cache");
        Path dataDirectory = root.resolve("data");
        Files.createDirectories(cache);

        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        ServerDownload download = resolveDownload(client, MINECRAFT_VERSION);
        Path jar = cache.resolve("server-" + MINECRAFT_VERSION + ".jar");
        if (Files.isRegularFile(jar) && download.sha1().equalsIgnoreCase(sha1Hex(jar))) {
            logger.info("Using cached Minecraft " + MINECRAFT_VERSION + " server jar in cache/.");
        } else {
            logger.info("Downloading Minecraft " + MINECRAFT_VERSION + " server jar from Mojang to cache/...");
            downloadJar(client, URI.create(download.url()), download.sha1(), jar);
        }

        Path work = cache.resolve("datagen");
        Path log = cache.resolve("datagen.log");
        boolean generated = false;
        try {
            deleteRecursively(work);
            Files.createDirectories(work);
            logger.info("Running the official Minecraft " + MINECRAFT_VERSION
                    + " data generator to create data/...");
            runGenerator(jar, work, log);
            installGeneratedData(work.resolve("generated"), dataDirectory);
            generated = true;
            logger.info("Minecraft " + MINECRAFT_VERSION + " game data is ready in data/.");
        } finally {
            deleteQuietly(work);
            if (generated) {
                deleteQuietly(log);
            }
        }
    }

    static ServerDownload resolveDownload(HttpClient client, String versionId) throws IOException {
        String manifestJson = fetchString(client, URI.create(VERSION_MANIFEST_URL));
        String versionUrl = findVersionUrl(manifestJson, versionId);
        String versionJson = fetchString(client, URI.create(versionUrl));
        return parseServerDownload(versionJson, versionId);
    }

    static String findVersionUrl(String manifestJson, String versionId) throws IOException {
        Map<String, Object> manifest = requireObject(Json.parse(manifestJson), "version manifest");
        if (!(manifest.get("versions") instanceof List<?> versions)) {
            throw new IOException("Mojang version manifest has no versions list");
        }
        for (Object item : versions) {
            Map<String, Object> version = requireObject(item, "manifest version entry");
            Object id = version.get("id");
            if (versionId.equals(id)) {
                String url = requireString(version.get("url"), "manifest version url");
                requireHttps(url, "manifest version url");
                return url;
            }
        }
        throw new IOException("Minecraft version " + versionId + " was not found in Mojang's version manifest");
    }

    static ServerDownload parseServerDownload(String versionJson, String versionId) throws IOException {
        Map<String, Object> version = requireObject(Json.parse(versionJson), "version description");
        if (!versionId.equals(version.get("id"))) {
            throw new IOException("Mojang version description is not for Minecraft " + versionId);
        }
        Map<String, Object> downloads = requireObject(version.get("downloads"), "version downloads");
        Map<String, Object> server = requireObject(downloads.get("server"), "server download");
        String url = requireString(server.get("url"), "server download url");
        requireHttps(url, "server download url");
        String sha1 = requireString(server.get("sha1"), "server download sha1").toLowerCase();
        if (!sha1.matches("[0-9a-f]{40}")) {
            throw new IOException("Mojang server download has an invalid SHA-1 hash");
        }
        return new ServerDownload(url, sha1);
    }

    private static String fetchString(HttpClient client, URI uri) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while reading " + uri, exception);
        } catch (RuntimeException exception) {
            throw new IOException("Could not read " + uri, exception);
        }
        if (response.statusCode() != 200) {
            throw new IOException("Request to " + uri + " failed with HTTP " + response.statusCode());
        }
        try (InputStream input = response.body()) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_JSON_BYTES) {
                    throw new IOException("Response from " + uri + " is too large");
                }
                output.write(buffer, 0, count);
            }
            return output.toString(StandardCharsets.UTF_8);
        }
    }

    private static void downloadJar(HttpClient client, URI uri, String expectedSha1, Path jar)
            throws IOException {
        Path temporary = jar.resolveSibling(jar.getFileName() + ".tmp");
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(3))
                .GET()
                .build();
        boolean moved = false;
        try {
            HttpResponse<InputStream> response =
                    client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                throw new IOException("Download failed with HTTP " + response.statusCode());
            }
            try (InputStream input = response.body()) {
                Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
            }
            String actualHash = sha1Hex(temporary);
            if (!expectedSha1.equalsIgnoreCase(actualHash)) {
                throw new IOException("Downloaded Minecraft server jar has an unexpected SHA-1 hash: " + actualHash);
            }
            Files.move(temporary, jar, StandardCopyOption.REPLACE_EXISTING);
            moved = true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while downloading the Minecraft server jar", exception);
        } finally {
            if (!moved) {
                deleteQuietly(temporary);
            }
        }
    }

    private static void runGenerator(Path jar, Path workDirectory, Path logFile) throws IOException {
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");
        List<String> command = new ArrayList<>();
        command.add(Files.isExecutable(java) ? java.toString() : "java");
        command.add("-DbundlerMainClass=net.minecraft.data.Main");
        command.add("-jar");
        command.add(jar.toAbsolutePath().toString());
        command.add("--all");

        Process process = new ProcessBuilder(command)
                .directory(workDirectory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile())
                .start();
        boolean finished;
        try {
            finished = process.waitFor(GENERATOR_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while generating Minecraft game data", exception);
        }
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("Minecraft data generator timed out after " + GENERATOR_TIMEOUT.toSeconds()
                    + " seconds. See " + logFile);
        }
        if (process.exitValue() != 0) {
            throw new IOException("Minecraft data generator failed with exit code " + process.exitValue()
                    + ". See " + logFile + System.lineSeparator() + tail(logFile));
        }
    }

    static void installGeneratedData(Path generatedDirectory, Path dataDirectory) throws IOException {
        Path sourceData = generatedDirectory.resolve("data");
        Path sourceReport = generatedDirectory.resolve("reports/registries.json");
        if (!Files.isRegularFile(sourceReport)) {
            throw new IOException("Minecraft data generator did not create reports/registries.json");
        }
        if (!Files.isDirectory(sourceData)) {
            throw new IOException("Minecraft data generator did not create the data directory");
        }

        Files.createDirectories(dataDirectory);
        Path stagedData = dataDirectory.resolve("data.tmp");
        deleteRecursively(stagedData);
        copyRecursively(sourceData, stagedData);

        Path reports = dataDirectory.resolve("reports");
        Files.createDirectories(reports);
        Path stagedReport = reports.resolve("registries.json.tmp");
        Files.copy(sourceReport, stagedReport, StandardCopyOption.REPLACE_EXISTING);
        moveReplacing(stagedReport, reports.resolve("registries.json"));

        Path targetData = dataDirectory.resolve("data");
        deleteRecursively(targetData);
        moveReplacing(stagedData, targetData);
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void copyRecursively(Path source, Path target) throws IOException {
        Files.createDirectories(target);
        try (var paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void deleteQuietly(Path root) {
        try {
            deleteRecursively(root);
        } catch (IOException ignored) {
            // Temporary files are cleaned up on the next start.
        }
    }

    static String sha1Hex(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String tail(Path logFile) {
        if (!Files.isRegularFile(logFile)) {
            return "";
        }
        try {
            String text = Files.readString(logFile, StandardCharsets.UTF_8);
            int start = Math.max(0, text.length() - 2000);
            return text.substring(start).trim();
        } catch (IOException ignored) {
            return "";
        }
    }

    private static void requireHttps(String url, String description) throws IOException {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid " + description, exception);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || !uri.getHost().toLowerCase().endsWith(".mojang.com")) {
            throw new IOException("Unexpected " + description + ": " + url);
        }
    }

    private static Map<String, Object> requireObject(Object value, String description) throws IOException {
        if (!(value instanceof Map<?, ?> raw)) {
            throw new IOException("Expected JSON object in " + description);
        }
        Map<String, Object> result = new LinkedHashMap<>();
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

    public record ServerDownload(String url, String sha1) {
    }
}
