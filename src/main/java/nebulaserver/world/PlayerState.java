package nebulaserver.world;

/**
 * Saved state of one player: position, rotation, and ground contact.
 */
public record PlayerState(double x, double y, double z, float yaw, float pitch, boolean onGround) {
    public static final PlayerState DEFAULT = new PlayerState(0.5, 64.0, 0.5, 0.0f, 0.0f, true);

    public boolean isValid() {
        return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
                && Float.isFinite(yaw) && Float.isFinite(pitch)
                && Math.abs(x) <= 30_000_000.0 && Math.abs(z) <= 30_000_000.0
                && y >= FlatWorld.MIN_Y - 64 && y <= FlatWorld.MAX_Y + 64;
    }
}
