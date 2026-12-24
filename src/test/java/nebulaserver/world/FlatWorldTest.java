package nebulaserver.world;

import java.util.List;

public final class FlatWorldTest {
    private FlatWorldTest() {
    }

    public static void run() {
        FlatWorld world = new FlatWorld();
        assertState(world.blockState(0, 63, 0), FlatWorld.STONE, "default floor");
        assertState(world.blockState(0, 64, 0), FlatWorld.AIR, "default air");
        assertState(world.blockState(0, 62, 0), FlatWorld.AIR, "below floor");

        if (!world.breakIfStone(0, 63, 0)) {
            throw new AssertionError("Stone floor block was not broken");
        }
        assertState(world.blockState(0, 63, 0), FlatWorld.AIR, "broken floor");
        List<FlatWorld.Change> changes = world.changesInChunk(0, 0);
        if (changes.size() != 1 || changes.get(0).state() != FlatWorld.AIR) {
            throw new AssertionError("Broken block was not tracked in its chunk");
        }

        if (!world.placeIfAir(0, 64, 0)) {
            throw new AssertionError("Air block was not filled");
        }
        assertState(world.blockState(0, 64, 0), FlatWorld.STONE, "placed block");
        if (world.setBlock(0, 64, 0, FlatWorld.AIR)
                && world.changesInChunk(0, 0).stream().anyMatch(change -> change.y() == 64)) {
            throw new AssertionError("Removing a default air block kept its override");
        }
        List<FlatWorld.Change> chunkZero = world.changesInChunk(0, 0);
        if (chunkZero.size() != 1 || chunkZero.get(0).x() != 0 || !world.changesInChunk(1, 0).isEmpty()) {
            throw new AssertionError("Chunk filtering returned the wrong changes");
        }

        for (int x : new int[] {-30_000_000, -1, 0, 1, 30_000_000}) {
            for (int y : new int[] {-64, -1, 0, 63, 319}) {
                for (int z : new int[] {-30_000_000, -1, 0, 1, 30_000_000}) {
                    long packed = FlatWorld.packBlockPos(x, y, z);
                    assertState(FlatWorld.blockX(packed), x, "packed x");
                    assertState(FlatWorld.blockY(packed), y, "packed y");
                    assertState(FlatWorld.blockZ(packed), z, "packed z");
                }
            }
        }
    }

    private static void assertState(int actual, int expected, String field) {
        if (actual != expected) {
            throw new AssertionError(field + " expected " + expected + " but was " + actual);
        }
    }
}
