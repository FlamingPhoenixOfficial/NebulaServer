package nebulaserver.world;

import nebulaserver.nbt.NbtCodec;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Saves and loads world blocks (Anvil region files) and player data (NBT files).
 */
public final class WorldStorage {
    private static final Logger LOGGER = Logger.getLogger("NebulaServer");
    private static final Pattern REGION_NAME = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    private static final int MIN_SECTION_Y = FlatWorld.MIN_Y / 16;
    private static final int MAX_SECTION_Y = FlatWorld.MAX_Y / 16;
    private static final int BLOCKS_PER_SECTION = 16 * 16 * 16;

    private final Path worldDirectory;
    private final Path regionDirectory;
    private final Path playerDirectory;

    public WorldStorage(Path worldDirectory) {
        this.worldDirectory = worldDirectory;
        this.regionDirectory = worldDirectory.resolve("region");
        this.playerDirectory = worldDirectory.resolve("playerdata");
    }

    public synchronized FlatWorld loadWorld() throws IOException {
        FlatWorld world = new FlatWorld();
        if (!Files.isDirectory(regionDirectory)) {
            return world;
        }
        List<Path> files = new ArrayList<>();
        try (var stream = Files.list(regionDirectory)) {
            stream.filter(Files::isRegularFile).forEach(files::add);
        }
        Collections.sort(files);
        for (Path file : files) {
            Matcher matcher = REGION_NAME.matcher(file.getFileName().toString());
            if (!matcher.matches()) {
                continue;
            }
            int regionX;
            int regionZ;
            try {
                regionX = Integer.parseInt(matcher.group(1));
                regionZ = Integer.parseInt(matcher.group(2));
            } catch (NumberFormatException exception) {
                continue;
            }
            try {
                Map<Integer, byte[]> chunks = RegionFile.read(file);
                for (Map.Entry<Integer, byte[]> entry : chunks.entrySet()) {
                    try {
                        loadChunk(world, regionX, regionZ, entry.getKey(), entry.getValue());
                    } catch (IOException | RuntimeException exception) {
                        LOGGER.log(Level.WARNING, "Could not load chunk slot " + entry.getKey() + " in "
                                + file.getFileName() + ": " + exception.getMessage(), exception);
                    }
                }
            } catch (IOException exception) {
                LOGGER.log(Level.WARNING, "Could not read region file " + file.getFileName() + ": "
                        + exception.getMessage(), exception);
            }
        }
        return world;
    }

    public synchronized void saveWorld(FlatWorld world) throws IOException {
        Files.createDirectories(regionDirectory);
        Map<Long, List<FlatWorld.Change>> byChunk = new LinkedHashMap<>();
        for (FlatWorld.Change change : world.allChanges()) {
            int chunkX = Math.floorDiv(change.x(), 16);
            int chunkZ = Math.floorDiv(change.z(), 16);
            byChunk.computeIfAbsent(chunkKey(chunkX, chunkZ), key -> new ArrayList<>()).add(change);
        }

        Map<Long, Map<Integer, byte[]>> byRegion = new LinkedHashMap<>();
        for (Map.Entry<Long, List<FlatWorld.Change>> entry : byChunk.entrySet()) {
            long key = entry.getKey();
            int chunkX = (int) key;
            int chunkZ = (int) (key >> 32);
            byte[] nbt = buildChunkNbt(chunkX, chunkZ, entry.getValue());
            int regionX = Math.floorDiv(chunkX, 32);
            int regionZ = Math.floorDiv(chunkZ, 32);
            int slot = Math.floorMod(chunkX, 32) + Math.floorMod(chunkZ, 32) * 32;
            byRegion.computeIfAbsent(regionKey(regionX, regionZ), ignored -> new LinkedHashMap<>()).put(slot, nbt);
        }

        Set<Long> existingRegions = new HashSet<>();
        if (Files.isDirectory(regionDirectory)) {
            try (var stream = Files.list(regionDirectory)) {
                for (Path file : (Iterable<Path>) stream::iterator) {
                    String name = file.getFileName().toString();
                    Matcher matcher = REGION_NAME.matcher(name);
                    if (!matcher.matches()) {
                        continue;
                    }
                    try {
                        existingRegions.add(regionKey(Integer.parseInt(matcher.group(1)),
                                Integer.parseInt(matcher.group(2))));
                    } catch (NumberFormatException ignored) {
                        // Not a region this server can use.
                    }
                }
            }
        }
        for (long regionKey : existingRegions) {
            if (!byRegion.containsKey(regionKey)) {
                Files.deleteIfExists(regionFile(regionKey));
            }
        }
        for (Map.Entry<Long, Map<Integer, byte[]>> entry : byRegion.entrySet()) {
            RegionFile.write(regionFile(entry.getKey()), entry.getValue());
        }
    }

    public synchronized Optional<PlayerState> loadPlayer(UUID playerId) throws IOException {
        Path file = playerFile(playerId);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        Map<String, Object> root = NbtCodec.readNamedCompound(Files.readAllBytes(file));
        List<?> pos = numberList(root.get("Pos"), 3, "Pos");
        List<?> rotation = numberList(root.get("Rotation"), 2, "Rotation");
        double x = ((Number) pos.get(0)).doubleValue();
        double y = ((Number) pos.get(1)).doubleValue();
        double z = ((Number) pos.get(2)).doubleValue();
        float yaw = ((Number) rotation.get(0)).floatValue();
        float pitch = ((Number) rotation.get(1)).floatValue();
        boolean onGround = booleanValue(root.get("OnGround"));
        PlayerState state = new PlayerState(x, y, z, yaw, pitch, onGround);
        if (!state.isValid()) {
            throw new IOException("Player data is out of range");
        }
        return Optional.of(state);
    }

    public synchronized void savePlayer(UUID playerId, PlayerState state) throws IOException {
        if (!state.isValid()) {
            throw new IOException("Refusing to save invalid player state");
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("Pos", List.of(state.x(), state.y(), state.z()));
        root.put("Rotation", List.of(state.yaw(), state.pitch()));
        root.put("OnGround", state.onGround());
        byte[] nbt = NbtCodec.writeNamedCompound("", root);
        Files.createDirectories(playerDirectory);
        writeAtomically(playerFile(playerId), nbt);
    }

    private static void loadChunk(FlatWorld world, int regionX, int regionZ, int slot, byte[] nbt)
            throws IOException {
        Map<String, Object> root = NbtCodec.readNamedCompound(nbt);
        int chunkX = intValue(root.get("xPos"), "xPos");
        int chunkZ = intValue(root.get("zPos"), "zPos");
        if (Math.floorDiv(chunkX, 32) != regionX || Math.floorDiv(chunkZ, 32) != regionZ
                || slot != Math.floorMod(chunkX, 32) + Math.floorMod(chunkZ, 32) * 32) {
            throw new IOException("Chunk position (" + chunkX + ", " + chunkZ + ") does not match its region slot");
        }
        Object sectionsValue = root.get("sections");
        if (!(sectionsValue instanceof List<?> sections)) {
            throw new IOException("Chunk is missing its sections list");
        }
        for (Object sectionValue : sections) {
            if (!(sectionValue instanceof Map<?, ?> section)) {
                throw new IOException("Chunk section must be a compound");
            }
            int sectionY = intValue(section.get("Y"), "section Y");
            if (sectionY < MIN_SECTION_Y || sectionY > MAX_SECTION_Y) {
                continue;
            }
            Object blockStatesValue = section.get("block_states");
            if (blockStatesValue == null) {
                applySection(world, chunkX, chunkZ, sectionY, new int[BLOCKS_PER_SECTION]);
                continue;
            }
            if (!(blockStatesValue instanceof Map<?, ?> blockStates)) {
                throw new IOException("block_states must be a compound");
            }
            Object paletteValue = blockStates.get("palette");
            if (!(paletteValue instanceof List<?> palette) || palette.isEmpty() || palette.size() > 4096) {
                throw new IOException("block_states has an invalid palette");
            }
            int[] paletteStates = new int[palette.size()];
            for (int index = 0; index < palette.size(); index++) {
                Object entry = palette.get(index);
                if (!(entry instanceof Map<?, ?> block) || !(block.get("Name") instanceof String name)) {
                    throw new IOException("Palette entry is missing its block name");
                }
                paletteStates[index] = switch (name) {
                    case "minecraft:air" -> FlatWorld.AIR;
                    case "minecraft:stone" -> FlatWorld.STONE;
                    default -> -1;
                };
            }
            int[] states = new int[BLOCKS_PER_SECTION];
            if (paletteStates.length == 1) {
                java.util.Arrays.fill(states, paletteStates[0]);
            } else {
                int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(paletteStates.length - 1));
                int entriesPerLong = 64 / bits;
                int expectedLongs = (BLOCKS_PER_SECTION + entriesPerLong - 1) / entriesPerLong;
                Object dataValue = blockStates.get("data");
                if (!(dataValue instanceof long[] data) || data.length != expectedLongs) {
                    throw new IOException("block_states data has the wrong length");
                }
                long mask = (1L << bits) - 1;
                for (int index = 0; index < BLOCKS_PER_SECTION; index++) {
                    long packed = data[index / entriesPerLong];
                    int paletteIndex = (int) ((packed >>> ((index % entriesPerLong) * bits)) & mask);
                    if (paletteIndex >= paletteStates.length) {
                        throw new IOException("Block state index is outside the palette");
                    }
                    states[index] = paletteStates[paletteIndex];
                }
            }
            applySection(world, chunkX, chunkZ, sectionY, states);
        }
    }

    private static void applySection(FlatWorld world, int chunkX, int chunkZ, int sectionY, int[] states) {
        int baseY = sectionY * 16;
        for (int index = 0; index < BLOCKS_PER_SECTION; index++) {
            int state = states[index];
            if (state != FlatWorld.AIR && state != FlatWorld.STONE) {
                continue;
            }
            int x = chunkX * 16 + (index & 15);
            int z = chunkZ * 16 + ((index >> 4) & 15);
            int y = baseY + ((index >> 8) & 15);
            if (state != FlatWorld.defaultState(y)) {
                world.setBlock(x, y, z, state);
            }
        }
    }

    private static byte[] buildChunkNbt(int chunkX, int chunkZ, List<FlatWorld.Change> changes) throws IOException {
        Map<Long, Integer> overrides = new HashMap<>();
        for (FlatWorld.Change change : changes) {
            overrides.put(FlatWorld.packBlockPos(change.x(), change.y(), change.z()), change.state());
        }
        List<Object> sections = new ArrayList<>();
        for (int sectionY = MIN_SECTION_Y; sectionY <= MAX_SECTION_Y; sectionY++) {
            int baseY = sectionY * 16;
            boolean hasAir = false;
            boolean hasStone = false;
            int[] states = new int[BLOCKS_PER_SECTION];
            for (int index = 0; index < BLOCKS_PER_SECTION; index++) {
                int x = chunkX * 16 + (index & 15);
                int z = chunkZ * 16 + ((index >> 4) & 15);
                int y = baseY + ((index >> 8) & 15);
                Integer override = overrides.get(FlatWorld.packBlockPos(x, y, z));
                int state = override != null ? override : FlatWorld.defaultState(y);
                if (state == FlatWorld.STONE) {
                    states[index] = 1;
                    hasStone = true;
                } else {
                    states[index] = 0;
                    hasAir = true;
                }
            }

            List<Object> palette = new ArrayList<>();
            if (hasAir) {
                palette.add(Map.of("Name", "minecraft:air"));
            }
            if (hasStone) {
                palette.add(Map.of("Name", "minecraft:stone"));
            }
            Map<String, Object> blockStates = new LinkedHashMap<>();
            blockStates.put("palette", palette);
            if (palette.size() == 2) {
                int bits = 4;
                int entriesPerLong = 64 / bits;
                long[] data = new long[(BLOCKS_PER_SECTION + entriesPerLong - 1) / entriesPerLong];
                for (int index = 0; index < BLOCKS_PER_SECTION; index++) {
                    if (states[index] != 0) {
                        data[index / entriesPerLong] |= (long) states[index]
                                << ((index % entriesPerLong) * bits);
                    }
                }
                blockStates.put("data", data);
            }
            Map<String, Object> section = new LinkedHashMap<>();
            section.put("Y", (byte) sectionY);
            section.put("block_states", blockStates);
            sections.add(section);
        }

        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("xPos", chunkX);
        chunk.put("zPos", chunkZ);
        chunk.put("yPos", MIN_SECTION_Y);
        chunk.put("Status", "minecraft:full");
        chunk.put("sections", sections);
        return NbtCodec.writeNamedCompound("", chunk);
    }

    private static List<?> numberList(Object value, int expectedSize, String field) throws IOException {
        if (!(value instanceof List<?> list) || list.size() != expectedSize) {
            throw new IOException("Player data field " + field + " is missing or has the wrong size");
        }
        for (Object element : list) {
            if (!(element instanceof Number)) {
                throw new IOException("Player data field " + field + " must contain numbers");
            }
        }
        return list;
    }

    private static boolean booleanValue(Object value) throws IOException {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.byteValue() != 0;
        }
        throw new IOException("Player data field OnGround is missing or invalid");
    }

    private static int intValue(Object value, String field) throws IOException {
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        throw new IOException("NBT field " + field + " is missing or not a number");
    }

    private long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkZ << 32) | (chunkX & 0xFFFFFFFFL);
    }

    private long regionKey(int regionX, int regionZ) {
        return ((long) regionZ << 32) | (regionX & 0xFFFFFFFFL);
    }

    private Path regionFile(long regionKey) {
        int regionX = (int) regionKey;
        int regionZ = (int) (regionKey >> 32);
        return regionDirectory.resolve("r." + regionX + "." + regionZ + ".mca");
    }

    private Path playerFile(UUID playerId) {
        return playerDirectory.resolve(playerId.toString() + ".dat");
    }

    private static void writeAtomically(Path file, byte[] data) throws IOException {
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temp, data, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
