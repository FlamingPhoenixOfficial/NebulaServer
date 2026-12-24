package nebulaserver.network;

import nebulaserver.json.Json;
import nebulaserver.nbt.NbtCodec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class GameData {
    private static final List<String> SYNCHRONIZED_REGISTRIES = List.of(
            "minecraft:worldgen/biome",
            "minecraft:chat_type",
            "minecraft:trim_pattern",
            "minecraft:trim_material",
            "minecraft:wolf_variant",
            "minecraft:wolf_sound_variant",
            "minecraft:pig_variant",
            "minecraft:pig_sound_variant",
            "minecraft:frog_variant",
            "minecraft:cat_variant",
            "minecraft:cat_sound_variant",
            "minecraft:cow_variant",
            "minecraft:cow_sound_variant",
            "minecraft:chicken_variant",
            "minecraft:chicken_sound_variant",
            "minecraft:zombie_nautilus_variant",
            "minecraft:painting_variant",
            "minecraft:sulfur_cube_archetype",
            "minecraft:dimension_type",
            "minecraft:damage_type",
            "minecraft:banner_pattern",
            "minecraft:enchantment",
            "minecraft:jukebox_song",
            "minecraft:instrument",
            "minecraft:test_environment",
            "minecraft:test_instance",
            "minecraft:dialog",
            "minecraft:world_clock",
            "minecraft:timeline",
            "minecraft:decorated_pot_pattern",
            "minecraft:block_transformer",
            "minecraft:worldgen/block_state_provider",
            "minecraft:block_sound_set",
            "minecraft:dispense_behavior"
    );

    private static final List<String> BUILT_IN_TAG_REGISTRIES = List.of(
            "minecraft:timeline",
            "minecraft:instrument",
            "minecraft:painting_variant",
            "minecraft:game_event",
            "minecraft:potion",
            "minecraft:block",
            "minecraft:enchantment",
            "minecraft:block_sound_set",
            "minecraft:damage_type",
            "minecraft:banner_pattern",
            "minecraft:entity_type",
            "minecraft:item",
            "minecraft:worldgen/biome",
            "minecraft:point_of_interest_type",
            "minecraft:dialog",
            "minecraft:fluid"
    );

    private final List<byte[]> registryPackets;
    private final byte[] tagsPacket;
    private final int overworldDimensionId;
    private final int plainsBiomeId;
    private final int playerEntityTypeId;

    private GameData(List<byte[]> registryPackets, byte[] tagsPacket, int overworldDimensionId, int plainsBiomeId,
                     int playerEntityTypeId) {
        this.registryPackets = List.copyOf(registryPackets);
        this.tagsPacket = tagsPacket;
        this.overworldDimensionId = overworldDimensionId;
        this.plainsBiomeId = plainsBiomeId;
        this.playerEntityTypeId = playerEntityTypeId;
    }

    public static String missingFiles(Path dataDirectory) {
        List<String> missing = new ArrayList<>();
        Path registryReport = dataDirectory.resolve("reports/registries.json");
        Path generatedData = dataDirectory.resolve("data");
        if (!Files.isRegularFile(registryReport)) {
            missing.add(registryReport.toString());
        }
        if (!Files.isDirectory(generatedData)) {
            missing.add(generatedData.toString() + "/ (generated data and tags)");
        }
        if (missing.isEmpty()) {
            return null;
        }
        return "Login needs official 26.4.1 generated data. Missing: " + String.join(", ", missing)
                + ". Copy generated/reports/registries.json and generated/data/ into this server's data/ directory.";
    }

    public static GameData load(Path dataDirectory) throws IOException {
        String missing = missingFiles(dataDirectory);
        if (missing != null) {
            throw new IOException(missing);
        }

        Path generatedData = dataDirectory.resolve("data");
        Map<String, Map<String, Integer>> entryIds = readReportedRegistries(
                dataDirectory.resolve("reports/registries.json"));
        List<byte[]> registryPackets = new ArrayList<>();
        for (String registry : SYNCHRONIZED_REGISTRIES) {
            List<RegistryEntry> entries = readRegistryEntries(generatedData, registry);
            if (entries.isEmpty()) {
                Identifier identifier = Identifier.parse(registry);
                throw new IOException("Missing generated registry entries under "
                        + generatedData.resolve(identifier.namespace()).resolve(identifier.path()));
            }
            registryPackets.add(encodeRegistryPacket(registry, entries));
            Map<String, Integer> ids = new HashMap<>();
            for (int index = 0; index < entries.size(); index++) {
                ids.put(entries.get(index).id(), index);
            }
            entryIds.put(registry, ids);
        }

        if (!entryIds.getOrDefault("minecraft:dimension_type", Map.of()).containsKey("minecraft:overworld")) {
            throw new IOException("Generated 26.4.1 data has no minecraft:overworld dimension type");
        }
        if (!Files.isDirectory(generatedData.resolve("minecraft/tags"))) {
            throw new IOException("Missing generated tags under " + generatedData.resolve("minecraft/tags"));
        }
        int overworldDimensionId = entryIds.get("minecraft:dimension_type").get("minecraft:overworld");
        int plainsBiomeId = entryIds.getOrDefault("minecraft:worldgen/biome", Map.of())
                .getOrDefault("minecraft:plains", 0);
        int playerEntityTypeId = entryIds.getOrDefault("minecraft:entity_type", Map.of())
                .getOrDefault("minecraft:player", 0);
        byte[] tagsPacket = encodeTagsPacket(generatedData, entryIds);
        return new GameData(registryPackets, tagsPacket, overworldDimensionId, plainsBiomeId, playerEntityTypeId);
    }

    public List<byte[]> registryPackets() {
        return registryPackets;
    }

    public byte[] tagsPacket() {
        return tagsPacket;
    }

    public int overworldDimensionId() {
        return overworldDimensionId;
    }

    public int plainsBiomeId() {
        return plainsBiomeId;
    }

    public int playerEntityTypeId() {
        return playerEntityTypeId;
    }

    public static List<String> synchronizedRegistries() {
        return SYNCHRONIZED_REGISTRIES;
    }

    private static Map<String, Map<String, Integer>> readReportedRegistries(Path report) throws IOException {
        Map<String, Object> root = requireObject(Json.parse(report), "registry report");
        Map<String, Map<String, Integer>> registries = new HashMap<>();
        for (Map.Entry<String, Object> registry : root.entrySet()) {
            Map<String, Object> definition = requireObject(registry.getValue(), registry.getKey());
            Object entriesValue = definition.get("entries");
            if (entriesValue == null) {
                continue;
            }
            Map<String, Object> entries = requireObject(entriesValue, registry.getKey() + ".entries");
            Map<String, Integer> ids = new HashMap<>();
            for (Map.Entry<String, Object> entry : entries.entrySet()) {
                Map<String, Object> details = requireObject(entry.getValue(), entry.getKey());
                ids.put(entry.getKey(), requireInt(details.get("protocol_id"), entry.getKey() + ".protocol_id"));
            }
            registries.put(registry.getKey(), ids);
        }
        return registries;
    }

    private static List<RegistryEntry> readRegistryEntries(Path generatedData, String registry) throws IOException {
        Identifier identifier = Identifier.parse(registry);
        Map<String, RegistryEntry> entries = new TreeMap<>();
        try (var namespaces = Files.list(generatedData)) {
            for (Path namespace : namespaces.filter(Files::isDirectory).sorted().toList()) {
                Path registryDirectory = namespace.resolve(identifier.path());
                if (!Files.isDirectory(registryDirectory)) {
                    continue;
                }
                try (var files = Files.walk(registryDirectory)) {
                    for (Path file : files.filter(Files::isRegularFile)
                            .filter(path -> path.getFileName().toString().endsWith(".json"))
                            .sorted()
                            .toList()) {
                        String path = registryDirectory.relativize(file).toString().replace('\\', '/');
                        String entryPath = path.substring(0, path.length() - ".json".length());
                        String entryId = namespace.getFileName() + ":" + entryPath;
                        Object value = RegistrySyncData.transform(registry, Json.parse(file));
                        byte[] nbt = NbtCodec.writeAnonymous(value);
                        if (entries.putIfAbsent(entryId, new RegistryEntry(entryId, nbt)) != null) {
                            throw new IOException("Duplicate registry entry: " + entryId);
                        }
                    }
                }
            }
        }
        return entries.values().stream().sorted(Comparator.comparing(RegistryEntry::id)).toList();
    }

    private static byte[] encodeRegistryPacket(String registry, List<RegistryEntry> entries) throws IOException {
        ByteArrayOutputStream output = packet(0x07);
        writeString(output, registry);
        PacketCodec.writeVarInt(output, entries.size());
        for (RegistryEntry entry : entries) {
            writeString(output, entry.id());
            output.write(1);
            output.write(entry.nbt());
        }
        return output.toByteArray();
    }

    private static byte[] encodeTagsPacket(Path generatedData, Map<String, Map<String, Integer>> entryIds)
            throws IOException {
        List<TagRegistry> registries = new ArrayList<>();
        Set<String> seenRegistries = new HashSet<>();
        List<String> registryNames = new ArrayList<>();
        for (String registry : BUILT_IN_TAG_REGISTRIES) {
            if (seenRegistries.add(registry)) {
                registryNames.add(registry);
            }
        }
        for (String registry : SYNCHRONIZED_REGISTRIES) {
            if (seenRegistries.add(registry)) {
                registryNames.add(registry);
            }
        }
        for (String registry : registryNames) {
            List<Tag> tags = readTags(generatedData, registry, entryIds);
            if (!tags.isEmpty()) {
                registries.add(new TagRegistry(registry, tags));
            }
        }
        if (registries.isEmpty()) {
            throw new IOException("No generated tags found under " + generatedData);
        }

        ByteArrayOutputStream output = packet(0x0e);
        PacketCodec.writeVarInt(output, registries.size());
        for (TagRegistry registry : registries) {
            writeString(output, registry.id());
            PacketCodec.writeVarInt(output, registry.tags().size());
            for (Tag tag : registry.tags()) {
                writeString(output, tag.id());
                PacketCodec.writeVarInt(output, tag.entries().size());
                for (int entry : tag.entries()) {
                    PacketCodec.writeVarInt(output, entry);
                }
            }
        }
        return output.toByteArray();
    }

    private static List<Tag> readTags(Path generatedData, String registry,
                                      Map<String, Map<String, Integer>> entryIds) throws IOException {
        Identifier identifier = Identifier.parse(registry);
        Map<String, Path> filesById = new TreeMap<>();
        try (var namespaces = Files.list(generatedData)) {
            for (Path namespace : namespaces.filter(Files::isDirectory).sorted().toList()) {
                Path tagDirectory = namespace.resolve("tags").resolve(identifier.path());
                if (!Files.isDirectory(tagDirectory)) {
                    continue;
                }
                try (var files = Files.walk(tagDirectory)) {
                    for (Path file : files.filter(Files::isRegularFile)
                            .filter(path -> path.getFileName().toString().endsWith(".json"))
                            .sorted()
                            .toList()) {
                        String relative = tagDirectory.relativize(file).toString().replace('\\', '/');
                        String tagPath = relative.substring(0, relative.length() - ".json".length());
                        String tagId = namespace.getFileName() + ":" + tagPath;
                        filesById.put(tagId, file);
                    }
                }
            }
        }

        Map<String, Integer> ids = entryIds.get(registry);
        if (ids == null && !filesById.isEmpty()) {
            throw new IOException("No protocol IDs available for tagged registry " + registry);
        }
        List<Tag> tags = new ArrayList<>();
        Map<String, List<Integer>> resolved = new HashMap<>();
        for (Map.Entry<String, Path> file : filesById.entrySet()) {
            List<Integer> values = resolveTag(file.getKey(), registry, filesById, entryIds,
                    new HashSet<>(), resolved);
            tags.add(new Tag(file.getKey(), values));
        }
        return tags;
    }

    private static List<Integer> resolveTag(String tagId, String registry, Map<String, Path> filesById,
                                            Map<String, Map<String, Integer>> entryIds, Set<String> resolving,
                                            Map<String, List<Integer>> resolved) throws IOException {
        List<Integer> cached = resolved.get(tagId);
        if (cached != null) {
            return cached;
        }
        if (!resolving.add(tagId)) {
            throw new IOException("Tag cycle in registry " + registry + ": " + tagId);
        }
        Path file = filesById.get(tagId);
        if (file == null) {
            throw new IOException("Missing referenced tag in registry " + registry + ": " + tagId);
        }
        Map<String, Object> definition = requireObject(Json.parse(file), file.toString());
        List<Object> values = requireArray(definition.get("values"), file + ".values");
        List<Integer> result = new ArrayList<>();
        for (Object value : values) {
            String valueId;
            boolean required = true;
            if (value instanceof String string) {
                valueId = string;
            } else {
                Map<String, Object> reference = requireObject(value, file + " tag value");
                valueId = requireString(reference.get("id"), file + " tag value id");
                Object requiredValue = reference.get("required");
                if (reference.containsKey("required")) {
                    if (!(requiredValue instanceof Boolean bool)) {
                        throw new IOException("Expected boolean required flag in " + file);
                    }
                    required = bool;
                }
            }
            if (valueId.startsWith("#")) {
                String nestedTag = normalizeIdentifier(valueId.substring(1), tagId);
                if (!filesById.containsKey(nestedTag)) {
                    if (required) {
                        throw new IOException("Missing required referenced tag in " + file + ": " + nestedTag);
                    }
                    continue;
                }
                result.addAll(resolveTag(nestedTag, registry, filesById, entryIds, resolving, resolved));
            } else {
                String entryId = normalizeIdentifier(valueId, tagId);
                Integer index = entryIds.getOrDefault(registry, Map.of()).get(entryId);
                if (index == null) {
                    if (required) {
                        throw new IOException("Missing required tag entry in " + file + ": " + entryId);
                    }
                    continue;
                }
                result.add(index);
            }
        }
        resolving.remove(tagId);
        List<Integer> immutableResult = List.copyOf(result);
        resolved.put(tagId, immutableResult);
        return immutableResult;
    }

    private static String normalizeIdentifier(String value, String contextId) throws IOException {
        if (value.contains(":")) {
            return value;
        }
        int separator = contextId.indexOf(':');
        if (separator < 0 || value.isBlank()) {
            throw new IOException("Invalid identifier: " + value);
        }
        return contextId.substring(0, separator + 1) + value;
    }

    private static ByteArrayOutputStream packet(int id) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PacketCodec.writeVarInt(output, id);
        return output;
    }

    static void writeString(ByteArrayOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length > 32_767 * 3) {
            throw new IOException("Protocol string is too long");
        }
        PacketCodec.writeVarInt(output, bytes.length);
        output.write(bytes);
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

    private static List<Object> requireArray(Object value, String description) throws IOException {
        if (!(value instanceof List<?> list)) {
            throw new IOException("Expected JSON array in " + description);
        }
        return new ArrayList<>(list);
    }

    private static String requireString(Object value, String description) throws IOException {
        if (!(value instanceof String string)) {
            throw new IOException("Expected string in " + description);
        }
        return string;
    }

    private static int requireInt(Object value, String description) throws IOException {
        if (!(value instanceof java.math.BigDecimal decimal)) {
            throw new IOException("Expected integer in " + description);
        }
        try {
            return decimal.intValueExact();
        } catch (ArithmeticException exception) {
            throw new IOException("Invalid integer in " + description, exception);
        }
    }

    private record Identifier(String namespace, String path) {
        private static Identifier parse(String value) throws IOException {
            int separator = value.indexOf(':');
            if (separator < 1 || separator == value.length() - 1) {
                throw new IOException("Invalid identifier: " + value);
            }
            return new Identifier(value.substring(0, separator), value.substring(separator + 1));
        }
    }

    private record RegistryEntry(String id, byte[] nbt) {
    }

    private record Tag(String id, List<Integer> entries) {
    }

    private record TagRegistry(String id, List<Tag> tags) {
    }
}
