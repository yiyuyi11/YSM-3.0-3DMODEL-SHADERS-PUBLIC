package com.slowwalk;

/**
 * Ground speed of Minecraft 1.20.1 walking, for the slow walk input scale (no Minecraft classes: unit-checked on a
 * plain JVM by SpeedMathCheck).
 *
 * <p>Each tick on a full block, LivingEntity.aiStep/travel multiplies the move input by 0.98, normalises it when it is
 * longer than 1, adds input x 0.1 (player speed; the friction 0.6 cancels out of the move factor) to the velocity,
 * moves, then multiplies the velocity by 0.6 x 0.91 = 0.546. The settled speed is therefore
 * 20 x 0.1 x 0.98 x |input| / (1 - 0.546) = 4.317 blocks/s x |input| for |input| &lt;= 1.
 */
public final class SpeedMath {
    /** Vanilla walking speed on normal ground in blocks per second (input length 1, no speed effects). */
    public static final double WALK_SPEED = 20 * 0.1 * 0.98 / (1 - 0.6 * 0.91);

    /**
     * Default slow walk speed, blocks per second: Arknights: Endfield's own walk. Its walk loop
     * (A_actor_girl_walk_loop, 1.0667 s a cycle of two steps) plays in place, the planted feet sliding back 1.0875 m a
     * cycle (1.02 m/s): the speed the game moves at while it plays. YSM's Endfield models are 1.2 blocks to the game's
     * metre (Pelica's generated walk_slow: 1.3046 blocks a cycle, 1.1996 blocks a metre), so that is 1.22 blocks/s,
     * where YSM plays the walk alone at the game's cadence without the feet sliding.
     */
    public static final double ENDFIELD_WALK_SPEED = 1.22;

    private SpeedMath() {
    }

    /** Movement input factor that walks at speed (blocks per second): speed / {@link #WALK_SPEED}. */
    public static float factor(double speed) {
        return (float)(speed / WALK_SPEED);
    }

    /**
     * Factor for both move impulses: keeps the direction and makes the vector {@code factor} times the length vanilla
     * walks with, which is capped at 1 (diagonal keys give a vector of length 1.41 that vanilla normalises). Every
     * direction then walks at {@code factor x WALK_SPEED}, diagonals included.
     */
    public static float inputScale(float left, float forward, float factor) {
        float lengthSq = left * left + forward * forward;
        return lengthSq > 1f ? factor / (float)Math.sqrt(lengthSq) : factor;
    }

    /** Settled ground speed in blocks per second while slow walking with this factor. */
    public static double groundSpeed(double factor) {
        return WALK_SPEED * factor;
    }
}
