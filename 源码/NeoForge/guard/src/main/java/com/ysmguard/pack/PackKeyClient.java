package com.ysmguard.pack;

import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.ysmguard.net.Handshake;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.crypto.spec.SecretKeySpec;

/**
 * Client side of the pack key protocol for one protected connection. At most one request per container is in flight;
 * a granted key is cached in memory for the rest of the connection; an unanswered request fails after
 * {@link #TIMEOUT}; disconnecting drops every key and answers waiting requests with "no key". A denial or timeout is
 * remembered for {@link #DENIAL_MEMORY} only: the server's content policy can change during a connection (WORN:
 * somebody starts wearing the model; a grant; /op), and every fetch denied here still goes to the server's own,
 * policy-checked transfer. Keys never touch the disk or the log.
 */
public final class PackKeyClient {
    public static final Duration TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DENIAL_MEMORY = Duration.ofSeconds(5);
    private static volatile PackKeyClient current;

    /** Seals and sends one request's inner bytes on the connection; throws if the connection is gone. */
    @FunctionalInterface
    public interface Sender {
        void send(byte[] request);
    }

    private static final class Slot {
        private final Hash256 container;
        private final int requestId;
        /** Completes with the key, or null when denied; exceptionally on timeout. */
        private final CompletableFuture<SecretKeySpec> key = new CompletableFuture<>();
        /** {@link System#nanoTime} of the denial or timeout, set before {@link #key} completes. */
        private volatile long settled;

        private Slot(Hash256 container, int requestId) {
            this.container = container;
            this.requestId = requestId;
        }
    }

    private final Sender sender;
    private final long timeoutMillis;
    private final long denialMemoryNanos;
    private final Map<Hash256, Slot> byContainer = new HashMap<>();
    private final Map<Integer, Slot> pending = new HashMap<>();
    private int nextRequestId = 1;
    private boolean closed;

    public PackKeyClient(Sender sender) {
        this(sender, TIMEOUT, DENIAL_MEMORY);
    }

    public PackKeyClient(Sender sender, Duration timeout, Duration denialMemory) {
        this.sender = sender;
        timeoutMillis = timeout.toMillis();
        denialMemoryNanos = denialMemory.toNanos();
    }

    /** The keys of the current protected connection to a server with pack support, or null. */
    public static PackKeyClient current() {
        return current;
    }

    public static synchronized void begin(PackKeyClient keys) {
        var previous = current;
        current = keys;
        if (previous != null && previous != keys)
            previous.close();
    }

    public static void end(PackKeyClient keys) {
        synchronized (PackKeyClient.class) {
            if (current == keys)
                current = null;
        }
        keys.close();
    }

    /** The key of {@code identity}'s container: null when the server denies it or the connection is gone. */
    public CompletableFuture<SecretKeySpec> key(ModelFileIdentity identity) {
        final Slot slot;
        final byte[] request;
        synchronized (this) {
            if (closed)
                return CompletableFuture.completedFuture(null);
            var known = byContainer.get(identity.containerId());
            if (known != null && reusable(known))
                return known.key;
            slot = new Slot(identity.containerId(), nextRequestId++);
            request = Handshake.packKeyRequest(slot.requestId, identity.modelId().toString(),
                identity.containerId().bytes());
            byContainer.put(slot.container, slot);
            pending.put(slot.requestId, slot);
        }
        try {
            sender.send(request);
        } catch (RuntimeException unsent) {
            synchronized (this) {
                pending.remove(slot.requestId, slot);
            }
            slot.settled = System.nanoTime();
            slot.key.complete(null);
            return slot.key;
        }
        CompletableFuture.delayedExecutor(timeoutMillis, TimeUnit.MILLISECONDS).execute(() -> {
            if (!slot.key.isDone()) {
                slot.settled = System.nanoTime();
                slot.key.completeExceptionally(new TimeoutException("No pack key answer in " + timeoutMillis + " ms"));
            }
        });
        return slot.key;
    }

    private boolean reusable(Slot slot) {
        if (!slot.key.isDone())
            return true;
        if (!slot.key.isCompletedExceptionally() && slot.key.join() != null)
            return true;
        return System.nanoTime() - slot.settled < denialMemoryNanos;
    }

    /** One answer from the server (network thread); wipes {@code key}. */
    public void accept(int requestId, byte[] key) {
        final Slot slot;
        SecretKeySpec spec = null;
        try {
            synchronized (this) {
                slot = pending.remove(requestId);
                if (slot == null || closed)
                    return;
                if (key != null) {
                    spec = PackFormat.keySpec(key);
                    if (slot.key.isDone()) {
                        // Timed out before the answer came: keep the late grant for the next fetch.
                        var late = new Slot(slot.container, slot.requestId);
                        late.key.complete(spec);
                        byContainer.replace(slot.container, slot, late);
                    }
                } else {
                    slot.settled = System.nanoTime();
                }
            }
        } finally {
            if (key != null)
                Arrays.fill(key, (byte)0);
        }
        slot.key.complete(spec);
    }

    /** Disconnect: forgets every key; waiting fetches get "no key" and fall back to the server's transfer. */
    public void close() {
        List<Slot> waiting;
        synchronized (this) {
            if (closed)
                return;
            closed = true;
            waiting = List.copyOf(pending.values());
            pending.clear();
            byContainer.clear();
        }
        for (var slot : waiting) {
            slot.settled = System.nanoTime();
            slot.key.complete(null);
        }
    }
}
