package com.elfmcys.ysm.client.gpu;

import com.google.common.collect.ImmutableMap;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import org.junit.jupiter.api.Test;

import static com.elfmcys.ysm.client.gpu.GpuVertexLayout.COLOR;
import static com.elfmcys.ysm.client.gpu.GpuVertexLayout.ENTITY;
import static com.elfmcys.ysm.client.gpu.GpuVertexLayout.MID_UV;
import static com.elfmcys.ysm.client.gpu.GpuVertexLayout.NORMAL;
import static com.elfmcys.ysm.client.gpu.GpuVertexLayout.POSITION;
import static com.elfmcys.ysm.client.gpu.GpuVertexLayout.TANGENT;
import static com.elfmcys.ysm.client.gpu.GpuVertexLayout.UV0;
import static com.elfmcys.ysm.client.gpu.GpuVertexLayout.UV1;
import static com.elfmcys.ysm.client.gpu.GpuVertexLayout.UV2;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Contract ~/ysm/handoff/gpuskin.md §2 "Formats": offsets follow the host format's element order. */
final class GpuVertexLayoutTest {
    /** Iris's entity elements, as IrisVertexFormats declares them (usage UV keeps vanilla's index check happy). */
    private static final VertexFormatElement ENTITY_ELEMENT =
        new VertexFormatElement(11, VertexFormatElement.Type.USHORT, VertexFormatElement.Usage.UV, 3);
    private static final VertexFormatElement MID_UV_ELEMENT =
        new VertexFormatElement(12, VertexFormatElement.Type.FLOAT, VertexFormatElement.Usage.UV, 2);
    private static final VertexFormatElement TANGENT_ELEMENT =
        new VertexFormatElement(13, VertexFormatElement.Type.BYTE, VertexFormatElement.Usage.UV, 4);
    private static final VertexFormatElement PAD_SHORT =
        new VertexFormatElement(0, VertexFormatElement.Type.SHORT, VertexFormatElement.Usage.PADDING, 1);

    @Test
    void vanillaEntityFormat() {
        var layout = GpuVertexLayout.of(DefaultVertexFormat.NEW_ENTITY);
        assertNotNull(layout);
        assertSame(GpuVertexLayout.NEW_ENTITY, layout);
        assertSame(DefaultVertexFormat.NEW_ENTITY, layout.format());
        assertEquals(36, layout.stride());
        assertArrayEquals(new int[] {0, 12, 16, 24, 28, 32, -1, -1, -1}, offsets(layout));
        assertFalse(layout.hasIrisAttributes());
    }

    @Test
    void iris56() {
        var format = vanillaPlus().put("iris_Entity", ENTITY_ELEMENT).put("mc_midTexCoord", MID_UV_ELEMENT)
            .put("at_tangent", TANGENT_ELEMENT).put("Padding2", PAD_SHORT).build();
        var layout = layout(format, 56);
        assertArrayEquals(new int[] {0, 12, 16, 24, 28, 32, 36, 42, 50}, offsets(layout));
        assertTrue(layout.hasIrisAttributes());
    }

    @Test
    void iris56WithArPadding() {
        var format = vanillaPlus().put("iris_Entity", ENTITY_ELEMENT).put("Padding2", PAD_SHORT)
            .put("mc_midTexCoord", MID_UV_ELEMENT).put("at_tangent", TANGENT_ELEMENT).build();
        assertArrayEquals(new int[] {0, 12, 16, 24, 28, 32, 36, 44, 52}, offsets(layout(format, 56)));
    }

    @Test
    void iris54And55() {
        var iris54 = vanillaPlus().put("iris_Entity", ENTITY_ELEMENT).put("mc_midTexCoord", MID_UV_ELEMENT)
            .put("at_tangent", TANGENT_ELEMENT).build();
        assertArrayEquals(new int[] {0, 12, 16, 24, 28, 32, 36, 42, 50}, offsets(layout(iris54, 54)));
        var iris55 = vanillaPlus().put("iris_Entity", ENTITY_ELEMENT).put("mc_midTexCoord", MID_UV_ELEMENT)
            .put("at_tangent", TANGENT_ELEMENT).put("Padding2", DefaultVertexFormat.ELEMENT_PADDING).build();
        assertArrayEquals(new int[] {0, 12, 16, 24, 28, 32, 36, 42, 50}, offsets(layout(iris55, 55)));
    }

    @Test
    void legacyEntityName() {
        var format = vanillaPlus().put("mc_Entity", ENTITY_ELEMENT).put("mc_midTexCoord", MID_UV_ELEMENT)
            .put("at_tangent", TANGENT_ELEMENT).put("Padding2", PAD_SHORT).build();
        assertEquals(36, layout(format, 56).offset(ENTITY));
    }

    @Test
    void silhouetteFormats() {
        // The entity outline type's format: a glow silhouette, never a host entity format.
        var layout = GpuVertexLayout.silhouette(DefaultVertexFormat.POSITION_COLOR_TEX);
        assertNotNull(layout);
        assertSame(DefaultVertexFormat.POSITION_COLOR_TEX, layout.format());
        assertEquals(24, layout.stride());
        assertArrayEquals(new int[] {0, 12, 16, -1, -1, -1, -1, -1, -1}, offsets(layout));
        assertNull(GpuVertexLayout.of(DefaultVertexFormat.POSITION_COLOR_TEX));
        assertSame(GpuVertexLayout.NEW_ENTITY, GpuVertexLayout.silhouette(DefaultVertexFormat.NEW_ENTITY));
        // Nothing to place without a position.
        assertNull(GpuVertexLayout.silhouette(new VertexFormat(ImmutableMap.<String, VertexFormatElement>builder()
            .put("Color", DefaultVertexFormat.ELEMENT_COLOR).put("UV0", DefaultVertexFormat.ELEMENT_UV0).build())));
    }

    @Test
    void formatsTheCpuPathHandlesAreRejected() {
        // No normal: outline and GUI formats.
        assertNull(GpuVertexLayout.of(DefaultVertexFormat.POSITION_COLOR_TEX));
        assertNull(GpuVertexLayout.of(DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP));
        // A normal without the padding byte the writer zeroes.
        assertNull(GpuVertexLayout.of(new VertexFormat(ImmutableMap.<String, VertexFormatElement>builder()
            .put("Position", DefaultVertexFormat.ELEMENT_POSITION).put("Color", DefaultVertexFormat.ELEMENT_COLOR)
            .put("UV0", DefaultVertexFormat.ELEMENT_UV0).put("UV1", DefaultVertexFormat.ELEMENT_UV1)
            .put("UV2", DefaultVertexFormat.ELEMENT_UV2).put("Normal", DefaultVertexFormat.ELEMENT_NORMAL).build())));
        // A known attribute with another size: float colour.
        assertNull(GpuVertexLayout.of(new VertexFormat(ImmutableMap.<String, VertexFormatElement>builder()
            .put("Position", DefaultVertexFormat.ELEMENT_POSITION)
            .put("Color", new VertexFormatElement(0, VertexFormatElement.Type.FLOAT,
                VertexFormatElement.Usage.COLOR, 4))
            .put("UV0", DefaultVertexFormat.ELEMENT_UV0).put("UV1", DefaultVertexFormat.ELEMENT_UV1)
            .put("UV2", DefaultVertexFormat.ELEMENT_UV2).put("Normal", DefaultVertexFormat.ELEMENT_NORMAL)
            .put("Padding", DefaultVertexFormat.ELEMENT_PADDING).build())));
    }

    private static ImmutableMap.Builder<String, VertexFormatElement> vanillaPlus() {
        return ImmutableMap.<String, VertexFormatElement>builder().putAll(DefaultVertexFormat.NEW_ENTITY
            .getElementMapping());
    }

    private static GpuVertexLayout layout(ImmutableMap<String, VertexFormatElement> elements, int stride) {
        var format = new VertexFormat(elements);
        assertEquals(stride, format.getVertexSize());
        var layout = GpuVertexLayout.of(format);
        assertNotNull(layout);
        assertSame(format, layout.format());
        assertEquals(stride, layout.stride());
        return layout;
    }

    private static int[] offsets(GpuVertexLayout layout) {
        return new int[] {layout.offset(POSITION), layout.offset(COLOR), layout.offset(UV0), layout.offset(UV1),
            layout.offset(UV2), layout.offset(NORMAL), layout.offset(ENTITY), layout.offset(MID_UV),
            layout.offset(TANGENT)};
    }
}
