package nebulaserver.world;

import nebulaserver.nbt.NbtCodec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.InflaterInputStream;

public final class WorldStorageTest {
    private WorldStorageTest() {
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("nebula-world-storage-");
        try {
            verifyWorldRoundTripAndAnvilFormat(root);
            verifyPlayerRoundTrip(root);
        } finally {
            deleteTree(root);
        }
    }

    private static void verifyWorldRoundTripAndAnvilFormat(Path root) throws IOException {
        Path worldDirectory = root.resolve("world");
        WorldStorage storage = new WorldStorage(worldDirectory);
        FlatWorld defaults = storage.loadWorld();
        assertState(defaults.blockState(0, 63, 0), FlatWorld.STONE, "empty save floor");
        assertState(defaults.blockState(0, 64, 0), FlatWorld.AIR, "empty save air");

        FlatWorld world = new FlatWorld();
        if (!world.breakIfStone(0, 63, 0) || !world.placeIfAir(0, 64, 0)) {
            throw new AssertionError("Could not change blocks in the test world");
        }
        world.breakIfStone(-1, 63, -1);
        world.placeIfAir(-17, 65, -33);
        world.breakIfStone(513, 63, 0);
        storage.saveWorld(world);

        Path region00 = worldDirectory.resolve("region/r.0.0.mca");
        Path regionNeg = worldDirectory.resolve("region/r.-1.-1.mca");
        Path regionPos = worldDirectory.resolve("region/r.1.0.mca");
        for (Path file : List.of(region00, regionNeg, regionPos)) {
            if (!Files.isRegularFile(file)) {
                throw new AssertionError("Expected region file " + file.getFileName());
            }
        }
        verifyRegion00Format(region00);

        FlatWorld loaded = new WorldStorage(worldDirectory).loadWorld();
        assertState(loaded.blockState(0, 63, 0), FlatWorld.AIR, "broken floor");
        assertState(loaded.blockState(0, 64, 0), FlatWorld.STONE, "placed block");
        assertState(loaded.blockState(-1, 63, -1), FlatWorld.AIR, "negative broken floor");
        assertState(loaded.blockState(-17, 65, -33), FlatWorld.STONE, "negative placed block");
        assertState(loaded.blockState(513, 63, 0), FlatWorld.AIR, "far broken floor");
        assertState(loaded.blockState(1, 63, 1), FlatWorld.STONE, "untouched floor");
        assertState(loaded.blockState(0, 62, 0), FlatWorld.AIR, "untouched air");

        if (!loaded.setBlock(513, 63, 0, FlatWorld.STONE)) {
            throw new AssertionError("Could not restore the far floor block");
        }
        storage.saveWorld(loaded);
        if (Files.exists(regionPos)) {
            throw new AssertionError("Empty region file was kept after its changes were undone");
        }
        FlatWorld reloaded = new WorldStorage(worldDirectory).loadWorld();
        assertState(reloaded.blockState(513, 63, 0), FlatWorld.STONE, "restored far floor");
    }

    private static void verifyRegion00Format(Path regionFile) throws IOException {
        byte[] bytes = Files.readAllBytes(regionFile);
        if (bytes.length < 8192 || bytes.length % 4096 != 0) {
            throw new AssertionError("Region file is not made of 4 KiB sectors");
        }
        int location = readInt(bytes, 0);
        int offset = location >>> 8;
        int sectors = location & 0xFF;
        if (offset < 2 || sectors == 0) {
            throw new AssertionError("Chunk (0, 0) is missing from the region header");
        }
        int base = offset * 4096;
        if ((bytes[base + 4] & 0xFF) != 2) {
            throw new AssertionError("Chunk (0, 0) is not zlib compressed");
        }
        int length = readInt(bytes, base);
        if (length < 1 || length > sectors * 4096 - 4) {
            throw new AssertionError("Chunk (0, 0) has an invalid length");
        }
        byte[] compressed = Arrays.copyOfRange(bytes, base + 5, base + 4 + length);
        byte[] nbt;
        try (InputStream inflater = new InflaterInputStream(new ByteArrayInputStream(compressed))) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            inflater.transferTo(output);
            nbt = output.toByteArray();
        }
        if ((nbt[0] & 0xFF) != 10 || nbt[1] != 0 || nbt[2] != 0) {
            throw new AssertionError("Chunk NBT root should be an unnamed compound");
        }
        Map<String, Object> chunk = NbtCodec.readNamedCompound(nbt);
        requireInt(chunk.get("xPos"), 0, "chunk xPos");
        requireInt(chunk.get("zPos"), 0, "chunk zPos");
        requireInt(chunk.get("yPos"), -4, "chunk yPos");
        if (!"minecraft:full".equals(chunk.get("Status"))) {
            throw new AssertionError("Chunk status should be minecraft:full");
        }
        if (!(chunk.get("sections") instanceof List<?> sections) || sections.size() != 24) {
            throw new AssertionError("Chunk should contain all 24 sections");
        }
        verifyFloorSection(findSection(sections, 3));
        long[] placedData = verifyTwoPaletteSection(findSection(sections, 4));
        if (paletteIndex(placedData, localIndex(0, 0, 0)) != 1) {
            throw new AssertionError("Placed block at y=64 should be stone in the saved chunk");
        }
        if (paletteIndex(placedData, localIndex(1, 0, 0)) != 0) {
            throw new AssertionError("Untouched air next to the placed block should be air");
        }
        verifySinglePalette(findSection(sections, -4), "minecraft:air");
        verifySinglePalette(findSection(sections, 5), "minecraft:air");
    }

    private static Map<?, ?> findSection(List<?> sections, int sectionY) {
        for (Object value : sections) {
            if (value instanceof Map<?, ?> section && intOf(section.get("Y")) == sectionY) {
                return section;
            }
        }
        throw new AssertionError("Chunk is missing section Y " + sectionY);
    }

    private static void verifyFloorSection(Map<?, ?> section) {
        long[] data = verifyTwoPaletteSection(section);
        if (paletteIndex(data, localIndex(0, 15, 0)) != 0) {
            throw new AssertionError("Broken floor block should be air in the saved chunk");
        }
        if (paletteIndex(data, localIndex(1, 15, 0)) != 1) {
            throw new AssertionError("Untouched floor block should be stone in the saved chunk");
        }
    }

    private static long[] verifyTwoPaletteSection(Map<?, ?> section) {
        if (!(section.get("block_states") instanceof Map<?, ?> blockStates)) {
            throw new AssertionError("Section is missing block_states");
        }
        if (!(blockStates.get("palette") instanceof List<?> palette) || palette.size() != 2) {
            throw new AssertionError("Section should have an air and stone palette");
        }
        if (!"minecraft:air".equals(((Map<?, ?>) palette.get(0)).get("Name"))
                || !"minecraft:stone".equals(((Map<?, ?>) palette.get(1)).get("Name"))) {
            throw new AssertionError("Section palette order is wrong");
        }
        if (!(blockStates.get("data") instanceof long[] data) || data.length != 256) {
            throw new AssertionError("Section data should have 256 longs at 4 bits per block");
        }
        return data;
    }

    private static void verifySinglePalette(Map<?, ?> section, String expectedName) {
        if (!(section.get("block_states") instanceof Map<?, ?> blockStates)) {
            throw new AssertionError("Section is missing block_states");
        }
        if (!(blockStates.get("palette") instanceof List<?> palette) || palette.size() != 1
                || !expectedName.equals(((Map<?, ?>) palette.get(0)).get("Name"))) {
            throw new AssertionError("Section should have a single " + expectedName + " palette");
        }
        if (blockStates.containsKey("data")) {
            throw new AssertionError("Single-entry palette should not write block data");
        }
    }

    private static int paletteIndex(long[] data, int index) {
        int bits = 4;
        int entriesPerLong = 64 / bits;
        return (int) ((data[index / entriesPerLong] >>> ((index % entriesPerLong) * bits)) & 0xFL);
    }

    private static int localIndex(int x, int y, int z) {
        return y * 256 + z * 16 + x;
    }

    private static void verifyPlayerRoundTrip(Path root) throws IOException {
        Path worldDirectory = root.resolve("player-world");
        WorldStorage storage = new WorldStorage(worldDirectory);
        UUID playerId = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        if (storage.loadPlayer(playerId).isPresent()) {
            throw new AssertionError("Missing player file should load as empty");
        }
        PlayerState state = new PlayerState(12.5, 64.0, -7.5, 90.0f, 15.0f, false);
        storage.savePlayer(playerId, state);
        Path playerFile = worldDirectory.resolve("playerdata/" + playerId + ".dat");
        if (!Files.isRegularFile(playerFile)) {
            throw new AssertionError("Player data file was not created");
        }
        Map<String, Object> nbt = NbtCodec.readNamedCompound(Files.readAllBytes(playerFile));
        if (!(nbt.get("Pos") instanceof List<?> pos) || pos.size() != 3
                || !(nbt.get("Rotation") instanceof List<?> rotation) || rotation.size() != 2
                || !Boolean.FALSE.equals(nbt.get("OnGround"))) {
            throw new AssertionError("Player data NBT has the wrong fields: " + nbt);
        }
        Optional<PlayerState> loaded = new WorldStorage(worldDirectory).loadPlayer(playerId);
        if (!loaded.equals(Optional.of(state))) {
            throw new AssertionError("Player data did not round-trip: " + loaded);
        }

        UUID corruptId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        storage.savePlayer(corruptId, state);
        Files.writeString(worldDirectory.resolve("playerdata/" + corruptId + ".dat"), "not nbt");
        try {
            storage.loadPlayer(corruptId);
        } catch (IOException expected) {
            // Corrupt player data is rejected.
        }
        try {
            storage.savePlayer(UUID.randomUUID(), new PlayerState(Double.NaN, 64.0, 0.5, 0.0f, 0.0f, true));
            throw new AssertionError("Invalid player state was saved");
        } catch (IOException expected) {
            // Invalid player data is not written.
        }
    }

    private static void requireInt(Object value, int expected, String field) {
        if (intOf(value) != expected) {
            throw new AssertionError(field + " expected " + expected + " but was " + value);
        }
    }

    private static int intOf(Object value) {
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        throw new AssertionError("Expected an NBT number but was " + value);
    }

    private static int readInt(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24)
                | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8)
                | (bytes[offset + 3] & 0xFF);
    }

    private static void assertState(int actual, int expected, String field) {
        if (actual != expected) {
            throw new AssertionError(field + " expected " + expected + " but was " + actual);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException exception) {
                    throw new java.io.UncheckedIOException(exception);
                }
            });
        } catch (java.io.UncheckedIOException exception) {
            throw exception.getCause();
        }
    }
}
