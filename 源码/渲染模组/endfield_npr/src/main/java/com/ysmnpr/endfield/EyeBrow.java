package com.ysmnpr.endfield;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.renderer.ShaderInstance;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL32;

/**
 * The eye terms of HGRP/CharacterNPR_Eye and the brows through the bangs (npr_eyebrow.glsl), from the package's
 * per-material params and maps (ModelPackageData materials, ~/ysm/handoff/npr-materials-schema.md):
 * <ul>
 * <li>Iris: the Eye-shader material (params with {@code _EyeHighLightColor}) on the profile's iris rectangle gives
 * {@code _ParallaxScale}, {@code _EyeHighLight}, {@code _EyeHighLightColor}, {@code _EyeScatteringColor} and
 * {@code _BaseColor.a} (IrisParams/IrisHighlight/IrisScatter); its {@code baseAlpha} map is read by the shader. The
 * Eye-shader material rectangles clear of the face rectangle, the brows excepted (the irises), are EYE class in the
 * shader whatever the class map says (EyeRect0/1, npr_eyebrow.glsl nprEyeRectAt). The brows ({@code eyebrow_*} /
 * {@code brow_*} materials, or a Unity source named {@code *_brow_*}) use face_01's texture but have an atlas region of
 * their own (YSM CONVERTED_CACHE pelica.m7.face1): an Eye-shader table entry, so EYE class there too.</li>
 * <li>Irises through the bangs: a hair material with a {@code browMask} map and {@code _DrawUnderBrow} = 1 makes the
 * body pass mark its texels with mask.r &lt; {@code _HairBrowMaskThreshold} as "masked hair" in the receiver; then
 * {@link #reveal} redraws the quads of the Eye-shader materials but the brows pulled {@code browRevealDepth} blocks
 * toward the camera (LEQUAL, no depth write, colour only), keeping eye texels over masked hair. The brow material's
 * quads (and the lash geometry it draws) are not redrawn: they stay depth-tested against the bangs in the body pass
 * (the NeoForge 1.21.1 port's fix). The game instead clips the hair
 * where the brow/iris PreZ stencil is set (EndfieldCharacterPass.usf:472-477, Stages/Hair.ush:858); without a
 * stencil the receiver class stands in for it. Single-sample: the receiver is bound on Sampler8's unit for that pass
 * (the shader skips the face highlight map there); multisampled: sampler2DMS {@code BrowReceiverMS} on unit
 * {@link #MS_UNIT}, bound by hand around the pass.</li>
 * </ul>
 * A package without these materials keeps the previous look: no parallax, multipliers 1, no reveal.
 */
final class EyeBrow {
    /** Texture unit of BrowReceiverMS: after the json samplers (0-13), set by hand like npr_overlay's ReceiverMS. */
    static final int MS_UNIT = 14;
    private static final float[] NO_COLOR = {1f, 1f, 1f, 1f};
    private static final Map<ModelPackage, Data> CACHE = new WeakHashMap<>();
    /** Per shader instance, not GL program id: a reload's new program may reuse a deleted one's name. */
    private static final Map<ShaderInstance, Boolean> PROGRAMS = new WeakHashMap<>();
    private static int maxUnits = -1;

    private EyeBrow() {}

    /**
     * What a package contributes.
     *
     * @param iris IrisParams (x _ParallaxScale, y sat(_EyeHighLight), z _BaseColor.a, w 1) or null
     * @param highlight _EyeHighLightColor rgb
     * @param scatter _EyeScatteringColor rgb
     * @param browThreshold _HairBrowMaskThreshold of the hair with _DrawUnderBrow, or -1 (no reveal)
     * @param eyeRects atlas-uv rectangles of the Eye-shader materials but the brows (stable arrays: CpuMesh caches runs
     *        by identity)
     * @param irisRects those clear of the face rectangle (the irises)
     */
    record Data(@Nullable float[] iris, float[] highlight, float[] scatter, float browThreshold, List<float[]> eyeRects,
        List<float[]> irisRects) {
    }

    static Data data(ModelPackage p) {
        return CACHE.computeIfAbsent(p, EyeBrow::derive);
    }

    private static Data derive(ModelPackage p) {
        float[] iris = null;
        var highlight = NO_COLOR;
        var scatter = NO_COLOR;
        var threshold = -1f;
        var eyeRects = new ArrayList<float[]>();
        var irisRects = new ArrayList<float[]>();
        String irisName = null;
        for (var e : p.materials().entrySet()) {
            var name = e.getKey();
            var m = e.getValue();
            var uv = p.materialUv(name);
            boolean brow = name.startsWith("eyebrow_") || name.startsWith("brow_")
                || (m.source() != null && m.source().contains("_brow_"));
            if (m.params().containsKey("_EyeHighLightColor")) { // HGRP/CharacterNPR_Eye: brows and irises
                if (uv != null && eyeRects.stream().noneMatch(r -> java.util.Arrays.equals(r, uv))) {
                    // Keep lash geometry depth-tested against the bangs in the body pass.
                    if (!brow) eyeRects.add(uv);
                    if ((p.faceUv == null || !overlaps(uv, p.faceUv)) && !brow) {
                        irisRects.add(uv);
                    }
                }
                var onIris = uv != null && p.irisUv != null && sameRect(uv, p.irisUv);
                if (onIris && (irisName == null || p.param(name, "_EyeHighLight", 0f) > 0.5f)) {
                    irisName = name;
                }
            }
            if (m.maps().containsKey("browMask") && p.param(name, "_DrawUnderBrow", 0f) > 0.5f && threshold < 0f) {
                threshold = p.param(name, "_HairBrowMaskThreshold", 0.5f);
            }
        }
        if (irisName != null) {
            iris = new float[] {p.param(irisName, "_ParallaxScale", 0f),
                Math.max(0f, Math.min(1f, p.param(irisName, "_EyeHighLight", 0f))),
                p.color(irisName, "_BaseColor", NO_COLOR)[3], 1f};
            highlight = p.color(irisName, "_EyeHighLightColor", NO_COLOR);
            scatter = p.color(irisName, "_EyeScatteringColor", NO_COLOR);
        }
        return new Data(iris, highlight, scatter, threshold, List.copyOf(eyeRects), List.copyOf(irisRects));
    }

    private static boolean sameRect(float[] a, float[] b) {
        for (var i = 0; i < 4; i++) {
            if (Math.abs(a[i] - b[i]) > 1e-5f) {
                return false;
            }
        }
        return true;
    }

    private static boolean overlaps(float[] a, float[] b) {
        return a[0] < b[0] + b[2] && b[0] < a[0] + a[2] && a[1] < b[1] + b[3] && b[1] < a[1] + a[3];
    }

    /** Whether a FULL character's group runs the reveal pass (and so needs the receiver target). */
    static boolean wantsReveal(CharacterCapture.Captured c) {
        if (!NprConfig.bool("browThroughHair") || c.slot.cpu == null) {
            return false;
        }
        var d = data(c.profile);
        return d.browThreshold >= 0f && !d.eyeRects.isEmpty();
    }

    /** Per-group uniforms (NprRenderer.setPackage, before apply): the body pass values, reveal pass off. */
    static void setPackage(ShaderInstance shader, ModelPackage p, boolean reduced) {
        var d = data(p);
        var iris = d.iris != null && NprConfig.bool("irisTerms") ? d.iris : null;
        if (iris != null) {
            shader.safeGetUniform("IrisParams").set(iris[0], iris[1], iris[2], 1f);
        } else {
            shader.safeGetUniform("IrisParams").set(0f, 0f, 1f, 0f);
        }
        shader.safeGetUniform("IrisHighlight").set(d.highlight[0], d.highlight[1], d.highlight[2]);
        shader.safeGetUniform("IrisScatter").set(d.scatter[0], d.scatter[1], d.scatter[2]);
        // the iris rectangles: EYE class whatever the class map says (two slots; the most any of the 24 models has)
        setRect(shader, "EyeRect0", d.irisRects.size() > 0 ? d.irisRects.get(0) : null);
        setRect(shader, "EyeRect1", d.irisRects.size() > 1 ? d.irisRects.get(1) : null);
        var mark = !reduced && d.browThreshold >= 0f && NprConfig.bool("browThroughHair");
        shader.safeGetUniform("BrowReveal").set(mark ? 1f : 0f, Math.max(d.browThreshold, 0f), 0f, 0f);
        shader.safeGetUniform("BrowRevealPull").set(0f);
    }

    private static void setRect(ShaderInstance shader, String name, @Nullable float[] r) {
        if (r != null) {
            shader.safeGetUniform(name).set(r[0], r[1], r[2], r[3]);
        } else {
            shader.safeGetUniform(name).set(0f, 0f, 0f, 0f);
        }
    }

    /**
     * After ShaderInstance.apply() (program bound): points BrowReceiverMS at {@link #MS_UNIT} once per program. Left at
     * its default 0 it would share Sampler0's unit with another sampler type, an error at every draw.
     */
    static void afterApply(ShaderInstance shader) {
        var id = shader.getId();
        if (PROGRAMS.containsKey(shader)) {
            return;
        }
        if (maxUnits < 0) {
            maxUnits = GL11.glGetInteger(GL20.GL_MAX_TEXTURE_IMAGE_UNITS);
            if (maxUnits <= MS_UNIT) {
                EndfieldNpr.LOG.warn("Endfield NPR: GL_MAX_TEXTURE_IMAGE_UNITS = {} (needs > {}); brows through the "
                    + "bangs off for antialiased characters", maxUnits, MS_UNIT);
            }
        }
        var location = GL20.glGetUniformLocation(id, "BrowReceiverMS");
        if (location >= 0 && maxUnits > MS_UNIT) {
            GL20.glUniform1i(location, MS_UNIT);
        }
        PROGRAMS.put(shader, location >= 0);
    }

    /**
     * The reveal pass of one FULL character, right after its body (the body program and group uniforms still set,
     * the receiver no longer attached). Draws the Eye-shader materials' quads with record {@code record}.
     *
     * @param receiver the receiver class texture the body wrote (ReceiverTarget or NprMsaa)
     * @param samples its sample count, 0 = single-sample
     */
    static void reveal(ShaderInstance body, CharacterCapture.Captured c, int record, int[] drawIndexLocs, int receiver,
        int samples) {
        if (samples > 0 && maxUnits <= MS_UNIT) {
            return;
        }
        var d = data(c.profile);
        var slot = c.slot;
        var runs = new ArrayList<int[]>(d.eyeRects.size());
        for (var rect : d.eyeRects) {
            var r = slot.cpu.cardRuns(rect);
            if (r.length > 0) {
                runs.add(r);
            }
        }
        if (runs.isEmpty()) {
            return;
        }
        // no apply(): it would re-bind every json sampler and undo the hand-bound ones (Sampler11's array, unit 14);
        // the body program is bound and its other uniforms are uploaded, so only these two change
        com.mojang.blaze3d.shaders.ProgramManager.glUseProgram(body.getId());
        upload(body, "BrowReveal", 0f, Math.max(d.browThreshold, 0f), 1f, samples);
        upload(body, "BrowRevealPull", Math.max(NprConfig.f("browRevealDepth"), 0f), 0f, 0f, 0f);
        var active = GlStateManager._getActiveTexture();
        var unit = MS_UNIT;
        var previous = 0;
        if (samples == 0) { // the receiver on Sampler8's unit (whatever json index ShaderInstance gave it)
            var location = GL20.glGetUniformLocation(body.getId(), "Sampler8");
            unit = location >= 0 ? GL20.glGetUniformi(body.getId(), location) : -1;
            if (unit < 0) {
                upload(body, "BrowReveal", 1f, Math.max(d.browThreshold, 0f), 0f, 0f);
                upload(body, "BrowRevealPull", 0f, 0f, 0f, 0f);
                return;
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit);
            previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            GlStateManager._bindTexture(receiver);
        } else {
            GlStateManager._activeTexture(GL13.GL_TEXTURE0 + MS_UNIT);
            previous = GL11.glGetInteger(GL32.GL_TEXTURE_BINDING_2D_MULTISAMPLE);
            GL11.glBindTexture(GL32.GL_TEXTURE_2D_MULTISAMPLE, receiver);
        }
        GlStateManager._activeTexture(active);
        RenderSystem.depthMask(false);
        slot.page().bindVao(0, drawIndexLocs);
        if (drawIndexLocs[0] > 5) {
            GL20.glVertexAttrib1f(drawIndexLocs[0], record);
        }
        var base = slot.baseVertex();
        for (var r : runs) {
            for (var i = 0; i < r.length; i += 2) {
                GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, r[i + 1] * 6, GL11.GL_UNSIGNED_INT, r[i] * 6L * 4L,
                    base);
            }
        }
        RenderSystem.depthMask(true);
        // the previous bindings and the body values back
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit);
        if (samples == 0) {
            GlStateManager._bindTexture(previous);
        } else {
            GL11.glBindTexture(GL32.GL_TEXTURE_2D_MULTISAMPLE, previous);
        }
        GlStateManager._activeTexture(active);
        upload(body, "BrowReveal", 1f, Math.max(d.browThreshold, 0f), 0f, 0f);
        upload(body, "BrowRevealPull", 0f, 0f, 0f, 0f);
    }

    /** Sets and uploads a float uniform of the bound program (a missing one is ShaderInstance's dummy: no-op). */
    private static void upload(ShaderInstance shader, String name, float x, float y, float z, float w) {
        if (shader.safeGetUniform(name) instanceof com.mojang.blaze3d.shaders.Uniform u) {
            if (u.getCount() == 1) {
                u.set(x);
            } else {
                u.set(x, y, z, w);
            }
            u.upload();
        }
    }
}
