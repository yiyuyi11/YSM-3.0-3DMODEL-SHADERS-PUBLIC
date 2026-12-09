package com.elfmcys.ysm.compatibility;

public final class AbiVersion {
    /**
     * Baked geometry cache layout (native baked_serializer); 0.1.6: spring joints carry their cloth group; 0.1.7: and
     * their cloth layer and outward direction, and the springs their baked cloth pairs; 0.1.8: and their air drag share
     * and body carry; 0.1.9: links may end between two joints' tails (cloth island lateral links); 0.1.10: the springs
     * carry their cloth damping (Magica Cloth for the cloth pieces); 0.1.11: links carry the solver form that keeps
     * them, and the springs whether their island may run as the default springs; 0.1.12: mesh push-out lanes carry 64
     * bit capsule masks (up to 64 body capsules); 0.1.13: upstream 1de3ddf8's geometry cache 0.1.3 merged in.
     */
    public static final String CACHE_GEOMETRY = "0.1.13-unstable";
    public static final String CACHE_ANIMATION = "0.1.3-unstable";
    public static final String CONTAINER = "0.1.2-unstable";
    /** Model schema; 0.1.6: the fork's 0.1.5 with upstream 1de3ddf8's schema 0.1.2 merged in. */
    public static final String MODEL_SCHEMA = "0.1.6-unstable";
    /**
     * Version of converted model caches: the model schema plus this fork's importer output revision. A humanoid's
     * generated clips change with the importer while its model id stays (the importer identity revision in the source
     * hash is fixed, so grants, saved selections and per-model packs keep matching); a new value converts every model
     * again.
     */
    public static final String CONVERTED_CACHE = MODEL_SCHEMA + "+pelica.m27";
    /** Native library ABI; 0.1.4: the fork's 0.1.3 with upstream's 0.1.2 (baked model release observers) merged in. */
    public static final String NATIVE = "0.1.4-unstable";

    private AbiVersion() {}
}
