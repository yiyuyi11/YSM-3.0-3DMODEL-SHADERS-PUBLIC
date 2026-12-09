package com.elfmcys.ysm.client.gpu;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.natives.render.GpuSkinExport;
import com.elfmcys.ysm.natives.render.NativeBakedModel;
import com.elfmcys.ysm.natives.render.NativeModelState;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL41C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * GPU skinning (contract ~/ysm/handoff/gpuskin.md): stage A (gpuskin_vertices.comp) morphs, skins and pushes every
 * vertex out of the body into a scratch buffer; stage B (gpuskin_quads.comp) writes each quad's four vertices in the
 * host's vertex layout into a per-frame arena page. One skin per (publication, frame, space, layout, outer pose,
 * light, overlay, colour, entity id) is cached, so Iris' shadow and main pass, and endfield_npr, share it.
 *
 * <p>Execution: render thread only. Buffers written by a skin stay unchanged until the next frame starts.
 */
@Mod.EventBusSubscriber(value = Dist.CLIENT)
public final class GpuSkinner {
    /** Buffer target for uploads: vanilla tracks only the array and element bindings. */
    static final int UPLOAD_TARGET = GL31C.GL_COPY_WRITE_BUFFER;
    private static final int LOCAL_SIZE = 64;
    /** Shader storage blocks in binding order (contract §2); bindings are moved to the top of the range at link. */
    private static final String[] BLOCKS = {"Vertices", "MorphRanges", "MorphDeltas", "Clips", "Bones", "Visible",
        "MorphWeights", "Capsules", "Scratch", "Bounds", "Quads", "Groups", "Output"};
    private static final int B_VERTICES = 0;
    private static final int B_MORPH_RANGES = 1;
    private static final int B_MORPH_DELTAS = 2;
    private static final int B_CLIPS = 3;
    private static final int B_BONES = 4;
    private static final int B_VISIBLE = 5;
    private static final int B_MORPH_WEIGHTS = 6;
    private static final int B_CAPSULES = 7;
    private static final int B_SCRATCH = 8;
    private static final int B_BOUNDS = 9;
    private static final int B_QUADS = 10;
    private static final int B_GROUPS = 11;
    private static final int B_OUTPUT = 12;
    private static final long PAGE_BYTES = 64L << 20;
    private static final int UPLOAD_PAGE_BYTES = 4 << 20;
    /** Frames an arena page may stay unused before it is deleted. */
    private static final int PAGE_IDLE_FRAMES = 600;
    private static final int BOUNDS_BYTES = 32;

    private static long frame;
    @Nullable
    private static GpuSkinner instance;
    private static boolean initialised;
    @Nullable
    private static String failure;

    private final int vertexProgram;
    private final int quadProgram;
    private final int bindingBase;
    private final long maxBlockBytes;
    private final Uniforms a;
    private final Uniforms b;

    private final Map<NativeBakedModel, GpuSkinModel> models = new WeakHashMap<>();
    private final ReferenceQueue<NativeBakedModel> collected = new ReferenceQueue<>();
    private final List<ModelRef> modelRefs = new ArrayList<>();
    private final Map<NativeModelState, List<Entry>> skins = new WeakHashMap<>();
    /** Output pages per stride; upload pages rotate over three frames so the driver never waits on them. */
    private final Map<Integer, Arena> outputs = new HashMap<>();
    private final Arena[] uploads = {new Arena(GpuSkinExport.SECTION_ALIGNMENT, UPLOAD_PAGE_BYTES),
        new Arena(GpuSkinExport.SECTION_ALIGNMENT, UPLOAD_PAGE_BYTES),
        new Arena(GpuSkinExport.SECTION_ALIGNMENT, UPLOAD_PAGE_BYTES)};
    private int scratchBuffer;
    private long scratchBytes;
    @Nullable
    private ByteBuffer staging;
    private long arenaFrame = -1;
    private boolean barrierPending = true;
    private final int[] frameHeader = new int[GpuSkinExport.FRAME_HEADER_INTS];

    private GpuSkinner(int vertexProgram, int quadProgram, int bindingBase, long maxBlockBytes) {
        this.vertexProgram = vertexProgram;
        this.quadProgram = quadProgram;
        this.bindingBase = bindingBase;
        this.maxBlockBytes = maxBlockBytes;
        this.a = new Uniforms(vertexProgram);
        this.b = new Uniforms(quadProgram);
        for (var program : new int[] {vertexProgram, quadProgram}) {
            for (int i = 0; i < BLOCKS.length; i++) {
                var index = GL43C.glGetProgramResourceIndex(program, GL43C.GL_SHADER_STORAGE_BLOCK, BLOCKS[i]);
                if (index != GL31C.GL_INVALID_INDEX) {
                    GL43C.glShaderStorageBlockBinding(program, index, bindingBase + i);
                }
            }
        }
    }

    /** @return the skinner, initialising it on first use; null when this GL context cannot run it (see failure()) */
    @Nullable
    public static GpuSkinner get() {
        RenderSystem.assertOnRenderThread();
        if (!initialised) {
            initialised = true;
            try {
                instance = create();
            } catch (RuntimeException | IOException e) {
                failure = "GPU skinning setup failed: " + e.getMessage();
                YesSteveModel.LOGGER.warn(failure, e);
                instance = null;
            }
        }
        return instance;
    }

    /** @return why {@link #get} returned null, or null when it did not */
    @Nullable
    public static String failure() {
        return failure;
    }

    public static long frame() {
        return frame;
    }

    @SubscribeEvent
    public static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            frame++;
        }
    }

    @Nullable
    private static GpuSkinner create() throws IOException {
        var caps = GL.getCapabilities();
        if (!caps.OpenGL43) {
            failure = "OpenGL 4.3 (compute shaders) is not available";
            return null;
        }
        var maxBindings = GL11C.glGetInteger(GL43C.GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS);
        var maxComputeBlocks = GL11C.glGetInteger(GL43C.GL_MAX_COMPUTE_SHADER_STORAGE_BLOCKS);
        var alignment = GL11C.glGetInteger(GL43C.GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT);
        var maxBlock = GL32C.glGetInteger64(GL43C.GL_MAX_SHADER_STORAGE_BLOCK_SIZE);
        if (maxBindings < BLOCKS.length || maxComputeBlocks < 10 || alignment > GpuSkinExport.SECTION_ALIGNMENT
            || alignment <= 0) {
            failure = "shader storage limits too small (bindings " + maxBindings + ", compute blocks "
                + maxComputeBlocks + ", alignment " + alignment + ")";
            return null;
        }
        var vertex = compile("gpuskin_vertices.comp");
        var quad = compile("gpuskin_quads.comp");
        if (vertex == 0 || quad == 0) {
            GL20C.glDeleteProgram(vertex);
            GL20C.glDeleteProgram(quad);
            return null;
        }
        return new GpuSkinner(vertex, quad, maxBindings - BLOCKS.length, maxBlock <= 0 ? Long.MAX_VALUE : maxBlock);
    }

    private static int compile(String name) throws IOException {
        String source;
        try (InputStream in = GpuSkinner.class.getResourceAsStream("/assets/ysm/shaders/compute/" + name)) {
            if (in == null) {
                failure = "missing shader " + name;
                return 0;
            }
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        var shader = GL20C.glCreateShader(GL43C.GL_COMPUTE_SHADER);
        GL20C.glShaderSource(shader, source);
        GL20C.glCompileShader(shader);
        if (GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) == GL11C.GL_FALSE) {
            failure = "compiling " + name + ": " + GL20C.glGetShaderInfoLog(shader);
            YesSteveModel.LOGGER.warn("GPU skinning: {}", failure);
            GL20C.glDeleteShader(shader);
            return 0;
        }
        var program = GL20C.glCreateProgram();
        GL20C.glAttachShader(program, shader);
        GL20C.glLinkProgram(program);
        GL20C.glDetachShader(program, shader);
        GL20C.glDeleteShader(shader);
        if (GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) == GL11C.GL_FALSE) {
            failure = "linking " + name + ": " + GL20C.glGetProgramInfoLog(program);
            YesSteveModel.LOGGER.warn("GPU skinning: {}", failure);
            GL20C.glDeleteProgram(program);
            return 0;
        }
        return program;
    }

    /** @return the static data of a baked model, uploading it on first use; null when native rejects the model */
    @Nullable
    public GpuSkinModel model(NativeBakedModel model) {
        if (models.containsKey(model)) {
            return models.get(model);
        }
        var data = GpuSkinModel.build(model);
        models.put(model, data);
        if (data != null) {
            modelRefs.add(new ModelRef(model, data, collected));
        }
        return data;
    }

    /**
     * Skins the state's current publication, or returns this frame's skin of it with the same parameters.
     *
     * @param modelSpace true: bone pose · rest (the pose stack is not applied; pose only supplies the tangent
     *     handedness); false: pose.pose()/pose.normal() applied like the CPU writers
     * @param argb host tint in ARGB, as NativeRenderer.render takes it
     * @return null when the publication is invalid, native rejects the model or pose, or a buffer limit is exceeded
     */
    @Nullable
    public GpuSkin skin(NativeModelState state, GpuVertexLayout layout, boolean modelSpace, PoseStack.Pose pose,
        int light, int overlay, int argb, long irisEntityId) {
        RenderSystem.assertOnRenderThread();
        if (!state.isValid()) {
            return null;
        }
        var baked = state.getPublishedModel();
        if (baked == null) {
            return null;
        }
        beginArenas();
        var publication = state.getPublication();
        var entries = skins.computeIfAbsent(state, s -> new ArrayList<>(2));
        entries.removeIf(e -> e.frame != frame || e.publication != publication);
        var outer = modelSpace ? null : pose.pose();
        var orientation = orientation(pose.pose());
        for (var entry : entries) {
            if (entry.matches(layout, modelSpace, outer, orientation, light, overlay, argb, irisEntityId)) {
                return entry.skin;
            }
        }
        var data = model(baked);
        if (data == null) {
            return null;
        }
        var skin = dispatch(state, baked, data, layout, modelSpace, pose, orientation, light, overlay, argb,
            irisEntityId);
        if (skin != null) {
            entries.add(new Entry(publication, frame, layout, modelSpace, outer == null ? null : new Matrix4f(outer),
                orientation, light, overlay, argb, irisEntityId, skin));
        }
        return skin;
    }

    /**
     * @return the static rest-pose NEW_ENTITY quads of a model (buffer name; the data starts at byte 0), skinning them
     *     on first request; 0 on failure
     */
    public int bindPose(NativeBakedModel baked) {
        var data = model(baked);
        if (data == null) {
            return 0;
        }
        if (data.bindPoseBuffer == 0 && data.quadCount() > 0) {
            data.bindPoseBuffer = skinBindPose(data);
        }
        return data.bindPoseBuffer;
    }

    private static float orientation(Matrix4f pose) {
        return pose.determinant3x3() < 0 ? -1f : 1f;
    }

    private void beginArenas() {
        if (arenaFrame == frame) {
            return;
        }
        arenaFrame = frame;
        barrierPending = true;
        for (var arena : outputs.values()) {
            arena.reset(frame);
        }
        uploads[(int)(frame % uploads.length)].reset(frame);
        ModelRef ref;
        while ((ref = (ModelRef)collected.poll()) != null) {
            ref.data.delete();
            modelRefs.remove(ref);
        }
    }

    @Nullable
    private GpuSkin dispatch(NativeModelState state, NativeBakedModel baked, GpuSkinModel data,
        GpuVertexLayout layout, boolean modelSpace, PoseStack.Pose pose, float orientation, int light, int overlay,
        int argb, long irisEntityId) {
        if (!GpuSkinExport.frameLayout(state, frameHeader)) {
            return null;
        }
        var frameBytes = Integer.toUnsignedLong(frameHeader[GpuSkinExport.F_TOTAL_BYTES]);
        var boundsAt = align(frameBytes, GpuSkinExport.SECTION_ALIGNMENT);
        var uploadBytes = boundsAt + BOUNDS_BYTES;
        var stage = staging(uploadBytes);
        var address = MemoryUtil.memAddress(stage);
        if (!GpuSkinExport.frameWrite(state, light, abgr(argb), frameHeader, address, frameBytes)) {
            return null;
        }
        writeBoundsInit(stage, (int)boundsAt);
        var upload = uploads[(int)(frame % uploads.length)].allocate(uploadBytes, frame);
        GL15C.glBindBuffer(UPLOAD_TARGET, upload.buffer);
        GL15C.nglBufferSubData(UPLOAD_TARGET, upload.offset, uploadBytes, address);
        GL15C.glBindBuffer(UPLOAD_TARGET, 0);

        var frameData = new FrameBinding(upload.buffer, upload.offset, frameHeader.clone(), upload.offset + boundsAt);
        var outer = modelSpace ? new Matrix4f() : new Matrix4f(pose.pose());
        var outerNormal = modelSpace ? new Matrix3f() : new Matrix3f(pose.normal());
        var uniformScale = modelSpace || uniformScale(outer);
        var skin = run(data, baked, frameData, layout, modelSpace, outer, outerNormal,
            data.hasPbr() ? orientation : 1f, uniformScale, overlay, irisEntityId,
            new Matrix4f(pose.pose()));
        return skin;
    }

    @Nullable
    private GpuSkin run(GpuSkinModel data, NativeBakedModel baked, FrameBinding frameData, GpuVertexLayout layout,
        boolean modelSpace, Matrix4f outer, Matrix3f outerNormal, float orientation, boolean uniformScale,
        int overlay, long irisEntityId, Matrix4f poseAtSkin) {
        var vertexCount = data.vertexCount();
        var quadCount = data.quadCount();
        var stride = layout.stride();
        var outBytes = (long)quadCount * 4 * stride;
        var arena = outputs.computeIfAbsent(stride, s -> new Arena(lcm(s, 4), Math.min(PAGE_BYTES, maxBlockBytes)));
        arena.reset(frame);
        var out = arena.allocate(Math.max(outBytes, 4), frame);
        if (outBytes > maxBlockBytes || (long)vertexCount * 16 > maxBlockBytes || out.pageBytes > maxBlockBytes) {
            return null;
        }
        if (quadCount == 0 || vertexCount == 0) {
            return new GpuSkin(out.buffer, out.offset, layout, 0, data.ranges(), modelSpace, poseAtSkin, baked, data,
                frame, frameData.buffer, frameData.boundsOffset);
        }
        ensureScratch((long)vertexCount * 16);
        var previousProgram = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        if (barrierPending) {
            // Last frame's draws and copies read the pages and scratch this frame rewrites.
            GL42C.glMemoryBarrier(GL42C.GL_ALL_BARRIER_BITS);
            barrierPending = false;
        }
        var header = data.header;
        var fh = frameData.header;
        var staticBuffer = data.buffer;
        // Stage A
        bindRange(B_VERTICES, staticBuffer, header[GpuSkinExport.S_OFF_VERTICES],
            (long)vertexCount * GpuSkinExport.VERTEX_BYTES);
        bindSection(B_MORPH_RANGES, staticBuffer, header[GpuSkinExport.S_OFF_MORPH_RANGE],
            (long)(header[GpuSkinExport.S_MORPH_COUNT] > 0 ? vertexCount : 0) * GpuSkinExport.MORPH_RANGE_BYTES,
            header);
        bindSection(B_MORPH_DELTAS, staticBuffer, header[GpuSkinExport.S_OFF_MORPH_DELTAS],
            (long)header[GpuSkinExport.S_MORPH_DELTA_COUNT] * GpuSkinExport.MORPH_DELTA_BYTES, header);
        bindSection(B_CLIPS, staticBuffer, header[GpuSkinExport.S_OFF_CLIPS],
            (long)header[GpuSkinExport.S_CLIP_COUNT] * GpuSkinExport.CLIP_BYTES, header);
        bindFrame(frameData, B_BONES, fh[GpuSkinExport.F_OFF_BONES],
            (long)fh[GpuSkinExport.F_BONE_COUNT] * GpuSkinExport.BONE_BYTES, header);
        bindFrame(frameData, B_VISIBLE, fh[GpuSkinExport.F_OFF_VISIBLE], (long)fh[GpuSkinExport.F_VISIBLE_WORDS] * 4,
            header);
        bindFrame(frameData, B_MORPH_WEIGHTS, fh[GpuSkinExport.F_OFF_MORPH_WEIGHTS],
            (long)fh[GpuSkinExport.F_MORPH_COUNT] * 4, header);
        bindFrame(frameData, B_CAPSULES, fh[GpuSkinExport.F_OFF_CAPSULES],
            (long)fh[GpuSkinExport.F_CAPSULE_COUNT] * GpuSkinExport.CAPSULE_BYTES, header);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, bindingBase + B_SCRATCH, scratchBuffer);
        bindRange(B_BOUNDS, frameData.buffer, frameData.boundsOffset, BOUNDS_BYTES);
        a.matrices(outer, outerNormal);
        a.set1u(a.vertexCount, vertexCount);
        a.set1u(a.morphActive, fh[GpuSkinExport.F_MORPH_ACTIVE]);
        a.set1u(a.capsuleCount, fh[GpuSkinExport.F_CAPSULE_COUNT]);
        a.set1u(a.boundsBase, 0);
        a.set1u(a.outerUniformScale, uniformScale ? 1 : 0);
        GL20C.glUseProgram(vertexProgram);
        GL43C.glDispatchCompute(groups(vertexCount), 1, 1);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        // Stage B
        bindRange(B_QUADS, staticBuffer, header[GpuSkinExport.S_OFF_QUADS], (long)quadCount * GpuSkinExport.QUAD_BYTES);
        bindRange(B_GROUPS, staticBuffer, header[GpuSkinExport.S_OFF_GROUPS],
            (long)header[GpuSkinExport.S_GROUP_COUNT] * GpuSkinExport.GROUP_BYTES);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, bindingBase + B_OUTPUT, out.buffer);
        b.matrices(outer, outerNormal);
        b.set1f(b.outerOrientation, orientation);
        b.set1u(b.outerUniformScale, uniformScale ? 1 : 0);
        b.set1u(b.hasPbr, data.hasPbr() ? 1 : 0);
        b.set1u(b.quadFirst, 0);
        b.set1u(b.quadCount, quadCount);
        b.set1u(b.outBaseWord, Math.toIntExact(out.offset / 4));
        b.set1u(b.overlay, overlay);
        if (b.entityId >= 0) {
            GL41C.glProgramUniform2ui(quadProgram, b.entityId, (int)irisEntityId, (int)(irisEntityId >>> 32) & 0xFFFF);
        }
        if (b.layout >= 0) {
            GL41C.glProgramUniform1iv(quadProgram, b.layout, layout.uniform());
        }
        GL20C.glUseProgram(quadProgram);
        GL43C.glDispatchCompute(groups(quadCount), 1, 1);
        GL42C.glMemoryBarrier(GL42C.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT | GL42C.GL_ELEMENT_ARRAY_BARRIER_BIT
            | GL42C.GL_COMMAND_BARRIER_BIT | GL43C.GL_SHADER_STORAGE_BARRIER_BIT | GL42C.GL_BUFFER_UPDATE_BARRIER_BIT);
        GL20C.glUseProgram(previousProgram);
        return new GpuSkin(out.buffer, out.offset, layout, quadCount, data.ranges(), modelSpace, poseAtSkin, baked,
            data, frame, frameData.buffer, frameData.boundsOffset);
    }

    /** Skins the rest pose (identity bones, everything visible, no morphs or push-out) into a static buffer. */
    private int skinBindPose(GpuSkinModel data) {
        var boneCount = data.boneCount();
        var groupWords = (data.groupCount() + 31) / 32;
        var bonesBytes = align((long)Math.max(boneCount, 1) * GpuSkinExport.BONE_BYTES, GpuSkinExport.SECTION_ALIGNMENT);
        var visibleAt = bonesBytes;
        var boundsAt = align(visibleAt + (long)Math.max(groupWords, 1) * 4, GpuSkinExport.SECTION_ALIGNMENT);
        var total = boundsAt + BOUNDS_BYTES;
        var stage = staging(total);
        MemoryUtil.memSet(stage, 0);
        for (int bone = 0; bone < boneCount; bone++) {
            var at = bone * GpuSkinExport.BONE_BYTES;
            for (int row = 0; row < 3; row++) {
                stage.putFloat(at + row * 16 + row * 4, 1f);
                stage.putFloat(at + 48 + row * 16 + row * 4, 1f);
            }
            stage.putInt(at + 96, 0x00F000F0);
            stage.putInt(at + 100, -1);
            stage.putInt(at + 104, -1);
            stage.putInt(at + 108, GpuSkinExport.BONE_VISITED | GpuSkinExport.BONE_UNIFORM_SCALE
                | GpuSkinExport.BONE_RENDERED);
        }
        for (int word = 0; word < groupWords; word++) {
            stage.putInt((int)visibleAt + word * 4, -1);
        }
        writeBoundsInit(stage, (int)boundsAt);
        var buffer = GL15C.glGenBuffers();
        GL15C.glBindBuffer(UPLOAD_TARGET, buffer);
        GL15C.nglBufferData(UPLOAD_TARGET, total, MemoryUtil.memAddress(stage), GL15C.GL_STATIC_DRAW);
        GL15C.glBindBuffer(UPLOAD_TARGET, 0);
        var frameHeader = new int[GpuSkinExport.FRAME_HEADER_INTS];
        frameHeader[GpuSkinExport.F_TOTAL_BYTES] = (int)boundsAt;
        frameHeader[GpuSkinExport.F_BONE_COUNT] = boneCount;
        frameHeader[GpuSkinExport.F_VISIBLE_WORDS] = groupWords;
        frameHeader[GpuSkinExport.F_OFF_BONES] = 0;
        frameHeader[GpuSkinExport.F_OFF_VISIBLE] = (int)visibleAt;
        frameHeader[GpuSkinExport.F_OFF_MORPH_WEIGHTS] = (int)visibleAt;
        frameHeader[GpuSkinExport.F_OFF_CAPSULES] = (int)visibleAt;
        var frameData = new FrameBinding(buffer, 0, frameHeader, boundsAt);
        var skin = run(data, null, frameData, GpuVertexLayout.NEW_ENTITY, true, new Matrix4f(), new Matrix3f(), 1f,
            true, 0, 0, new Matrix4f());
        var result = 0;
        if (skin != null && skin.quadCount() > 0) {
            var bytes = (long)skin.quadCount() * 4 * GpuVertexLayout.NEW_ENTITY.stride();
            result = GL15C.glGenBuffers();
            GL15C.glBindBuffer(UPLOAD_TARGET, result);
            GL15C.nglBufferData(UPLOAD_TARGET, bytes, 0L, GL15C.GL_STATIC_DRAW);
            GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, skin.buffer());
            GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, UPLOAD_TARGET, skin.byteOffset(), 0, bytes);
            GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
            GL15C.glBindBuffer(UPLOAD_TARGET, 0);
        }
        GL15C.glDeleteBuffers(buffer);
        return result;
    }

    private void bindRange(int block, int buffer, long offset, long bytes) {
        GL30C.glBindBufferRange(GL43C.GL_SHADER_STORAGE_BUFFER, bindingBase + block, buffer, offset, bytes);
    }

    /** Binds a static section, or a non-empty stand-in the shader never reads when the section is empty. */
    private void bindSection(int block, int buffer, long offset, long bytes, int[] header) {
        if (bytes > 0) {
            bindRange(block, buffer, offset, bytes);
        } else {
            bindRange(block, buffer, header[GpuSkinExport.S_OFF_VERTICES], GpuSkinExport.SECTION_ALIGNMENT);
        }
    }

    private void bindFrame(FrameBinding frameData, int block, long offset, long bytes, int[] header) {
        if (bytes > 0) {
            bindRange(block, frameData.buffer, frameData.offset + offset, bytes);
        } else {
            bindRange(block, frameData.buffer, frameData.boundsOffset, BOUNDS_BYTES);
        }
    }

    private void ensureScratch(long bytes) {
        if (bytes <= scratchBytes) {
            return;
        }
        var size = Math.max(bytes, Math.min(scratchBytes * 2, maxBlockBytes));
        if (scratchBuffer == 0) {
            scratchBuffer = GL15C.glGenBuffers();
        }
        GL15C.glBindBuffer(UPLOAD_TARGET, scratchBuffer);
        GL15C.nglBufferData(UPLOAD_TARGET, size, 0L, GL15C.GL_DYNAMIC_COPY);
        GL15C.glBindBuffer(UPLOAD_TARGET, 0);
        scratchBytes = size;
    }

    private ByteBuffer staging(long bytes) {
        if (staging == null || staging.capacity() < bytes) {
            if (staging != null) {
                MemoryUtil.memFree(staging);
            }
            staging = MemoryUtil.memAlloc(Math.toIntExact(Math.max(bytes, 64 << 10)));
        }
        return staging;
    }

    private static void writeBoundsInit(ByteBuffer stage, int at) {
        for (int i = 0; i < 3; i++) {
            stage.putInt(at + i * 4, -1);
            stage.putInt(at + 12 + i * 4, 0);
        }
    }

    /** ARGB to the native byte order, as NativeRenderer.packColor. */
    static int abgr(int argb) {
        return ((argb >>> 16) & 0xFF) | (argb & 0xFF00) | ((argb & 0xFF) << 16) | (argb & 0xFF000000);
    }

    /** Native DetermineUniformScale on the matrix's linear part. */
    static boolean uniformScale(Matrix4f m) {
        float l0 = m.m00() * m.m00() + m.m01() * m.m01() + m.m02() * m.m02();
        float l1 = m.m10() * m.m10() + m.m11() * m.m11() + m.m12() * m.m12();
        float l2 = m.m20() * m.m20() + m.m21() * m.m21() + m.m22() * m.m22();
        float max = Math.max(l0, Math.max(l1, l2));
        if (!(max > 0f) || !Float.isFinite(max)) {
            return false;
        }
        float tolerance = max * 32f * Math.ulp(1f);
        if (Math.abs(l1 - l0) > tolerance || Math.abs(l2 - l0) > tolerance) {
            return false;
        }
        float d01 = m.m00() * m.m10() + m.m01() * m.m11() + m.m02() * m.m12();
        float d02 = m.m00() * m.m20() + m.m01() * m.m21() + m.m02() * m.m22();
        float d12 = m.m10() * m.m20() + m.m11() * m.m21() + m.m12() * m.m22();
        return Math.abs(d01) <= tolerance && Math.abs(d02) <= tolerance && Math.abs(d12) <= tolerance;
    }

    private static int groups(int count) {
        return (count + LOCAL_SIZE - 1) / LOCAL_SIZE;
    }

    private static long align(long value, long alignment) {
        return (value + alignment - 1) / alignment * alignment;
    }

    private static int lcm(int x, int y) {
        int a = x;
        int b = y;
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return x / a * y;
    }

    private record FrameBinding(int buffer, long offset, int[] header, long boundsOffset) {
    }

    private record Entry(long publication, long frame, GpuVertexLayout layout, boolean modelSpace,
        @Nullable Matrix4f outer, float orientation, int light, int overlay, int argb, long entityId, GpuSkin skin) {
        boolean matches(GpuVertexLayout layout, boolean modelSpace, @Nullable Matrix4f outer, float orientation,
            int light, int overlay, int argb, long entityId) {
            return this.layout == layout && this.modelSpace == modelSpace && this.orientation == orientation
                && this.light == light && this.overlay == overlay && this.argb == argb && this.entityId == entityId
                && (outer == null ? this.outer == null : this.outer != null && this.outer.equals(outer));
        }
    }

    private static final class ModelRef extends WeakReference<NativeBakedModel> {
        final GpuSkinModel data;

        ModelRef(NativeBakedModel model, GpuSkinModel data, ReferenceQueue<NativeBakedModel> queue) {
            super(model, queue);
            this.data = data;
        }
    }

    /** Uniform locations of one program (contract §2); -1 for uniforms the program does not use. */
    private static final class Uniforms {
        final int program;
        final int outer;
        final int outerNormal;
        final int vertexCount;
        final int morphActive;
        final int capsuleCount;
        final int boundsBase;
        final int outerOrientation;
        final int outerUniformScale;
        final int hasPbr;
        final int quadFirst;
        final int quadCount;
        final int outBaseWord;
        final int overlay;
        final int entityId;
        final int layout;

        Uniforms(int program) {
            this.program = program;
            outer = GL20C.glGetUniformLocation(program, "uOuter");
            outerNormal = GL20C.glGetUniformLocation(program, "uOuterNormal");
            vertexCount = GL20C.glGetUniformLocation(program, "uVertexCount");
            morphActive = GL20C.glGetUniformLocation(program, "uMorphActive");
            capsuleCount = GL20C.glGetUniformLocation(program, "uCapsuleCount");
            boundsBase = GL20C.glGetUniformLocation(program, "uBoundsBase");
            outerOrientation = GL20C.glGetUniformLocation(program, "uOuterOrientation");
            outerUniformScale = GL20C.glGetUniformLocation(program, "uOuterUniformScale");
            hasPbr = GL20C.glGetUniformLocation(program, "uHasPbr");
            quadFirst = GL20C.glGetUniformLocation(program, "uQuadFirst");
            quadCount = GL20C.glGetUniformLocation(program, "uQuadCount");
            outBaseWord = GL20C.glGetUniformLocation(program, "uOutBaseWord");
            overlay = GL20C.glGetUniformLocation(program, "uOverlay");
            entityId = GL20C.glGetUniformLocation(program, "uEntityId");
            var layoutLocation = GL20C.glGetUniformLocation(program, "uLayout");
            layout = layoutLocation >= 0 ? layoutLocation : GL20C.glGetUniformLocation(program, "uLayout[0]");
        }

        void matrices(Matrix4f outer, Matrix3f outerNormal) {
            try (var stack = MemoryStack.stackPush()) {
                if (this.outer >= 0) {
                    GL41C.glProgramUniformMatrix4fv(program, this.outer, false, outer.get(stack.mallocFloat(16)));
                }
                if (this.outerNormal >= 0) {
                    GL41C.glProgramUniformMatrix3fv(program, this.outerNormal, false,
                        outerNormal.get(stack.mallocFloat(9)));
                }
            }
        }

        void set1u(int location, int value) {
            if (location >= 0) {
                GL41C.glProgramUniform1ui(program, location, value);
            }
        }

        void set1f(int location, float value) {
            if (location >= 0) {
                GL41C.glProgramUniform1f(program, location, value);
            }
        }
    }

    /** Bump-allocated GL buffer pages, reset every frame; idle pages are deleted. */
    private static final class Arena {
        final int alignment;
        final long pageBytes;
        final List<Page> pages = new ArrayList<>();
        long resetFrame = -1;

        Arena(int alignment, long pageBytes) {
            this.alignment = alignment;
            this.pageBytes = pageBytes;
        }

        void reset(long frame) {
            if (resetFrame == frame) {
                return;
            }
            resetFrame = frame;
            pages.removeIf(page -> {
                if (frame - page.usedFrame > PAGE_IDLE_FRAMES) {
                    // Vertex arrays naming the page must go before GL may reuse its name.
                    GpuDraw.releaseBuffer(page.buffer);
                    GL15C.glDeleteBuffers(page.buffer);
                    return true;
                }
                return false;
            });
            for (var page : pages) {
                page.top = 0;
            }
        }

        Allocation allocate(long bytes, long frame) {
            for (var page : pages) {
                var offset = align(page.top, alignment);
                if (offset + bytes <= page.bytes) {
                    page.top = offset + bytes;
                    page.usedFrame = frame;
                    return new Allocation(page.buffer, offset, page.bytes);
                }
            }
            var size = Math.max(pageBytes, align(bytes, alignment));
            var page = new Page(GL15C.glGenBuffers(), size);
            GL15C.glBindBuffer(UPLOAD_TARGET, page.buffer);
            GL15C.nglBufferData(UPLOAD_TARGET, size, 0L, GL15C.GL_DYNAMIC_COPY);
            GL15C.glBindBuffer(UPLOAD_TARGET, 0);
            pages.add(page);
            page.top = bytes;
            page.usedFrame = frame;
            return new Allocation(page.buffer, 0, size);
        }
    }

    private static final class Page {
        final int buffer;
        final long bytes;
        long top;
        long usedFrame;

        Page(int buffer, long bytes) {
            this.buffer = buffer;
            this.bytes = bytes;
        }
    }

    private record Allocation(int buffer, long offset, long pageBytes) {
    }
}
