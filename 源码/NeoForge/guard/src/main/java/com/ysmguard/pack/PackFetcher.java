package com.ysmguard.pack;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.SharedArrayBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wraps the session's network chunk fetcher (YSM calls it only for chunks missing from its cache). Chunks of a container
 * the local packs hold are decrypted with the key the server grants for that container (the same policy as the
 * server's chunk transfer), validated exactly as YSM validates downloaded chunks, and handed to the receiver; every
 * other chunk, and all of them when the key is denied, times out or the pack fails, goes to the delegate. Decryption
 * and validation run on {@code workers}, never on the network thread. Decrypted bytes only go to the receiver (YSM
 * caches them itself, encrypted by ysmguard).
 *
 * <p>The returned future completes when the pack part and every delegate part are done; it fails with the first
 * delegate or receiver failure, and cancelling it (or any failure) cancels the delegate parts.
 */
public final class PackFetcher implements RemoteChunkFetcher {
    private static final Logger LOG = LoggerFactory.getLogger(PackFetcher.class);

    /** The container key, null when the server denies it or the connection is gone. */
    @FunctionalInterface
    public interface KeySource {
        CompletableFuture<SecretKeySpec> key(ModelFileIdentity identity);
    }

    /** YSM's acceptance check of stored chunk bytes ({@code ChunkDecoding::validateStored}). */
    @FunctionalInterface
    public interface Validator {
        void validate(UniBuffer stored, AssetContainerView.ChunkInfo chunk) throws IOException;
    }

    private final RemoteChunkFetcher delegate;
    private final KeySource keys;
    private final Supplier<PackLibrary> library;
    private final Executor workers;
    private final Validator validator;

    public PackFetcher(RemoteChunkFetcher delegate, KeySource keys, Supplier<PackLibrary> library, Executor workers,
        Validator validator) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.keys = keys;
        this.library = library;
        this.workers = workers;
        this.validator = validator;
    }

    public RemoteChunkFetcher delegate() {
        return delegate;
    }

    @Override
    public CompletableFuture<Void> fetch(ModelFileIdentity identity, List<AssetContainerView.ChunkInfo> chunks,
        ChunkReceiver receiver) {
        final Map<String, List<PackLibrary.Slot>> stored;
        final List<AssetContainerView.ChunkInfo> packed = new ArrayList<>();
        final List<AssetContainerView.ChunkInfo> absent = new ArrayList<>();
        try {
            stored = library.get().container(identity.containerId().bytes());
            if (!stored.isEmpty())
                for (var chunk : chunks)
                    (inPack(stored.get(chunk.type()), chunk) ? packed : absent).add(chunk);
        } catch (RuntimeException unusable) {
            LOG.warn("ysmguard: model pack lookup failed; downloading from the server", unusable);
            return delegate.fetch(identity, chunks, receiver);
        }
        if (packed.isEmpty())
            return delegate.fetch(identity, chunks, receiver);
        var operation = new Operation(identity, receiver);
        if (!absent.isEmpty())
            operation.delegate(List.copyOf(absent));
        CompletableFuture<SecretKeySpec> key;
        try {
            key = Objects.requireNonNull(keys.key(identity), "key");
        } catch (RuntimeException failure) {
            key = CompletableFuture.failedFuture(failure);
        }
        key.whenCompleteAsync((spec, failure) -> operation.servePack(spec, failure, packed, stored), workers)
            .exceptionally(rejected -> {
                // The workers refused the task: nothing read the pack, so the server sends everything.
                operation.unpacked(packed, rejected);
                return null;
            });
        return operation.result;
    }

    private static boolean inPack(List<PackLibrary.Slot> slots, AssetContainerView.ChunkInfo chunk) {
        if (slots != null)
            for (var slot : slots)
                if (slot.size() == chunk.size())
                    return true;
        return false;
    }

    private static Throwable unwrap(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null)
            failure = failure.getCause();
        return failure;
    }

    /** One fetch: the pack part plus any number of delegate parts. */
    private final class Operation {
        private final ModelFileIdentity identity;
        private final ChunkReceiver receiver;
        private final CompletableFuture<Void> result = new CompletableFuture<>();
        /** Parts not finished yet; starts at 1 for the pack part. */
        private final AtomicInteger outstanding = new AtomicInteger(1);
        private final Queue<CompletableFuture<Void>> delegated = new ConcurrentLinkedQueue<>();
        private volatile boolean packDone;

        private Operation(ModelFileIdentity identity, ChunkReceiver receiver) {
            this.identity = identity;
            this.receiver = receiver;
            result.whenComplete((ignored, failure) -> {
                if (failure != null)
                    delegated.forEach(part -> part.cancel(false));
            });
        }

        /** Starts a delegate part; never called with a lock held (the network fetcher has its own). */
        private void delegate(List<AssetContainerView.ChunkInfo> chunks) {
            if (result.isDone())
                return;
            outstanding.incrementAndGet();
            CompletableFuture<Void> part;
            try {
                part = Objects.requireNonNull(delegate.fetch(identity, chunks, receiver),
                    "Remote chunk fetcher returned a null future");
            } catch (RuntimeException failure) {
                part = CompletableFuture.failedFuture(failure);
            }
            delegated.add(part);
            if (result.isDone())
                part.cancel(false);
            part.whenComplete((ignored, failure) -> {
                if (failure != null)
                    result.completeExceptionally(unwrap(failure));
                else
                    finishPart();
            });
        }

        private void finishPart() {
            if (outstanding.decrementAndGet() == 0)
                result.complete(null);
        }

        /** The pack part, on a worker once the key request settled; runs at most once (see {@link #unpacked}). */
        private void servePack(SecretKeySpec key, Throwable keyFailure, List<AssetContainerView.ChunkInfo> packed,
            Map<String, List<PackLibrary.Slot>> stored) {
            if (packDone)
                return;
            packDone = true;
            var leftovers = new ArrayList<AssetContainerView.ChunkInfo>();
            try {
                if (key == null) {
                    LOG.debug("ysmguard: no pack key for {} ({}); downloading {} chunks", identity.modelId(),
                        keyFailure == null ? "denied" : unwrap(keyFailure).toString(), packed.size());
                    leftovers.addAll(packed);
                } else {
                    var containerId = identity.containerId().bytes();
                    for (var chunk : packed) {
                        if (result.isDone())
                            return;
                        var bytes = decrypt(key, containerId, chunk, stored.get(chunk.type()));
                        if (bytes == null)
                            leftovers.add(chunk);
                        else
                            receiver.accept(chunk, bytes);
                    }
                    if (!leftovers.isEmpty())
                        LOG.warn("ysmguard: {} of {} pack chunks of {} failed validation; downloading them",
                            leftovers.size(), packed.size(), identity.modelId());
                }
            } catch (IOException | RuntimeException rejected) {
                // The receiver refused a chunk that passed YSM's own validation: fail like a rejected transfer.
                result.completeExceptionally(rejected);
                return;
            } catch (Error fatal) {
                result.completeExceptionally(fatal);
                throw fatal;
            }
            if (!leftovers.isEmpty())
                delegate(List.copyOf(leftovers));
            finishPart();
        }

        /** The workers refused {@link #servePack}: nothing read the pack, so the server sends every chunk. */
        private void unpacked(List<AssetContainerView.ChunkInfo> packed, Throwable rejected) {
            if (packDone)
                return;
            packDone = true;
            LOG.warn("ysmguard: model pack worker unavailable; downloading {}", identity.modelId(), rejected);
            delegate(List.copyOf(packed));
            finishPart();
        }

        /** The first stored copy that decrypts to bytes YSM accepts, or null. */
        private UniBuffer decrypt(SecretKeySpec key, byte[] containerId, AssetContainerView.ChunkInfo chunk,
            List<PackLibrary.Slot> slots) {
            var iv = PackFormat.chunkIv(containerId, chunk.type());
            for (var slot : slots) {
                if (slot.size() != chunk.size())
                    continue;
                try {
                    var data = slot.read();
                    PackFormat.crypt(key, iv, data, 0, data.length);
                    var bytes = SharedArrayBuffer.adopt(ArrayBuffer.move(data));
                    validator.validate(bytes, chunk);
                    return bytes;
                } catch (IOException | RuntimeException invalid) {
                    LOG.debug("ysmguard: pack chunk {} of {} in {} rejected: {}", chunk.type(), identity.modelId(),
                        slot.file(), invalid.toString());
                }
            }
            return null;
        }
    }
}
