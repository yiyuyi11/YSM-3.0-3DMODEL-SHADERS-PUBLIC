package com.elfmcys.ysm.client.entity;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.AABB;

/**
 * The blocks an entity's springs collide with ({@link com.elfmcys.ysm.natives.render.NativeModelState#environment}):
 * the ground under its feet (the highest block collision top under its footprint, at most {@value #GROUND_DEPTH}
 * blocks below the feet and no higher than them) and up to {@value #MAX_BOXES} block boxes that rise above that ground
 * within {@value #REACH} blocks of its body (walls, stairs, slabs, fences), adjoining ones merged, the nearest first.
 * Read from the level's collision shapes with the entity's own collision context only when the entity enters another
 * block or changes its pose (standing, crouching, swimming, sleeping), and every {@value #REFRESH_TICKS} ticks for
 * edits around a still one; world coordinates. A frame without a read allocates nothing.
 */
public final class SpringEnvironment {
    /** At most this many boxes (native PhysicsFrame::kMaxBoxes). */
    public static final int MAX_BOXES = 8;
    /** How far from the body's vertical axis boxes count, and how far below the feet the ground is looked for. */
    private static final double REACH = 1.5;
    private static final double GROUND_DEPTH = 2.0;
    /** A collision top at most this far above the feet is still the ground they stand on (a block's edge). */
    private static final double SUPPORT = 0.05;
    private static final int REFRESH_TICKS = 40;
    /** Boxes read at most, before merging. */
    private static final int MAX_GATHERED = 64;
    private static final double EPSILON = 1e-7;

    private final double[] boxes = new double[MAX_BOXES * 6];
    private final List<double[]> gathered = new ArrayList<>();
    /** Box arrays of earlier reads, taken again by the next. */
    private final List<double[]> spare = new ArrayList<>();
    private int boxCount;
    private double ground = Double.NaN;
    private long block = Long.MIN_VALUE;
    private Pose pose;
    private int gatheredTick;

    /** Reads the blocks again when the entity is in another block or pose than at the latest read, or it is old. */
    public void update(Entity entity) {
        var at = entity.blockPosition().asLong();
        var now = entity.getPose();
        var tick = entity.tickCount;
        if (at == block && now == pose && tick >= gatheredTick && tick - gatheredTick < REFRESH_TICKS) {
            return;
        }
        block = at;
        pose = now;
        gatheredTick = tick;
        gather(entity);
    }

    /** The ground's height under the feet, world y; NaN: none within reach. */
    public double ground() {
        return ground;
    }

    /** The boxes: minX, minY, minZ, maxX, maxY, maxZ each, {@link #boxCount} of them. */
    public double[] boxes() {
        return boxes;
    }

    public int boxCount() {
        return boxCount;
    }

    private void gather(Entity entity) {
        var level = entity.level();
        var bounds = entity.getBoundingBox();
        ground = Double.NaN;
        boxCount = 0;
        if (level == null) {
            return;
        }
        var below = new AABB(bounds.minX, bounds.minY - GROUND_DEPTH, bounds.minZ, bounds.maxX, bounds.minY + SUPPORT,
            bounds.maxZ);
        for (var shape : level.getBlockCollisions(entity, below)) {
            for (var box : shape.toAabbs()) {
                if (box.maxY <= bounds.minY + SUPPORT && box.maxX > bounds.minX && box.minX < bounds.maxX
                    && box.maxZ > bounds.minZ && box.minZ < bounds.maxZ && !(box.maxY <= ground)) {
                    ground = box.maxY;
                }
            }
        }
        var x = (bounds.minX + bounds.maxX) / 2;
        var z = (bounds.minZ + bounds.maxZ) / 2;
        var floor = Double.isNaN(ground) ? bounds.minY - GROUND_DEPTH : ground;
        var near = new AABB(x - REACH, Math.max(floor, bounds.minY - 0.5), z - REACH, x + REACH, bounds.maxY + 0.25,
            z + REACH);
        spare.addAll(gathered);
        gathered.clear();
        reading:
        for (var shape : level.getBlockCollisions(entity, near)) {
            for (var box : shape.toAabbs()) {
                if (box.maxY <= floor + 1e-3) {
                    continue;
                }
                var read = spare.isEmpty() ? new double[6] : spare.remove(spare.size() - 1);
                read[0] = box.minX;
                read[1] = box.minY;
                read[2] = box.minZ;
                read[3] = box.maxX;
                read[4] = box.maxY;
                read[5] = box.maxZ;
                gathered.add(read);
                if (gathered.size() >= MAX_GATHERED) {
                    break reading;
                }
            }
        }
        merge();
        gathered.sort((a, b) -> Double.compare(distance(a, x, z, bounds), distance(b, x, z, bounds)));
        for (var box : gathered) {
            if (boxCount == MAX_BOXES || distance(box, x, z, bounds) > REACH) {
                break;
            }
            System.arraycopy(box, 0, boxes, boxCount++ * 6, 6);
        }
    }

    /** Joins boxes that share their extent on two axes and touch or overlap on the third (a wall's blocks). */
    private void merge() {
        for (var merged = true; merged;) {
            merged = false;
            for (var i = 0; i < gathered.size() && !merged; i++) {
                for (var j = i + 1; j < gathered.size() && !merged; j++) {
                    var a = gathered.get(i);
                    var b = gathered.get(j);
                    var apart = -1;
                    var other = 0;
                    for (var axis = 0; axis < 3; axis++) {
                        if (Math.abs(a[axis] - b[axis]) > EPSILON || Math.abs(a[axis + 3] - b[axis + 3]) > EPSILON) {
                            apart = axis;
                            other++;
                        }
                    }
                    if (other == 0 || other == 1 && a[apart + 3] >= b[apart] - EPSILON
                        && b[apart + 3] >= a[apart] - EPSILON) {
                        if (other == 1) {
                            a[apart] = Math.min(a[apart], b[apart]);
                            a[apart + 3] = Math.max(a[apart + 3], b[apart + 3]);
                        }
                        spare.add(gathered.remove(j));
                        merged = true;
                    }
                }
            }
        }
    }

    /** How far a box lies from the body's vertical axis (x, z) between the bounds' bottom and top. */
    private static double distance(double[] box, double x, double z, AABB bounds) {
        var dx = Math.max(Math.max(box[0] - x, x - box[3]), 0);
        var dz = Math.max(Math.max(box[2] - z, z - box[5]), 0);
        var dy = Math.max(Math.max(box[1] - bounds.maxY, bounds.minY - box[4]), 0);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
