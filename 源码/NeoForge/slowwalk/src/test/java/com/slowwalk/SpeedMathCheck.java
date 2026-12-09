package com.slowwalk;

import java.util.Locale;

/**
 * Unit check of the slow walk speed math on a plain JVM (run by build.sh). Scales keyboard inputs with
 * SpeedMath.inputScale as SlowWalkClient does, runs Minecraft 1.20.1's ground movement tick by tick until the speed
 * settles (LivingEntity.aiStep/travel on a block with friction 0.6, player speed 0.1, float arithmetic as in the game)
 * and compares with SpeedMath.groundSpeed. Prints the factor -> blocks/s table quoted in the README; exit status 1 on
 * a mismatch.
 */
public final class SpeedMathCheck {
    /** (left, forward) impulses of W, S, A, W+A and S+D. */
    private static final float[][] KEYS = {{0, 1}, {0, -1}, {1, 0}, {1, 1}, {-1, -1}};
    /** walkSpeed settings checked (blocks per second): the range's ends, the default, the YSM band edges. */
    private static final double[] SPEEDS = {0.86, 1.0, 1.22, 1.5, 2.0, 2.2, 2.8, 3.4, 4.0, SpeedMath.WALK_SPEED};
    /** Pelica's own walk speed (YSM's generated walk_slow: 1.3046 blocks a cycle over the game's 1.0667 s). */
    private static final double PELICA_WALK = 1.2231;

    private SpeedMathCheck() {
    }

    public static void main(String[] args) {
        int bad = 0;
        double walk = settledSpeed(0, 1);
        double diagonal = settledSpeed(1, 1);
        System.out.printf(Locale.ROOT, "vanilla W: %.3f b/s (SpeedMath.WALK_SPEED %.3f), vanilla W+A: %.3f b/s%n", walk,
            SpeedMath.WALK_SPEED, diagonal);
        if (Math.abs(walk - SpeedMath.WALK_SPEED) > 1e-3) {
            bad++;
        }
        System.out.println("walkSpeed | factor | simulated W / S / A / W+A / S+D | YSM (Pelica) | own walk clip pace");
        for (double walkSpeed : SPEEDS) {
            float factor = SpeedMath.factor(walkSpeed);
            double expected = SpeedMath.groundSpeed(factor);
            if (Math.abs(expected - walkSpeed) > 1e-4) {
                bad++;
            }
            StringBuilder simulated = new StringBuilder();
            for (float[] key : KEYS) {
                float scale = SpeedMath.inputScale(key[0], key[1], factor);
                double speed = settledSpeed(key[0] * scale, key[1] * scale);
                if (Math.abs(speed - expected) > 2e-3) {
                    bad++;
                }
                simulated.append(String.format(Locale.ROOT, " %.3f", speed));
            }
            System.out.printf(Locale.ROOT, "%.3f | %.4f |%s | %s | x%.2f%n", walkSpeed, factor, simulated,
                band(expected), expected / SpeedMath.WALK_SPEED);
        }
        System.out.println(bad == 0 ? "speed math OK" : bad + " mismatch(es)");
        System.exit(bad == 0 ? 0 : 1);
    }

    /**
     * YSM's generated set (slow_walk_below 4.0) for Pelica: the Endfield walk alone at and under her own walk speed, at
     * its cadence there x speed / own speed; blended towards the jog up to 4.0; the jog from 4.0 on.
     */
    private static String band(double speed) {
        return speed <= PELICA_WALK + 1e-3 ? String.format(Locale.ROOT, "Endfield walk, x%.2f of its cadence",
            speed / PELICA_WALK) : speed < 4.0 ? String.format(Locale.ROOT, "walk %.0f%% + jog", 100 * (4.0 - speed)
            / (4.0 - PELICA_WALK)) : "jog";
    }

    /** Settled ground speed (blocks/s) of a constant move input: 1.20.1 LivingEntity.travel on friction 0.6. */
    private static double settledSpeed(float left, float forward) {
        float friction = 0.6f;
        float moveSpeed = 0.1f * (0.21600002f / (friction * friction * friction)); // getFrictionInfluencedSpeed
        float drag = friction * 0.91f;
        double vx = 0;
        double vz = 0;
        double step = 0;
        for (int tick = 0; tick < 200; tick++) {
            float xxa = left * 0.98f; // LivingEntity.aiStep
            float zza = forward * 0.98f;
            double x = xxa;
            double z = zza;
            double lengthSq = x * x + z * z; // getInputVector: normalised when longer than 1
            if (lengthSq > 1) {
                double length = Math.sqrt(lengthSq);
                x /= length;
                z /= length;
            }
            vx += x * moveSpeed; // moveRelative (the facing rotation keeps the length)
            vz += z * moveSpeed;
            step = Math.sqrt(vx * vx + vz * vz); // move: this tick's displacement
            vx *= drag;
            vz *= drag;
        }
        return step * 20;
    }
}
