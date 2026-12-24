package nebulaserver.world;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A flat world with a stone floor at y=63 and a small set of changed blocks.
 */
public final class FlatWorld {
    public static final int MIN_Y = -64;
    public static final int MAX_Y = 319;
    public static final int GROUND_Y = 63;
    public static final int AIR = 0;
    public static final int STONE = 1;

    private static final int MAX_HORIZONTAL = 30_000_000;
    private static final long HORIZONTAL_MASK = 0x3FFFFFFL;
    private static final long Y_MASK = 0xFFFL;

    private final Map<Long, Integer> overrides = new HashMap<>();

    public static long packBlockPos(int x, int y, int z) {
        return ((long) (x & HORIZONTAL_MASK) << 38)
                | ((long) (z & HORIZONTAL_MASK) << 12)
                | ((long) y & Y_MASK);
    }

    public static int blockX(long packed) {
        return (int) (packed >> 38);
    }

    public static int blockY(long packed) {
        return (int) (packed << 52 >> 52);
    }

    public static int blockZ(long packed) {
        return (int) (packed << 26 >> 38);
    }

    public static boolean isInWorld(int x, int y, int z) {
        return x >= -MAX_HORIZONTAL && x <= MAX_HORIZONTAL
                && z >= -MAX_HORIZONTAL && z <= MAX_HORIZONTAL
                && y >= MIN_Y && y <= MAX_Y;
    }

    public static int defaultState(int y) {
        return y == GROUND_Y ? STONE : AIR;
    }

    public synchronized int blockState(int x, int y, int z) {
        if (y < MIN_Y || y > MAX_Y) {
            return AIR;
        }
        Integer override = overrides.get(packBlockPos(x, y, z));
        return override != null ? override : defaultState(y);
    }

    public synchronized boolean setBlock(int x, int y, int z, int state) {
        if (!isInWorld(x, y, z) || (state != AIR && state != STONE)) {
            return false;
        }
        long key = packBlockPos(x, y, z);
        int previous = blockState(x, y, z);
        if (previous == state) {
            return false;
        }
        if (state == defaultState(y)) {
            overrides.remove(key);
        } else {
            overrides.put(key, state);
        }
        return true;
    }

    public synchronized boolean breakIfStone(int x, int y, int z) {
        return blockState(x, y, z) == STONE && setBlock(x, y, z, AIR);
    }

    public synchronized boolean placeIfAir(int x, int y, int z) {
        return blockState(x, y, z) == AIR && setBlock(x, y, z, STONE);
    }

    public synchronized List<Change> allChanges() {
        List<Change> changes = new ArrayList<>(overrides.size());
        for (Map.Entry<Long, Integer> entry : overrides.entrySet()) {
            long key = entry.getKey();
            changes.add(new Change(blockX(key), blockY(key), blockZ(key), entry.getValue()));
        }
        return changes;
    }

    public synchronized List<Change> changesInChunk(int chunkX, int chunkZ) {
        List<Change> changes = new ArrayList<>();
        for (Map.Entry<Long, Integer> entry : overrides.entrySet()) {
            long key = entry.getKey();
            int x = blockX(key);
            int y = blockY(key);
            int z = blockZ(key);
            if (Math.floorDiv(x, 16) == chunkX && Math.floorDiv(z, 16) == chunkZ) {
                changes.add(new Change(x, y, z, entry.getValue()));
            }
        }
        return changes;
    }

    public record Change(int x, int y, int z, int state) {
    }
}
