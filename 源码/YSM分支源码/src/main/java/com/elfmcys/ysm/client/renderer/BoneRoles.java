package com.elfmcys.ysm.client.renderer;

import com.elfmcys.ysm.client.gpu.GpuSkinner;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * The world-space pivots of the head, chest and pelvis bones of every entity YSM draws in the level's main pass, kept
 * from its latest drawn frame for {@link com.elfmcys.ysm.api.client.YsmModelQuery}. A bone's role is its name in the
 * humanoid skeleton: Head; the chest is Arm (an imported humanoid's shoulder centre), else halfway between the
 * LeftArm and RightArm pivots, else UpperBody or UpBody; the pelvis is AllBody.
 *
 * <p>
 * Execution: render thread only. Each entity's record is reused frame to frame and counts as current for
 * {@value #MAX_AGE} frames ({@link GpuSkinner#frame}); older records are dropped as frames go by.
 */
public final class BoneRoles {
    public static final int HEAD = 0;
    public static final int CHEST = 1;
    public static final int PELVIS = 2;
    private static final int MAX_AGE = 3;
    /** Frames between sweeps of the records of entities no longer drawn. */
    private static final int SWEEP = 200;
    private static final Int2ObjectOpenHashMap<Frame> FRAMES = new Int2ObjectOpenHashMap<>();
    /** Per model: the bone index of each role (the chest's second index, or -1), -1 for a role it lacks. */
    private static final Map<GeoModel, int[]> ROLE_BONES = new WeakHashMap<>();
    private static final Matrix4f BONE = new Matrix4f();
    private static final Vector3f POINT = new Vector3f();
    private static final Vector3f SECOND = new Vector3f();
    private static long swept;

    private BoneRoles() {}

    /** One entity's latest drawn frame: its interpolated position then and each known role's pivot. */
    private static final class Frame {
        long frame;
        double x;
        double y;
        double z;
        final double[] roles = new double[9];
        final boolean[] known = new boolean[3];
    }

    /**
     * Records the role pivots of an entity drawn in the level (no shadow pass, inventory or first-person mod draw):
     * data's published frame state and the pose stack its model was drawn with.
     */
    public static void record(Entity entity, GeoRenderData data, PoseStack poseStack) {
        if (!data.ctx.level() || data.ctx.irisShadow() || !data.modelState.isValid()) {
            return;
        }
        var model = data.modelState.getModel();
        var poses = data.modelState.getNativeState().getBonePoses();
        if (model == null || poses == null) {
            return;
        }
        var bones = ROLE_BONES.computeIfAbsent(model, BoneRoles::roleBones);
        var now = GpuSkinner.frame();
        if (now - swept > SWEEP) {
            swept = now;
            FRAMES.values().removeIf(frame -> now - frame.frame > MAX_AGE);
        }
        var frame = FRAMES.get(entity.getId());
        if (frame == null) {
            frame = new Frame();
            FRAMES.put(entity.getId(), frame);
        }
        var camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        var pose = poseStack.last().pose();
        for (var role = HEAD; role <= PELVIS; role++) {
            var first = bones[role == PELVIS ? 3 : role];
            frame.known[role] = first >= 0;
            if (first < 0) {
                continue;
            }
            pivot(model, poses, first, pose, POINT);
            if (role == CHEST && bones[2] >= 0) {
                pivot(model, poses, bones[2], pose, SECOND);
                POINT.add(SECOND).mul(0.5f);
            }
            // The level's pose stack carries the camera's turn on 1.20: undo it into the level's axes.
            RenderSystem.getInverseViewRotationMatrix().transform(POINT);
            frame.roles[role * 3] = camera.x + POINT.x;
            frame.roles[role * 3 + 1] = camera.y + POINT.y;
            frame.roles[role * 3 + 2] = camera.z + POINT.z;
        }
        frame.frame = now;
        frame.x = Mth.lerp(data.partialTicks, entity.xo, entity.getX());
        frame.y = Mth.lerp(data.partialTicks, entity.yo, entity.getY());
        frame.z = Mth.lerp(data.partialTicks, entity.zo, entity.getZ());
    }

    /** A bone's pivot drawn: its pose (model space, blocks) on the pivot, then the draw's pose stack. */
    private static void pivot(GeoModel model, com.elfmcys.ysm.natives.render.BonePoseView poses, int bone,
        Matrix4f pose, Vector3f out) {
        var pivot = model.sortedBones().get(bone).pivot();
        poses.getPose(bone, BONE).transformPosition(pivot.x / 16, pivot.y / 16, pivot.z / 16, out);
        pose.transformPosition(out);
    }

    private static int[] roleBones(GeoModel model) {
        int head = -1, arm = -1, left = -1, right = -1, upper = -1, up = -1, pelvis = -1;
        var bones = model.sortedBones();
        for (var i = 0; i < bones.size(); i++) {
            switch (bones.get(i).name()) {
                case "Head" -> head = i;
                case "Arm" -> arm = i;
                case "LeftArm" -> left = i;
                case "RightArm" -> right = i;
                case "UpperBody" -> upper = i;
                case "UpBody" -> up = i;
                case "AllBody" -> pelvis = i;
                default -> {
                }
            }
        }
        int chest;
        var second = -1;
        if (arm >= 0) {
            chest = arm;
        } else if (left >= 0 && right >= 0) {
            chest = left;
            second = right;
        } else {
            chest = upper >= 0 ? upper : up;
        }
        return new int[] {head, chest, second, pelvis};
    }

    /** Whether YSM drew the entity in the level within the last {@value #MAX_AGE} frames. */
    public static boolean drawn(Entity entity) {
        var frame = FRAMES.get(entity.getId());
        return frame != null && GpuSkinner.frame() - frame.frame <= MAX_AGE;
    }

    /**
     * A role's pivot in the level at partialTick: its drawn place moved with the entity from where it was drawn; null
     * when the entity was not drawn lately or its model has no bone for the role.
     */
    @Nullable
    public static Vec3 position(Entity entity, int role, float partialTick) {
        var frame = FRAMES.get(entity.getId());
        if (frame == null || GpuSkinner.frame() - frame.frame > MAX_AGE || !frame.known[role]) {
            return null;
        }
        return new Vec3(frame.roles[role * 3] + Mth.lerp(partialTick, entity.xo, entity.getX()) - frame.x,
            frame.roles[role * 3 + 1] + Mth.lerp(partialTick, entity.yo, entity.getY()) - frame.y,
            frame.roles[role * 3 + 2] + Mth.lerp(partialTick, entity.zo, entity.getZ()) - frame.z);
    }
}
