package com.ysmnpr.endfield;

import com.ysmnpr.endfield.CharacterCapture.Captured;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL32;
import org.lwjgl.system.MemoryUtil;

/**
 * What the CPU skin gave this mod besides the vertices, for characters YSM skins on the GPU (YsmGpuSkin: model space,
 * drawn from YSM's buffer through an external arena page with the pose as the draw's model matrix):
 * <ul>
 * <li>the rest pose of each baked model (YSM's bind-pose buffer, read once): the FULL tier's reference mesh
 * ({@link NprRenderer.Slot#cpu}: overlay card runs, brow pass runs and catchlight topology by uv, the first self-shadow
 * box) and the rain anchors (its rest positions and normals in her body frame);</li>
 * <li>FULL characters, every frame: the skin's AABB (written by YSM's compute pass) and the vertices of the iris runs
 * (catchlights, eye discs), copied on the GPU into a readback ring and read once their frame's fence has signalled, so
 * the CPU never waits: the box and the eyes are one to {@value #RING} frames old, in model space, and this frame's
 * pose places them.</li>
 * </ul>
 * Render thread only.
 */
final class GpuSkins {
    private static final int STRIDE = GpuArena.STRIDE;
    private static final int RING = 4;
    /** Readback bytes per frame: AABBs and iris runs of the FULL characters (lodMaxFull plus the local player). */
    private static final int REGION = 1 << 18;
    private static final int BOUNDS_BYTES = 24;

    /** Rest pose of a baked model (NEW_ENTITY quads, model space), by YSM's baked model (weak: YSM owns it). */
    private static final Map<Object, ByteBuffer> REST = new WeakHashMap<>();
    private static ByteBuffer anchorStaging;

    private static int readback; // GL buffer of RING regions
    private static final long[] FENCES = new long[RING];
    private static final long[] REGION_FRAME = new long[RING];
    private static final int[] USED = new int[RING];
    @SuppressWarnings("unchecked")
    private static final ArrayList<Request>[] REQUESTS = new ArrayList[RING];
    private static ByteBuffer staging;
    private static final Matrix4f MODEL_TO_CAPTURE = new Matrix4f();

    static {
        for (var i = 0; i < RING; i++) {
            REQUESTS[i] = new ArrayList<>();
            REGION_FRAME[i] = -1L;
        }
    }

    /** One pending readback: bounds ({@code vertices} < 0) or {@code vertices} skin vertices from {@code first}. */
    private record Request(NprRenderer.Slot slot, Object model, int first, int vertices, int at) {
    }

    private GpuSkins() {}

    /**
     * Points {@code slot} at this frame's GPU skin and readies what the CPU path's skin gave: for FULL its reference
     * mesh (the model's rest pose, uv order of the skin), for a rained-on draw its rain anchors at the skin's offset.
     *
     * @param pose the draw pose (model space -> the captured view space), the draw's model matrix
     */
    static void capture(Captured c, NprRenderer.Slot slot, YsmGpuSkin.Skin skin, boolean full, boolean anchor,
        Matrix4f pose) {
        if (slot.cell != null) {
            slot.free(); // a CPU skin before (GPU skinning just came on): its cell and copies go
        }
        var vertices = skin.opaqueVertices & ~3;
        slot.gpuPage = GpuArena.external(skin.buffer, vertices / 4);
        slot.gpuBase = (int)(skin.byteOffset / STRIDE);
        slot.quads = vertices / 4;
        slot.gpuBounds = skin.boundsBuffer;
        slot.gpuBoundsOffset = skin.boundsOffset;
        // the cube part closes the opaque range: drawn with back faces culled (NprRenderer.drawCubes)
        var cubes = skin.cubeVertices & ~3;
        var valid = cubes > 0 && (skin.cubeFirst & 3) == 0 && skin.cubeFirst + cubes == vertices;
        slot.cubeQuad = valid ? skin.cubeFirst / 4 : 0;
        slot.cubeQuads = valid ? cubes / 4 : 0;
        slot.cubeFrontCw = valid && MODEL_TO_CAPTURE.set(NprRenderer.MODEL_VIEW).mul(pose).determinant3x3() < 0f;
        if (slot.model != skin.model || slot.vertices != vertices) {
            slot.model = skin.model; // the baked model (mesh LOD level): identity of the vertex order
            slot.vertices = vertices;
            slot.gpuAnchorModel = null; // anchors and reference belong to the previous vertex order
            if (slot.cpu != null) {
                slot.cpu.count = 0;
            }
        }
        if (full && (slot.cpu == null || slot.cpu.count != vertices)) {
            var rest = restPose(skin, vertices);
            if (rest != null) {
                var cpu = slot.cpu != null ? slot.cpu : (slot.cpu = new CpuMesh());
                var target = cpu.reserve(vertices);
                MemoryUtil.memCopy(MemoryUtil.memAddress0(rest), MemoryUtil.memAddress0(target),
                    (long)vertices * STRIDE);
                cpu.count = vertices;
                cpu.boxValid = false; // SelfShadow measures the rest pose until the first AABB arrives
            }
        }
        if (anchor) {
            if (slot.gpuAnchorModel != slot.model) {
                buildAnchors(c, slot, skin, vertices, pose);
            }
            if (slot.gpuAnchors != 0 && slot.gpuAnchorModel == slot.model) {
                slot.gpuPage.copyAnchors(slot.gpuAnchors, slot.gpuBase, vertices);
                slot.gpuAnchorFrame = NprLod.frame;
            }
        }
    }

    /** The rest pose of {@code skin}'s baked model, read from YSM's bind-pose buffer once; null if unreadable. */
    private static ByteBuffer restPose(YsmGpuSkin.Skin skin, int vertices) {
        var rest = REST.get(skin.model);
        if (rest != null && rest.capacity() >= vertices * STRIDE) {
            return rest;
        }
        if (skin.bindPoseBuffer == 0) {
            return null;
        }
        rest = MemoryUtil.memAlloc(vertices * STRIDE).order(ByteOrder.nativeOrder());
        // static data YSM uploaded when it baked the model: no draw of this frame writes it
        GlObjects.getBufferSubData(skin.bindPoseBuffer, skin.bindPoseOffset, (long)vertices * STRIDE,
            MemoryUtil.memAddress0(rest));
        var old = REST.put(skin.model, rest);
        if (old != null) {
            MemoryUtil.memFree(old);
        }
        return rest;
    }

    /** Her rain anchors from the rest pose (RainAnchors.build through this draw's model-view), into her own buffer. */
    private static void buildAnchors(Captured c, NprRenderer.Slot slot, YsmGpuSkin.Skin skin, int vertices,
        Matrix4f pose) {
        var rest = restPose(skin, vertices);
        if (rest == null) {
            return;
        }
        var bytes = vertices * RainAnchors.STRIDE;
        if (anchorStaging == null || anchorStaging.capacity() < bytes) {
            if (anchorStaging != null) {
                MemoryUtil.memFree(anchorStaging);
            }
            anchorStaging = MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
        }
        // the CPU path's skin was model-view x pose x rest-equivalent: the same map for the rest pose
        MODEL_TO_CAPTURE.set(NprRenderer.MODEL_VIEW).mul(pose);
        RainAnchors.build(rest, vertices, MODEL_TO_CAPTURE, c.bodyRight, c.bodyUp, c.bodyForward, c.bodyOrigin,
            anchorStaging);
        if (slot.gpuAnchors == 0) {
            slot.gpuAnchors = GlObjects.buffer();
        }
        GlObjects.bufferData(slot.gpuAnchors, bytes, MemoryUtil.memAddress0(anchorStaging), GL15.GL_STATIC_DRAW);
        slot.gpuAnchorModel = slot.model;
    }

    /**
     * Draw time, before the catchlights: applies every readback whose frame has finished on the GPU (never waits) to
     * its slot's reference mesh, if the slot still draws that model.
     */
    static void collect() {
        for (var i = 0; i < RING; i++) {
            if (FENCES[i] == 0L) {
                continue;
            }
            var status = GL32.glClientWaitSync(FENCES[i], 0, 0L);
            if (status == GL32.GL_TIMEOUT_EXPIRED || status == GL32.GL_WAIT_FAILED) {
                continue;
            }
            GL32.glDeleteSync(FENCES[i]);
            FENCES[i] = 0L;
            apply(i);
        }
    }

    private static void apply(int region) {
        var requests = REQUESTS[region];
        if (requests.isEmpty()) {
            return;
        }
        if (staging == null) {
            staging = MemoryUtil.memAlloc(REGION).order(ByteOrder.nativeOrder());
        }
        GlObjects.getBufferSubData(readback, (long)region * REGION, USED[region], MemoryUtil.memAddress0(staging));
        for (var r : requests) {
            var cpu = r.slot.cpu;
            if (cpu == null || r.slot.model != r.model || r.slot.gpuPage == null) {
                continue; // another model (level) or path since: stale
            }
            if (r.vertices < 0) {
                for (var k = 0; k < 6; k++) {
                    cpu.box[(k % 3) * 2 + k / 3] = YsmGpuSkin.decodeBound(staging.getInt(r.at + 4 * k));
                }
                cpu.boxFrame.identity(); // model space; SelfShadow and the AA rectangle fit its corners
                cpu.boxValid = cpu.box[1] > cpu.box[0];
            } else if ((long)(r.first + r.vertices) * STRIDE <= (long)cpu.count * STRIDE) {
                MemoryUtil.memCopy(MemoryUtil.memAddress0(staging) + r.at,
                    MemoryUtil.memAddress0(cpu.data) + (long)r.first * STRIDE, (long)r.vertices * STRIDE);
            }
        }
        requests.clear();
        USED[region] = 0;
    }

    /**
     * Draw time, after the catchlights of this frame: queues this frame's AABB and iris-run vertices of a FULL
     * GPU-skinned character ({@code irisRuns}: {first quad, quads, ...}, may be null) for a later {@link #collect}.
     */
    static void request(Captured c, int @org.jetbrains.annotations.Nullable [] irisRuns) {
        var slot = c.slot;
        if (slot.gpuPage == null || slot.cpu == null) {
            return;
        }
        var region = region();
        if (region < 0) {
            return;
        }
        if (slot.gpuBounds != 0 && USED[region] + BOUNDS_BYTES <= REGION) {
            GlObjects.copyBuffer(slot.gpuBounds, slot.gpuBoundsOffset, readback, (long)region * REGION + USED[region],
                BOUNDS_BYTES);
            REQUESTS[region].add(new Request(slot, slot.model, 0, -1, USED[region]));
            USED[region] += BOUNDS_BYTES;
        }
        if (irisRuns == null) {
            return;
        }
        for (var i = 0; i + 1 < irisRuns.length; i += 2) {
            var first = irisRuns[i] * 4;
            var vertices = irisRuns[i + 1] * 4;
            var bytes = vertices * STRIDE;
            if (USED[region] + bytes > REGION) {
                return;
            }
            GlObjects.copyBuffer(slot.gpuPage.buffer, (long)(slot.gpuBase + first) * STRIDE, readback,
                (long)region * REGION + USED[region], bytes);
            REQUESTS[region].add(new Request(slot, slot.model, first, vertices, USED[region]));
            USED[region] += bytes;
        }
    }

    /** This frame's readback region (its previous use collected or dropped), -1 when it is still in flight. */
    private static int region() {
        var frame = NprLod.frame;
        var i = (int)(frame % RING);
        if (REGION_FRAME[i] != frame) {
            if (FENCES[i] != 0L) {
                return -1; // RING frames old and not back yet: skip this frame's readback, never wait
            }
            REQUESTS[i].clear();
            USED[i] = 0;
            REGION_FRAME[i] = frame;
        }
        if (readback == 0) {
            readback = GlObjects.buffer();
            GlObjects.bufferData(readback, (long)RING * REGION, 0L, GL15.GL_STREAM_READ);
        }
        return i;
    }

    /** End of the frame's draws: one fence behind this frame's readback copies. */
    static void fence() {
        var i = (int)(NprLod.frame % RING);
        if (REGION_FRAME[i] == NprLod.frame && !REQUESTS[i].isEmpty() && FENCES[i] == 0L) {
            FENCES[i] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        }
    }
}
