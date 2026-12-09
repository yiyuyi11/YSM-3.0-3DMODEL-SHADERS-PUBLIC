package com.elfmcys.ysm.client.demand;

import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.*;
import com.elfmcys.ysm.util.UnsafeUtil;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.CancellationException;

import static com.elfmcys.ysm.client.demand.ModelResourceDemand.Mode.*;
import static org.junit.jupiter.api.Assertions.*;

class ModelResourceDemandTest {
    private static final ResourceRequest REQUEST = new ResourceRequest(
        ModelId.fromHash(new Hash256(new byte[Hash256.SIZE])), "player", "default", new BakeProfile("test"));

    @Test
    void readyModeOnlyObservesPublishedResources() {
        var access = new Access();
        var ready = Lease.ready();
        try (var demand = new ModelResourceDemand(access, REQUEST)) {
            assertNull(demand.advance(READY));
            assertNull(demand.advance(READY));
            assertFalse(demand.hasUnfinishedWork());
            access.ready.add(ready);
            assertSame(ready, demand.advance(READY));
            assertEquals(0, access.offlineCalls + access.onlineCalls);
        }
        assertEquals(0, ready.releases);
        ready.close();
    }

    @Test
    void onlineAdmissionReplacesOnlyTheDemandInterestDuringAnOfflineProbe() {
        var access = new Access();
        access.offline = new Lease();
        try (var demand = new ModelResourceDemand(access, REQUEST, WorkPriority.LOCAL_PLAYER)) {
            assertNull(demand.advance(OFFLINE));
            assertNull(demand.advance(ONLINE));
            assertNull(demand.advance(ONLINE));
            assertEquals(1, ((Lease)access.offline).releases);
            assertEquals(1, access.offlineCalls);
            assertEquals(1, access.onlineCalls);
            assertEquals(java.util.List.of(WorkPriority.LOCAL_PLAYER, WorkPriority.LOCAL_PLAYER), access.priorities);
        }
    }

    @Test
    void unclassifiedDemandUsesBackgroundPriority() {
        var access = new Access();
        try (var demand = new ModelResourceDemand(access, REQUEST)) {
            demand.advance(ONLINE);
            assertEquals(java.util.List.of(WorkPriority.BACKGROUND), access.priorities);
        }
    }

    @Test
    void deniedNewUseDoesNotAcquireOrPoisonRecovery() {
        var access = new Access();
        access.permitted = false;
        var ready = Lease.ready();
        access.ready.add(ready);
        var demand = new ModelResourceDemand(access, REQUEST);
        assertNull(demand.advance(ONLINE));
        assertNull(demand.advance(OFFLINE));
        assertNull(demand.failure());
        assertEquals(0, access.offlineCalls + access.onlineCalls);
        assertEquals(1, access.ready.size());
        access.permitted = true;
        assertSame(ready, demand.advance(ONLINE));
        demand.close();
        ready.close();
    }

    @Test
    void useAwaitingActivationIsPendingNotDenied() {
        var access = new Access();
        access.permitted = false;
        access.awaiting = true;
        var demand = new ModelResourceDemand(access, REQUEST);
        assertNull(demand.advance(ONLINE));
        assertFalse(demand.denied());
        assertNull(demand.failure());
        assertEquals(0, access.offlineCalls + access.onlineCalls);
        access.awaiting = false;
        assertNull(demand.advance(ONLINE));
        assertTrue(demand.denied());
        access.permitted = true;
        assertNull(demand.advance(ONLINE));
        assertFalse(demand.denied());
        assertEquals(1, access.onlineCalls);
        demand.close();
    }

    @Test
    void policyChangePreservesAdmittedPendingUseButNotTheNextCacheHit() {
        var access = new Access();
        access.offline = new Lease();
        var admitted = new ModelResourceDemand(access, REQUEST);
        assertNull(admitted.advance(OFFLINE));
        access.permitted = false;
        var accepted = (Lease)access.offline;
        accepted.result = new AcquireResult.Ready(target());
        assertSame(accepted, admitted.advance(ONLINE));
        assertEquals(0, accepted.releases);
        accepted.close();
        admitted.close();
        access.ready.add(Lease.ready());
        var next = new ModelResourceDemand(access, REQUEST);
        assertNull(next.advance(ONLINE));
        assertEquals(1, access.offlineCalls);
        assertEquals(1, access.ready.size());
        next.close();
        access.ready.remove().close();
    }

    @Test
    void offlineMissObservesLaterReadyWithoutRepeatingDiskProbeOrStartingWork() {
        var access = new Access();
        var demand = new ModelResourceDemand(access, REQUEST);
        assertNull(demand.advance(OFFLINE));
        assertNull(demand.advance(OFFLINE));
        // an offline miss waits for online admission; only an online miss backs off and retries
        assertNull(demand.failure());
        assertFalse(demand.retrying());
        var ready = Lease.ready();
        access.ready.add(ready);
        assertSame(ready, demand.advance(OFFLINE));
        assertNull(demand.failure());
        demand.close();
        assertEquals(0, ready.releases);
        assertEquals(1, access.offlineCalls);
        assertEquals(0, access.onlineCalls);
        ready.close();
    }

    @Test
    void missingAtTheHighestAllowedLevelRetriesAfterItsBackoff() {
        var access = new Access();
        var clock = new long[] {0};
        access.onlineQueue.add(missing());
        var ready = Lease.ready();
        access.onlineQueue.add(ready);
        var demand = new ModelResourceDemand(access, REQUEST, WorkPriority.VISIBLE, () -> clock[0]);
        assertNull(demand.advance(ONLINE));
        assertTrue(demand.retrying());
        assertEquals(1, demand.attempts());
        clock[0] = ModelResourceDemand.FIRST_RETRY_MILLIS - 1;
        assertNull(demand.advance(ONLINE));
        assertEquals(1, access.onlineCalls, "no attempt before the backoff passed");
        clock[0] = ModelResourceDemand.FIRST_RETRY_MILLIS;
        assertSame(ready, demand.advance(ONLINE));
        assertEquals(2, access.onlineCalls);
        assertNull(demand.failure());
        assertEquals(0, demand.attempts());
        assertEquals(java.util.List.of(WorkPriority.VISIBLE, WorkPriority.VISIBLE), access.priorities);
        ready.close();
        demand.close();
    }

    @Test
    void transientFailuresBackOffDoublingAndReadyResetsTheBackoff() {
        var access = new Access();
        var clock = new long[] {0};
        var demand = new ModelResourceDemand(access, REQUEST, WorkPriority.NEARBY, () -> clock[0]);
        var expectedDelays = new long[] {1_000, 2_000, 4_000, 8_000, 16_000, 30_000, 30_000};
        for (var attempt = 0; attempt < expectedDelays.length; attempt++) {
            access.onlineQueue.add(Lease.failed(new java.io.IOException("lost transfer " + attempt)));
            assertNull(demand.advance(ONLINE));
            assertEquals(attempt + 1, access.onlineCalls);
            assertTrue(demand.retrying());
            clock[0] += expectedDelays[attempt] - 1;
            assertNull(demand.advance(ONLINE));
            assertEquals(attempt + 1, access.onlineCalls, "retry " + attempt + " came early");
            clock[0] += 1;
        }
        var ready = Lease.ready();
        access.onlineQueue.add(ready);
        assertSame(ready, demand.advance(ONLINE));
        assertNull(demand.failure());
        assertEquals(0, demand.attempts());
        // the next acquisition of the same demand that fails backs off from the first delay again
        assertNull(demand.advance(OFFLINE));
        access.onlineQueue.add(Lease.failed(new java.io.IOException("lost again")));
        assertNull(demand.advance(ONLINE));
        assertEquals(1, demand.attempts());
        var calls = access.onlineCalls;
        clock[0] += ModelResourceDemand.FIRST_RETRY_MILLIS - 1;
        assertNull(demand.advance(ONLINE));
        assertEquals(calls, access.onlineCalls);
        clock[0] += 1;
        var again = Lease.ready();
        access.onlineQueue.add(again);
        assertSame(again, demand.advance(ONLINE));
        ready.close();
        again.close();
        demand.close();
    }

    @Test
    void deterministicFailureStaysFinal() {
        var access = new Access();
        var clock = new long[] {0};
        var broken = new IllegalStateException("Failed to bake model");
        var lease = new Lease();
        lease.result =
            new AcquireResult.Failed(new ResourceFailure(ResourceFailure.Kind.DETERMINISTIC, broken));
        access.onlineQueue.add(lease);
        var demand = new ModelResourceDemand(access, REQUEST, WorkPriority.VISIBLE, () -> clock[0]);
        assertNull(demand.advance(ONLINE));
        assertSame(broken, demand.finalFailure());
        assertFalse(demand.retrying());
        assertFalse(demand.hasUnfinishedWork());
        clock[0] = 3_600_000;
        assertNull(demand.advance(ONLINE));
        assertEquals(1, access.onlineCalls, "a deterministic failure is never retried");
        demand.close();
    }

    @Test
    void memoryFailureIsRetriedNotFinal() {
        var access = new Access();
        var clock = new long[] {0};
        var lease = new Lease();
        lease.result = new AcquireResult.Failed(
            new ResourceFailure(ResourceFailure.Kind.DETERMINISTIC, new OutOfMemoryError("texture")));
        access.onlineQueue.add(lease);
        var demand = new ModelResourceDemand(access, REQUEST, WorkPriority.VISIBLE, () -> clock[0]);
        assertNull(demand.advance(ONLINE));
        assertTrue(demand.retrying());
        assertNull(demand.finalFailure());
        demand.close();
    }

    private static Lease missing() {
        var lease = new Lease();
        lease.result = new AcquireResult.Missing();
        return lease;
    }

    @Test
    void completedButUnconsumedAcquisitionIsReleasedOnClose() {
        var access = new Access();
        access.offline = new Lease();
        var demand = new ModelResourceDemand(access, REQUEST);
        demand.advance(OFFLINE);
        var ready = (Lease)access.offline;
        ready.result = new AcquireResult.Ready(target());
        demand.close();
        demand.close();
        assertEquals(1, ready.releases);
    }

    @Test
    void stablePendingPollsRetainTheOriginalUse() {
        var access = new Access();
        var pending = new Lease();
        access.offline = pending;
        var demand = new ModelResourceDemand(access, REQUEST);
        for (int tick = 0; tick < 100; tick++)
            assertNull(demand.advance(OFFLINE));
        pending.result = new AcquireResult.Ready(target());
        assertSame(pending, demand.advance(OFFLINE));
        assertEquals(1, access.offlineCalls);
        assertEquals(0, pending.releases);
        pending.close();
        demand.close();
    }

    @Test
    void failedAcquisitionRetainsCauseWithoutPerFrameRetryOrGlobalPoison() {
        var access = new Access();
        var failure = new IllegalArgumentException("invalid animation");
        access.offline = Lease.failed(failure);
        var demand = new ModelResourceDemand(access, REQUEST);
        demand.advance(OFFLINE);
        demand.advance(OFFLINE);
        assertSame(failure, demand.failure());
        assertEquals(1, access.offlineCalls);
        var ready = Lease.ready();
        access.ready.add(ready);
        assertSame(ready, demand.advance(OFFLINE));
        assertNull(demand.failure());
        ready.close();
        demand.close();
    }

    @Test
    void onlyOnlineAdmissionCanReplaceAnOfflineFailure() {
        var access = new Access();
        var damage = new IllegalArgumentException("damaged offline chunk");
        access.offline = Lease.failed(damage);
        var repaired = Lease.ready();
        access.online = repaired;
        try (var demand = new ModelResourceDemand(access, REQUEST)) {
            assertNull(demand.advance(OFFLINE));
            assertNull(demand.advance(OFFLINE));
            assertSame(damage, demand.failure());
            assertEquals(1, access.offlineCalls);
            assertEquals(0, access.onlineCalls);
            assertSame(repaired, demand.advance(ONLINE));
            assertNull(demand.failure());
            assertEquals(1, access.onlineCalls);
        }
        repaired.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlineRecoveryFailureDoesNotStartAnotherAttempt(boolean synchronous) {
        var access = new Access();
        access.offline = Lease.failed(new IllegalArgumentException("damaged offline chunk"));
        var failure = new IllegalStateException("recovery failed");
        var online = new Lease();
        access.online = online;
        if (synchronous)
            access.onlineError = failure;
        try (var demand = new ModelResourceDemand(access, REQUEST)) {
            assertNull(demand.advance(OFFLINE));
            assertNull(demand.advance(ONLINE));
            if (!synchronous) {
                assertNull(demand.failure());
                // A shared replacement can lose all online interests before its transfer runs.
                online.result =
                    new AcquireResult.Failed(new ResourceFailure(ResourceFailure.Kind.DETERMINISTIC, failure, true));
            }
            assertNull(demand.advance(ONLINE));
            assertSame(failure, demand.failure());
            assertNull(demand.advance(READY));
            assertNull(demand.advance(ONLINE));
            assertSame(failure, demand.failure());
            assertEquals(1, access.onlineCalls);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void escalationRechecksPermissionAfterPollingAnOfflineFailure(boolean alreadyObserved) {
        var access = new Access();
        var offline = new Lease();
        access.offline = offline;
        var damage = new IllegalArgumentException("damaged offline chunk");
        var repaired = Lease.ready();
        access.online = repaired;
        try (var demand = new ModelResourceDemand(access, REQUEST)) {
            assertNull(demand.advance(OFFLINE));
            offline.result = new AcquireResult.Failed(new ResourceFailure(ResourceFailure.Kind.DETERMINISTIC, damage));
            if (alreadyObserved)
                assertNull(demand.advance(OFFLINE));
            access.permitted = false;
            assertNull(demand.advance(ONLINE));
            assertTrue(demand.denied());
            assertSame(damage, demand.failure());
            assertEquals(0, access.onlineCalls);
            access.permitted = true;
            assertSame(repaired, demand.advance(ONLINE));
            assertFalse(demand.denied());
            assertNull(demand.failure());
            assertEquals(1, access.onlineCalls);
        }
        repaired.close();
    }

    @Test
    void cancellationIsNotContentFailure() {
        var access = new Access();
        access.offline = Lease.failed(new CancellationException());
        var demand = new ModelResourceDemand(access, REQUEST);
        demand.advance(OFFLINE);
        assertTrue(demand.failure() instanceof CancellationException);
        assertNull(demand.advance(OFFLINE));
        assertEquals(1, access.offlineCalls);
        demand.close();
    }

    @Test
    void staleLeaseIsReleasedBeforeAnyInstallation() {
        var access = new Access();
        var stale = Lease.ready();
        stale.current = false;
        access.ready.add(stale);
        var demand = new ModelResourceDemand(access, REQUEST);
        assertNull(demand.advance(OFFLINE));
        assertEquals(1, stale.releases);
        assertTrue(demand.failure() instanceof CancellationException);
        demand.close();
    }

    private static final class Access implements ModelResourceDemand.Access {
        boolean permitted = true;

        @Override
        public boolean permitsAcquisition(ResourceRequest request) {
            return permitted;
        }

        boolean awaiting;

        @Override
        public boolean awaitsActivation(ResourceRequest request) {
            return awaiting;
        }

        final ArrayDeque<ResourceLease> ready = new ArrayDeque<>();
        ResourceLease offline = ResourceLease.missing(REQUEST);
        ResourceLease online = new Lease();
        RuntimeException onlineError;
        int offlineCalls, onlineCalls;
        final java.util.List<WorkPriority> priorities = new java.util.ArrayList<>();

        @Override
        public Optional<ResourceLease> findReady(ResourceRequest request) {
            return Optional.ofNullable(ready.poll());
        }

        @Override
        public ResourceLease getOrStartOffline(ResourceRequest request, WorkPriority priority) {
            offlineCalls++;
            priorities.add(priority);
            return offline;
        }

        /** Handed out in order before {@link #online}. */
        final ArrayDeque<ResourceLease> onlineQueue = new ArrayDeque<>();

        @Override
        public ResourceLease getOrStart(ResourceRequest request, WorkPriority priority) {
            onlineCalls++;
            priorities.add(priority);
            if (onlineError != null)
                throw onlineError;
            return onlineQueue.isEmpty() ? online : onlineQueue.poll();
        }
    }

    private static final class Lease implements ResourceLease {
        AcquireResult result = new AcquireResult.Pending();
        boolean current = true;
        int releases;

        static Lease ready() {
            var lease = new Lease();
            lease.result = new AcquireResult.Ready(target());
            return lease;
        }

        static Lease failed(Throwable failure) {
            var lease = new Lease();
            lease.result = new AcquireResult.Failed(new ResourceFailure(ResourceFailure.Kind.TRANSIENT, failure));
            return lease;
        }

        @Override
        public ModelResourcePurpose purpose() {
            return REQUEST.purpose();
        }

        @Override
        public AcquireResult poll() {
            assertEquals(0, releases);
            return result;
        }

        @Override
        public boolean isCurrent(ResourceRequest request) {
            return current;
        }

        @Override
        public void cancelPending() {
            assertInstanceOf(AcquireResult.Pending.class, result);
            releases++;
        }

        @Override
        public void close() {
            releases++;
        }
    }

    private static ModelRenderTarget target() {
        try {
            return (ModelRenderTarget)UnsafeUtil.getUnsafe().allocateInstance(ModelRenderTarget.class);
        } catch (InstantiationException failure) {
            throw new AssertionError(failure);
        }
    }
}
