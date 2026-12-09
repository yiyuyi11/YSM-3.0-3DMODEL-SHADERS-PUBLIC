package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.accessor.ReservedVertexRange;
import com.elfmcys.ysm.accessor.VertexBufferAccessor;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Direct vertex output into 1.21's BufferBuilder, the consumer Sodium and Embeddium hand out unwrapped (their
 * VertexBufferWriter is a mixin on this class), so this one seam covers all three.
 *
 * <p>
 * The builder's vertexPointer is the host's pending last vertex: vanilla ends it when the next vertex begins or the
 * mesh is built, and Iris' polygon tracker (an endLastVertex HEAD hook) then records {@code vertexPointer - buffer
 * pointer} and later writes tangents through it. The pointer therefore stays on a real vertex: a pending host vertex
 * keeps its identity across a resize here, and a builder holding only YSM output points at its last vertex, as Sodium's
 * push leaves it. -1 there would send Iris' writes to address -1 + offset.
 */
@Mixin(BufferBuilder.class)
public abstract class BufferBuilderMixin implements VertexBufferAccessor {
    @Shadow @Final private ByteBufferBuilder buffer;
    @Shadow @Final private VertexFormat format;
    @Shadow @Final private int vertexSize;
    @Shadow private int vertices;
    @Shadow private long vertexPointer;
    @Shadow private boolean building;
    @Shadow private int elementsToFill;
    @Unique private int ysm$reservedBytes;

    @Unique
    @Override
    public boolean ysm$ok() {
        return building && elementsToFill == 0;
    }

    @Unique
    @Override
    public VertexFormat ysm$vertexFormat() {
        return format;
    }

    @Unique
    @Override
    public ReservedVertexRange ysm$reserve(int vertexCount) {
        if (vertexCount < 0)
            throw new IllegalArgumentException("Negative vertex count");
        if (!ysm$ok())
            throw new IllegalStateException("Previous vertex is unfinished");
        var requiredBytes = Math.multiplyExact(vertexCount, vertexSize);
        var storage = (ByteBufferBuilderAccessor)(Object)buffer;
        int offset = storage.ysm$writeOffset();
        long pending = vertexPointer == -1L ? -1L : vertexPointer - storage.ysm$pointer();
        storage.ysm$ensureCapacity(Math.addExact(offset, requiredBytes));
        long pointer = storage.ysm$pointer();
        if (pending != -1L) {
            vertexPointer = pointer + pending;
        }
        ysm$reservedBytes = requiredBytes;
        return new ReservedVertexRange(pointer + offset, requiredBytes, buffer);
    }

    @Unique
    @Override
    public void ysm$advance(int vertexCount) {
        int bytes = Math.multiplyExact(vertexCount, vertexSize);
        if (bytes < 0 || bytes > ysm$reservedBytes)
            throw new IllegalArgumentException("Advance exceeds reservation");
        ysm$reservedBytes = 0;
        if (bytes == 0) {
            return;
        }
        int count = Math.addExact(vertices, vertexCount);
        long start = buffer.reserve(bytes);
        vertices = count;
        if (vertexPointer == -1L) {
            vertexPointer = start + bytes - vertexSize;
        }
    }
}
