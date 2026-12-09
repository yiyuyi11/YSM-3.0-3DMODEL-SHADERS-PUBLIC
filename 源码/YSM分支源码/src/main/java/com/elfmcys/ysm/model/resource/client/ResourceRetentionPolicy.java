package com.elfmcys.ysm.model.resource.client;

/** Shared idle-delay policy; each resource keeps independent activity and retirement state. */
public final class ResourceRetentionPolicy {
    public static final int DEFAULT_DELAY_TICKS = 10 * 20;
    /**
     * Ticks between letting go of an evicted render target or an unreferenced shared model texture and closing it on the
     * render thread: per-frame users (endfield_npr captures, a frame's draw) have let go by then, and an acquisition in
     * the meantime revives it instead of loading it again.
     */
    public static final int RELEASE_DELAY_TICKS = 5 * 20;

    private ResourceRetentionPolicy() {}
}
