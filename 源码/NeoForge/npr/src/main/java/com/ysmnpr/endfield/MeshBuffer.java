package com.ysmnpr.endfield;

import com.elfmcys.ysm.accessor.ReservedVertexRange;
import com.elfmcys.ysm.accessor.VertexBufferAccessor;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.nio.ByteBuffer;
import net.minecraft.util.Mth;
import org.lwjgl.system.MemoryUtil;

/**
 * The consumer YSM's {@code NativeRenderer.render} writes one character into. It implements YSM's
 * {@link VertexBufferAccessor} with the NEW_ENTITY layout, so YSM takes its <em>direct</em> path:
 * {@code probeVertexConsumer} sees the accessor (VertexFormatType.VANILLA), {@code ysm$reserve} hands the native
 * skinning the address of a slice of {@link #target} (a direct buffer), the native library writes the finished vertices
 * straight into it and
 * {@code ysm$advance} commits them. The target is the character's copy inside a persistently mapped
 * {@link GpuArena} page (zero copy) or the arena's staging buffer (one glBufferSubData afterwards). The
 * {@link VertexConsumer} methods only serve YSM's fallback path (UseCompatibilityRenderer=true) and write the same
 * bytes. One instance serves every capture (writes are synchronous). Render thread only.
 */
final class MeshBuffer implements VertexConsumer, VertexBufferAccessor {
    static final VertexFormat FORMAT = DefaultVertexFormat.NEW_ENTITY;
    private static final int STRIDE = GpuArena.STRIDE;

    private ByteBuffer target;
    private int capacity; // vertices
    int count;
    /** A write did not fit into the target; the capture must be discarded. */
    boolean overflow;

    /** Starts a capture into {@code buffer} (position 0, at least {@code vertices * STRIDE} bytes). */
    void begin(ByteBuffer buffer, int vertices) {
        target = buffer;
        capacity = vertices;
        count = 0;
        overflow = false;
    }

    // ---- YSM direct output -------------------------------------------------------------------------------------

    @Override
    public boolean ysm$ok() {
        return target != null;
    }

    @Override
    public VertexFormat ysm$vertexFormat() {
        return FORMAT;
    }

    @Override
    public ReservedVertexRange ysm$reserve(int maxVertexCount) {
        if (maxVertexCount < 0) {
            throw new IllegalArgumentException("Negative vertex count");
        }
        var base = MemoryUtil.memAddress0(target);
        if (count + maxVertexCount > capacity) {
            // the cell was sized from the published vertex count, so this is a contract change in YSM: offer no
            // room, so the native write is rejected and the capture dropped (YSM then draws the character itself
            // next frame)
            overflow = true;
            count = 0;
            return new ReservedVertexRange(base, 0, target);
        }
        return new ReservedVertexRange(base + (long)count * STRIDE, maxVertexCount * STRIDE, target);
    }

    @Override
    public void ysm$advance(int actualVertexCount) {
        if (!overflow) {
            count += actualVertexCount;
        }
    }

    // ---- fallback output (YSM's FallbackVertexWriter uses the bulk vertex call) -------------------------------

    @Override
    public void addVertex(float x, float y, float z, int argb, float u, float v, int overlay,
        int light, float nx, float ny, float nz) {
        int abgr = (argb & 0xff00ff00) | ((argb & 255) << 16) | ((argb >>> 16) & 255);
        put(x, y, z, abgr, u, v, overlay, light, nx, ny, nz);
    }

    private void put(float px, float py, float pz, int abgr, float pu, float pv, int ov, int lt, float qx, float qy,
        float qz) {
        if (overflow || count >= capacity) {
            overflow = true;
            return;
        }
        var data = target;
        var o = count * STRIDE;
        data.putFloat(o, px).putFloat(o + 4, py).putFloat(o + 8, pz).putInt(o + 12, abgr);
        data.putFloat(o + 16, pu).putFloat(o + 20, pv).putInt(o + 24, ov).putInt(o + 28, lt);
        data.put(o + 32, normalByte(qx)).put(o + 33, normalByte(qy)).put(o + 34, normalByte(qz)).put(o + 35, (byte)0);
        count++;
    }

    private static byte normalByte(float n) { // as BufferVertexConsumer.normalIntValue
        return (byte)((int)(Mth.clamp(n, -1f, 1f) * 127f) & 0xFF);
    }

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        put(x, y, z, -1, 0, 0, 0, 0, 0, 0, 0);
        return this;
    }

    private int offset() {
        if (count == 0) throw new IllegalStateException("Missing NPR vertex");
        return (count - 1) * STRIDE;
    }

    @Override public VertexConsumer setColor(int r, int g, int b, int a) {
        if (!overflow) target.putInt(offset() + 12, a << 24 | b << 16 | g << 8 | r);
        return this;
    }

    @Override public VertexConsumer setUv(float u, float v) {
        if (!overflow) target.putFloat(offset() + 16, u).putFloat(offset() + 20, v);
        return this;
    }

    @Override public VertexConsumer setUv1(int u, int v) {
        if (!overflow) target.putInt(offset() + 24, v << 16 | u & 65535);
        return this;
    }

    @Override public VertexConsumer setUv2(int u, int v) {
        if (!overflow) target.putInt(offset() + 28, v << 16 | u & 65535);
        return this;
    }

    @Override public VertexConsumer setNormal(float x, float y, float z) {
        if (!overflow) target.put(offset() + 32, normalByte(x)).put(offset() + 33, normalByte(y)).put(offset() + 34, normalByte(z));
        return this;
    }
}
