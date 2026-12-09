package com.elfmcys.ysm.model.resource.client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DelayedReleaseQueueTest {
    private final List<String> ran = new ArrayList<>();

    @Test
    void releaseRunsOnceItsDelayHasPassedAndNotBefore() {
        var queue = new DelayedReleaseQueue<String>(3, Long.MAX_VALUE, System::nanoTime);
        queue.schedule("a", () -> ran.add("a"));
        for (var tick = 0; tick < 3; tick++) {
            assertEquals(0, queue.tick());
        }
        assertEquals(List.of(), ran);
        assertTrue(queue.isScheduled("a"));
        assertEquals(1, queue.tick());
        assertEquals(List.of("a"), ran);
        assertFalse(queue.isScheduled("a"));
        assertEquals(0, queue.size());
        assertEquals(0, queue.tick());
        assertEquals(List.of("a"), ran);
    }

    @Test
    void withoutDelayAReleaseRunsInTheNextTick() {
        var queue = new DelayedReleaseQueue<String>(0);
        queue.schedule("a", () -> ran.add("a"));
        assertEquals(1, queue.tick());
        assertEquals(List.of("a"), ran);
    }

    @Test
    void cancelledReleaseNeverRunsAndTheKeyCanBeScheduledAgain() {
        var queue = new DelayedReleaseQueue<String>(1);
        queue.schedule("a", () -> ran.add("first"));
        assertTrue(queue.cancel("a"));
        assertFalse(queue.cancel("a"));
        for (var tick = 0; tick < 4; tick++) {
            queue.tick();
        }
        assertEquals(List.of(), ran);
        queue.schedule("a", () -> ran.add("second"));
        queue.tick();
        queue.tick();
        assertEquals(List.of("second"), ran);
        assertFalse(queue.cancel("a"));
    }

    @Test
    void aKeyWaitsForOneReleaseAtATime() {
        var queue = new DelayedReleaseQueue<String>(1);
        queue.schedule("a", () -> ran.add("a"));
        assertThrows(IllegalStateException.class, () -> queue.schedule("a", () -> ran.add("again")));
    }

    @Test
    void oldestDueReleaseRunsFirstAndTheBudgetEndsATickAfterAtLeastOne() {
        var clock = new AtomicLong();
        var queue = new DelayedReleaseQueue<Integer>(0, 10, clock::get);
        for (var index = 0; index < 5; index++) {
            var name = Integer.toString(index);
            queue.schedule(index, () -> {
                ran.add(name);
                clock.addAndGet(6);
            });
        }
        assertEquals(2, queue.tick());
        assertEquals(List.of("0", "1"), ran);
        assertEquals(2, queue.tick());
        assertEquals(1, queue.tick());
        assertEquals(List.of("0", "1", "2", "3", "4"), ran);

        var slow = new DelayedReleaseQueue<String>(0, 0, clock::get);
        slow.schedule("x", () -> ran.add("x"));
        slow.schedule("y", () -> ran.add("y"));
        assertEquals(1, slow.tick());
        assertEquals(1, slow.tick());
    }

    @Test
    void releasesScheduledLaterWaitTheirOwnDelay() {
        var queue = new DelayedReleaseQueue<String>(2);
        queue.schedule("early", () -> ran.add("early"));
        queue.tick();
        queue.schedule("late", () -> ran.add("late"));
        queue.tick();
        assertEquals(List.of(), ran);
        queue.tick();
        assertEquals(List.of("early"), ran);
        queue.tick();
        assertEquals(List.of("early", "late"), ran);
    }

    @Test
    void flushRunsEveryWaitingReleaseNow() {
        var queue = new DelayedReleaseQueue<String>(100);
        queue.schedule("a", () -> ran.add("a"));
        queue.schedule("b", () -> ran.add("b"));
        assertEquals(2, queue.flush());
        assertEquals(List.of("a", "b"), ran);
        assertEquals(0, queue.size());
    }

    @Test
    void aFailingReleaseDoesNotStopTheOthers() {
        var queue = new DelayedReleaseQueue<String>(0, Long.MAX_VALUE, System::nanoTime);
        queue.schedule("broken", () -> {
            throw new IllegalStateException("release failed");
        });
        queue.schedule("b", () -> ran.add("b"));
        assertEquals(2, queue.tick());
        assertEquals(List.of("b"), ran);
    }
}
