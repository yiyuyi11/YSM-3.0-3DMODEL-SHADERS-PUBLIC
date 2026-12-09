package com.elfmcys.ysm.client.preload;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class WorldLoadPauseTest {
    @Test
    void pausesWhileLoadingAndForTheFirstTicksInTheWorld() {
        assertFalse(WorldLoadPause.step(false, false), "title screen");
        assertTrue(WorldLoadPause.step(true, false), "integrated server starting");
        assertTrue(WorldLoadPause.step(true, true), "receiving the level");
        for (var tick = 1; tick < WorldLoadPause.SETTLE_TICKS; tick++) {
            assertTrue(WorldLoadPause.step(false, true), "tick " + tick + " in the world");
        }
        assertFalse(WorldLoadPause.step(false, true), "settled");
        assertFalse(WorldLoadPause.step(false, true));
    }

    @Test
    void anotherLoadPausesAgain() {
        WorldLoadPause.step(false, false);
        assertFalse(WorldLoadPause.step(false, true), "in the world without a load seen");
        assertTrue(WorldLoadPause.step(true, true), "dimension change");
        assertTrue(WorldLoadPause.step(false, true));
    }

    @Test
    void leavingTheWorldEndsThePause() {
        WorldLoadPause.step(true, false);
        assertTrue(WorldLoadPause.step(false, true));
        assertFalse(WorldLoadPause.step(false, false), "back on the title screen");
        assertFalse(WorldLoadPause.step(false, true));
    }
}
