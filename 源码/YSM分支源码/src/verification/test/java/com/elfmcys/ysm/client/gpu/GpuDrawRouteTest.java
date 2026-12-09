package com.elfmcys.ysm.client.gpu;

import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GpuDrawRouteTest {
    @Test
    void levelAndIrisShadowDrawsMayUseTheGpu() {
        assertNull(GpuSkinning.contextCpuReason(RenderContext.levelImmutable()));
        assertNull(GpuSkinning.contextCpuReason(new RenderContext(false, true, false, false, false, false, true)));
        assertNull(GpuSkinning.contextCpuReason(new RenderContext(true, true, false, false, false, false, true)));
    }

    @Test
    void guiFirstPersonAndOffScreenDrawsStayOnTheCpu() {
        // Inventory, paper doll, plain GUI (neither level nor shadow), first-person mods, off-screen renders.
        assertNotNull(GpuSkinning.contextCpuReason(new RenderContext(false, false, false, true, false, false, false)));
        assertNotNull(GpuSkinning.contextCpuReason(new RenderContext(true, false, false, true, false, false, false)));
        assertNotNull(GpuSkinning.contextCpuReason(new RenderContext(false, false, false, false, true, false, false)));
        assertNotNull(GpuSkinning.contextCpuReason(new RenderContext(false, false, false, false, false, false, false)));
        assertNotNull(GpuSkinning.contextCpuReason(new RenderContext(false, false, true, false, false, false, false)));
        assertNotNull(GpuSkinning.contextCpuReason(new RenderContext(false, false, false, false, false, true, true)));
    }

    @Test
    void onlyIrisProgramsFoldThePoseIntoModelViewMat() {
        assertTrue(GpuDraw.foldsModelView("iris_ModelViewMat"));
        assertFalse(GpuDraw.foldsModelView("ModelViewMat"));
        assertFalse(GpuDraw.foldsModelView(null));
    }

    @Test
    void mirroringFollowsTheSignOfTheCombinedDeterminant() {
        var view = new Matrix4f().rotateY(0.7f).translate(1, 2, 3);
        var pose = new Matrix4f().rotateX(-1.2f).scale(0.9375f);
        assertFalse(GpuDraw.mirrored(view, pose));
        assertTrue(GpuDraw.mirrored(view, new Matrix4f(pose).scale(-1, 1, 1)));
        assertTrue(GpuDraw.mirrored(new Matrix4f(view).scale(1, 1, -1), pose));
        assertFalse(GpuDraw.mirrored(new Matrix4f(view).scale(1, 1, -1), new Matrix4f(pose).scale(-1, 1, 1)));
    }

    @Test
    void aGlowShaderReadsTheSkinWhenItsFormatBeginsTheSkinsFormat() {
        // rendertype_outline over a NEW_ENTITY skin or its own silhouette layout: the team colour replaces attribute 1.
        assertEquals(1, GpuDraw.colorAttribute(DefaultVertexFormat.POSITION_COLOR_TEX, DefaultVertexFormat.NEW_ENTITY));
        assertEquals(1,
            GpuDraw.colorAttribute(DefaultVertexFormat.POSITION_COLOR_TEX, DefaultVertexFormat.POSITION_COLOR_TEX));
        // Another element order, a shader without colour, a shader reading more than the skin has.
        assertEquals(-1,
            GpuDraw.colorAttribute(DefaultVertexFormat.POSITION_TEX_COLOR, DefaultVertexFormat.NEW_ENTITY));
        assertEquals(-1, GpuDraw.colorAttribute(DefaultVertexFormat.POSITION_TEX, DefaultVertexFormat.NEW_ENTITY));
        assertEquals(-1,
            GpuDraw.colorAttribute(DefaultVertexFormat.NEW_ENTITY, DefaultVertexFormat.POSITION_COLOR_TEX));
    }
}
