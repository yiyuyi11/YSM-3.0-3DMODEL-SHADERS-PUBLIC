package com.ysmguard.pack;

import com.elfmcys.ysm.format.container.ChunkDecoding;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraftforge.fml.loading.FMLPaths;

/**
 * Client glue: the game's pack folder {@code <game>/ysmguard/pack} (opened at the first fetch, kept for the process),
 * the pack workers, and the wrapping of each session's network chunk fetcher.
 */
public final class PackClient {
    private static final int WORKERS = 2;
    private static PackLibrary library;
    private static ExecutorService workers;

    private PackClient() {}

    /**
     * Called when YSM binds a session's network chunk fetcher: on a protected connection to a server that grants pack
     * keys, fetches are served from the pack first; otherwise the fetcher stays as it is.
     */
    public static RemoteChunkFetcher wrap(RemoteChunkFetcher fetcher) {
        var keys = PackKeyClient.current();
        if (fetcher == null || keys == null || fetcher instanceof PackFetcher)
            return fetcher;
        return new PackFetcher(fetcher, keys::key, PackClient::library, workers(), ChunkDecoding::validateStored);
    }

    public static Path directory() {
        return FMLPaths.GAMEDIR.get().resolve("ysmguard").resolve("pack");
    }

    private static synchronized PackLibrary library() {
        if (library == null)
            library = PackLibrary.open(directory());
        return library;
    }

    private static synchronized ExecutorService workers() {
        if (workers == null) {
            var counter = new AtomicInteger();
            var pool = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                task -> {
                    var thread = new Thread(task, "ysmguard-pack-" + counter.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
            pool.allowCoreThreadTimeOut(true);
            workers = pool;
        }
        return workers;
    }
}
