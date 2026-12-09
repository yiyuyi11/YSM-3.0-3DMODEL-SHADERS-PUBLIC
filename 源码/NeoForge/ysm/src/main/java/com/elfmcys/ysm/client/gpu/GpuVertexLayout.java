package com.elfmcys.ysm.client.gpu;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import java.util.IdentityHashMap;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * Byte layout of a host vertex format as the GPU skin's stage B writes it (uniform uLayout): the stride and the offsets
 * of the attributes the CPU vertex writers fill, -1 for absent ones; an entity format ({@link #of}) or a silhouette
 * format ({@link #silhouette}). Offsets come from the host format's element order, so Iris/Oculus variants (54, 55, 56
 * bytes, AR padding) are exact by construction.
 */
public final class GpuVertexLayout {
    public static final int POSITION = 0;
    public static final int COLOR = 1;
    public static final int UV0 = 2;
    public static final int UV1 = 3;
    public static final int UV2 = 4;
    public static final int NORMAL = 5;
    public static final int ENTITY = 6;
    public static final int MID_UV = 7;
    public static final int TANGENT = 8;
    private static final String[] NAMES =
        {"Position", "Color", "UV0", "UV1", "UV2", "Normal", "iris_Entity", "mc_midTexCoord", "at_tangent"};
    /** Byte sizes the stage B writer emits per attribute. */
    private static final int[] SIZES = {12, 4, 8, 4, 4, 3, 6, 8, 4};
    /** Largest stride gpuskin_quads.comp handles. */
    static final int MAX_STRIDE = 64;
    private static final Map<VertexFormat, GpuVertexLayout> CACHE = new IdentityHashMap<>();

    public static final GpuVertexLayout NEW_ENTITY = of(DefaultVertexFormat.NEW_ENTITY);

    private final VertexFormat format;
    private final int stride;
    /** stride, then the offset of each attribute (POSITION..TANGENT). */
    private final int[] uniform = new int[10];
    /** Whether the format has every attribute the vanilla entity format has (Position to Normal). */
    private final boolean entity;

    private GpuVertexLayout(VertexFormat format, int stride, int[] offsets, boolean entity) {
        this.format = format;
        this.stride = stride;
        this.entity = entity;
        uniform[0] = stride;
        System.arraycopy(offsets, 0, uniform, 1, offsets.length);
    }

    /**
     * @return the layout of format, or null when it lacks an attribute the vanilla entity format has, or carries a
     *     known attribute with another size (the CPU path handles such formats)
     */
    @Nullable
    public static GpuVertexLayout of(VertexFormat format) {
        var layout = layout(format);
        return layout != null && layout.entity ? layout : null;
    }

    /**
     * For skins drawn only as a silhouette, such as a glowing entity's in an entity outline type (POSITION_COLOR_TEX):
     * stage B writes just the attributes the format has.
     *
     * @return the layout of format, or null when it lacks Position or carries a known attribute with another size;
     *     for an entity format the same layout as {@link #of}
     */
    @Nullable
    public static GpuVertexLayout silhouette(VertexFormat format) {
        return layout(format);
    }

    @Nullable
    private static synchronized GpuVertexLayout layout(VertexFormat format) {
        if (CACHE.containsKey(format)) {
            return CACHE.get(format);
        }
        var layout = build(format);
        CACHE.put(format, layout);
        return layout;
    }

    @Nullable
    private static GpuVertexLayout build(VertexFormat format) {
        var offsets = new int[NAMES.length];
        java.util.Arrays.fill(offsets, -1);
        var names = format.getElementAttributeNames();
        var elements = format.getElements();
        int stride = format.getVertexSize();
        for (int i = 0; i < elements.size(); i++) {
            VertexFormatElement element = elements.get(i);
            int offset = format.getOffset(element);
            // Older Iris entity formats name the entity id mc_Entity.
            var name = "mc_Entity".equals(names.get(i)) ? "iris_Entity" : names.get(i);
            for (int k = 0; k < NAMES.length; k++) {
                if (NAMES[k].equals(name)) {
                    if (element.byteSize() != SIZES[k]) {
                        return null;
                    }
                    // Stage B writes the normal as one word whose high byte is zero, like the CPU writers.
                    int nextOffset = i + 1 == elements.size() ? stride : format.getOffset(elements.get(i + 1));
                    if (k == NORMAL && nextOffset - offset < Integer.BYTES) {
                        return null;
                    }
                    offsets[k] = offset;
                }
            }
        }
        // Stage B assembles a quad's four vertices in 64 words.
        if (stride <= 0 || stride > MAX_STRIDE || offsets[POSITION] < 0) {
            return null;
        }
        var entity = true;
        for (int k = COLOR; k <= NORMAL; k++) {
            entity &= offsets[k] >= 0;
        }
        return new GpuVertexLayout(format, stride, offsets, entity);
    }

    public VertexFormat format() {
        return format;
    }

    public int stride() {
        return stride;
    }

    /** @return byte offset of the attribute, -1 when absent */
    public int offset(int attribute) {
        return uniform[1 + attribute];
    }

    public boolean hasIrisAttributes() {
        return offset(ENTITY) >= 0 || offset(MID_UV) >= 0 || offset(TANGENT) >= 0;
    }

    /** @return the uLayout uniform: stride, then the nine offsets; do not modify */
    int[] uniform() {
        return uniform;
    }
}
