package com.elfmcys.ysm.client.animation.loco;

import net.minecraft.world.entity.Entity;

/**
 * The walking pace a main predicate gives its controller each frame ({@code CodedAnimationController#setWalkPace}):
 * the body's ground speed over Minecraft's walking speed, at which a walk clip lasts one cycle. Walking clips that YSM's
 * own player plays (a model's own walk, and the generated walk and walk_back where the loco machine passes them on)
 * then step at the body's pace with their own stride: as before at 4.317 blocks a second, slower and unhurried when the
 * body walks slower (the slow-walk mod, a maid strolling, slowness, using an item). One per predicate, so per entity.
 */
public final class WalkPace {
    /** Blocks per tick beyond which a displacement is a teleport, not walking. */
    private static final double TELEPORT = 2.0;
    /** Ticks without a frame after which the speed starts over. */
    private static final int STALE = 4;
    /** Fastest pace (a knockback while the state still says walk). */
    private static final float MAX_PACE = 2f;

    private boolean seen;
    private int tick;
    /**
     * Ground speed, blocks per second: each tick's displacement averaged with the speed before it (remote bodies, other
     * players and mobs, move by interpolated server positions).
     */
    private float speed;

    /** The pace as of the entity's latest tick. */
    public float of(Entity entity, int entityTick) {
        if (!seen || entityTick != tick) {
            var moved = Math.hypot(entity.getX() - entity.xo, entity.getZ() - entity.zo);
            var now = moved > TELEPORT ? 0f : (float)(moved * 20);
            speed = !seen || entityTick < tick || entityTick - tick > STALE ? now : (speed + now) / 2;
            seen = true;
            tick = entityTick;
        }
        return Math.min(speed / LocoStateMachine.WALK_SPEED, MAX_PACE);
    }
}
