package com.elfmcys.ysm.client.animation.loco;

import java.util.Map;
import java.util.WeakHashMap;
import org.jetbrains.annotations.Nullable;

/**
 * The gun set's driver of each animated entity, for that entity's hold_mainhand controller (a separate controller with
 * its own predicate, run after the main one in the same frame): while the gun sprint loop plays, TACZ's sprint hold clip
 * follows the legs' phase ({@link LocoDriver#follow}). Render thread only; entries go with their entities.
 */
public final class LocoFollow {
    private static final Map<Object, LocoDriver> DRIVERS = new WeakHashMap<>();

    private LocoFollow() {}

    /** The entity's gun set driver (the main predicate, each frame its driver has the clips). */
    public static void set(Object entity, LocoDriver driver) {
        DRIVERS.put(entity, driver);
    }

    /** The entity's gun set driver when its run loop plays as of tick, else null. */
    @Nullable
    public static LocoDriver of(Object entity, int tick) {
        var driver = DRIVERS.get(entity);
        return driver != null && driver.runLooping(tick) ? driver : null;
    }
}
