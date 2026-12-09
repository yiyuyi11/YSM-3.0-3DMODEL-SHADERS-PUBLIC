package com.ysmnpr.endfield;

import it.unimi.dsi.fastutil.ints.IntArrayList;

/**
 * A GL texture of a model package, without a CPU copy (vanilla's DynamicTexture keeps its NativeImage until closed):
 * the name and the GPU bytes of what was uploaded. {@link #close} does not delete the name: it goes to a queue that
 * {@link #endFrame} empties one frame later on the render thread, so no draw of the frame that dropped the texture
 * meets a deleted name, or one GL already handed out again. Render thread only.
 */
final class GlTexture {
    /** Names closed during this frame. */
    private static final IntArrayList CLOSED = new IntArrayList();
    /** Names closed during the previous frame: deleted at the end of this one. */
    private static final IntArrayList DUE = new IntArrayList();

    final int id;
    /** GPU memory of the uploaded levels. */
    final long bytes;
    private boolean closed;

    GlTexture(int id, long bytes) {
        this.id = id;
        this.bytes = bytes;
    }

    /** Hands the name to the delete queue (once). */
    void close() {
        if (!closed) {
            closed = true;
            CLOSED.add(id);
        }
    }

    /** End of every frame (NprRenderer.renderAll): deletes the names closed during the frame before this one. */
    static void endFrame() {
        deleteDue();
        DUE.addAll(CLOSED);
        CLOSED.clear();
    }

    /** Deletes every queued name now: leaving a world, when no draw of its packages can follow. */
    static void deleteQueued() {
        deleteDue();
        DUE.addAll(CLOSED);
        CLOSED.clear();
        deleteDue();
    }

    private static void deleteDue() {
        for (var i = 0; i < DUE.size(); i++) {
            GlObjects.deleteTexture(DUE.getInt(i)); // also clears GlStateManager's cached binding of it
        }
        DUE.clear();
    }
}
