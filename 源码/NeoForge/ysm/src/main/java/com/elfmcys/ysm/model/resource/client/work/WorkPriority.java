package com.elfmcys.ysm.model.resource.client.work;

/**
 * Who waits for a piece of client resource work, least urgent first. The local player's work has a worker of its own;
 * every other worker takes the most urgent queued work (ClientResourceScheduler).
 */
public enum WorkPriority {
    /** The preload screen's warm jobs. */
    PRELOAD,
    /** Selection-screen previews and hover preparation, audio, catalog work: nobody in the world waits. */
    BACKGROUND,
    /** Another player in tracking range who has not been drawn recently. */
    NEARBY,
    /** Another player drawn in the last second. */
    VISIBLE,
    /** The local player's own model and selections. */
    LOCAL_PLAYER;

    public boolean above(WorkPriority other) {
        return compareTo(other) > 0;
    }

    public static WorkPriority max(WorkPriority left, WorkPriority right) {
        return left.compareTo(right) >= 0 ? left : right;
    }
}
