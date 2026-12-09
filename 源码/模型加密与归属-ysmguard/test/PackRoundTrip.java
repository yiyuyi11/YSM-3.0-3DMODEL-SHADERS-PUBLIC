import com.elfmcys.ysm.AssetDirectoryPlatform;
import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.format.container.ChunkDecoding;
import com.elfmcys.ysm.model.ModelSystem;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.natives.NativeRuntime;
import com.ysmguard.pack.PackExporter;
import com.ysmguard.pack.PackFetcher;
import com.ysmguard.pack.PackFormat;
import com.ysmguard.pack.PackLibrary;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline end-to-end check with the real YSM classes and natives, outside Minecraft (the StartupProbe recipe): YSM's
 * model system converts a real model, {@link PackExporter} writes every published non-built-in model's chunks into a
 * pack, and every chunk is read back through {@link PackFetcher} (granted key, network fetcher that must not be called)
 * and checked with YSM's own {@code ChunkDecoding.validateStored}, byte-exact against
 * {@code chunks().readStoredVerifiedBytes} (what YSM's server sends). With another server's key, nothing passes and
 * the network fetcher gets every chunk.
 *
 * <p>Usage: {@code PackRoundTrip <native library> <ysm jar> <work dir> <models source dir> <model>...}
 */
public class PackRoundTrip {
    public static void main(String[] args) throws Exception {
        NativeRuntime.load(args[0]);
        NativeRuntime.initialize(NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.WARN));
        var jar = FileSystems.newFileSystem(Path.of(args[1]));
        var game = Path.of(args[2]).resolve("game");
        // the game folder's model root as YSM names it (ysm/models before upstream 1de3ddf8, ysm/model since)
        var models = AssetPaths.modelsRoot(AssetPaths.gameModelsRoot(game));
        Files.createDirectories(models);
        var names = Arrays.asList(args).subList(4, args.length);
        for (var name : names)
            copy(Path.of(args[3]).resolve(name), models.resolve(name));
        // Keep YSM's global cache out of the user's home: only the game folder's own cache is used.
        var environment = new HashMap<>(System.getenv());
        environment.keySet().removeAll(List.of("XDG_DATA_HOME", "XDG_CACHE_HOME", "YSM_HOME"));
        var paths = AssetPaths.discover(game, game.resolve("config"), jar.getPath("assets", "ysm", "builtin"),
            environment, AssetDirectoryPlatform.current(), null);
        var failures = 0;
        var workers = Executors.newFixedThreadPool(2, task -> {
            var thread = new Thread(task, "pack-worker");
            thread.setDaemon(true);
            return thread;
        });
        var system = ModelSystem.openDefault(paths);
        try {
            var start = System.nanoTime();
            var catalog = system.catalog();
            catalog.activate();
            while (catalog.busy()) {
                system.tickCatalog();
                Thread.sleep(50);
            }
            var reload = catalog.reload();
            while (!reload.isDone()) {
                system.tickCatalog();
                Thread.sleep(50);
            }
            var outcome = reload.get();
            System.out.printf("catalog: %s, %d models, %d errors, %s (%.1f s)%n", outcome.status(), outcome.modelCount(),
                outcome.errorCount(), outcome.message(), (System.nanoTime() - start) / 1e9);
            var exportable = PackExporter.exportable(catalog.current());
            var exported = new ArrayList<String>();
            for (var content : exportable)
                exported.add(content.representation().modelId() + " (" + content.representation().containerId() + ")");
            System.out.println("exportable (non-built-in) models: " + exported);
            if (exportable.size() != names.size()) {
                System.out.println("FAIL expected " + names.size() + " exportable models");
                failures++;
            }

            var secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            var pack = game.resolve("ysmguard").resolve("pack").resolve("models" + PackFormat.EXTENSION);
            start = System.nanoTime();
            var result = PackExporter.export(exportable, container -> PackFormat.containerKey(secret, container), pack);
            System.out.printf("export: %d models, %d chunks, %d bytes, file %d bytes (%.1f s)%n", result.containers(),
                result.chunks(), result.bytes(), Files.size(pack), (System.nanoTime() - start) / 1e9);

            var chunks = 0;
            var bytes = 0L;
            try (var library = PackLibrary.open(pack.getParent())) {
                for (var content : exportable) {
                    var identity = content.representation().identity();
                    var table = new ArrayList<>(content.modelFile().getFileView().getAssetView().getChunkTable().values());
                    // Every chunk a client can request: all but the container signature (see PackExporter#export).
                    table.removeIf(chunk -> chunk.type().equals(AssetContainerConstant.VERIFICATION_CHUNK_TYPE));
                    table.sort(Comparator.comparing(ChunkInfo::type));
                    var network = new CountingNetwork(content);
                    var received = new ConcurrentHashMap<String, UniBuffer>();
                    var fetcher = new PackFetcher(network, granted(secret), () -> library, workers,
                        ChunkDecoding::validateStored);
                    start = System.nanoTime();
                    fetcher.fetch(identity, List.copyOf(table), (chunk, data) -> received.put(chunk.type(), data))
                        .get(10, TimeUnit.MINUTES);
                    var seconds = (System.nanoTime() - start) / 1e9;
                    var valid = 0;
                    var exact = 0;
                    var modelBytes = 0L;
                    for (var chunk : table) {
                        var data = received.get(chunk.type());
                        if (data == null)
                            continue;
                        try {
                            ChunkDecoding.validateStored(data, chunk);
                            valid++;
                            modelBytes += chunk.size();
                        } catch (IOException invalid) {
                            System.out.println("FAIL validateStored " + chunk.type() + ": " + invalid);
                        }
                        if (Arrays.equals(bytes(data), content.chunks().readStoredVerifiedBytes(chunk)))
                            exact++;
                    }
                    var ok = valid == table.size() && exact == table.size() && network.calls.get() == 0
                        && received.size() == table.size();
                    System.out.printf("%s %s: %d/%d chunks from the pack pass ChunkDecoding.validateStored, %d byte-exact"
                        + " with readStoredVerifiedBytes, %d bytes, network fetches %d (%.1f s)%n", ok ? "PASS" : "FAIL",
                        identity.modelId(), valid, table.size(), exact, modelBytes, network.calls.get(), seconds);
                    if (!ok)
                        failures++;
                    chunks += valid;
                    bytes += modelBytes;

                    // Another server's key: YSM's validation rejects every decrypted chunk; all come from the network.
                    var otherSecret = secret.clone();
                    otherSecret[0] ^= 1;
                    var fallback = new CountingNetwork(content);
                    var again = new ConcurrentHashMap<String, UniBuffer>();
                    new PackFetcher(fallback, granted(otherSecret), () -> library, workers, ChunkDecoding::validateStored)
                        .fetch(identity, List.copyOf(table), (chunk, data) -> again.put(chunk.type(), data))
                        .get(10, TimeUnit.MINUTES);
                    var fromNetwork = fallback.delivered.get() == table.size() && again.size() == table.size();
                    System.out.printf("%s %s with another server's key: %d/%d chunks fetched from the network%n",
                        fromNetwork ? "PASS" : "FAIL", identity.modelId(), fallback.delivered.get(), table.size());
                    if (!fromNetwork)
                        failures++;
                }
            }
            System.out.println(failures == 0
                ? "PACK ROUND TRIP OK: " + exportable.size() + " models, " + chunks + " chunks, " + bytes
                    + " bytes validated by ChunkDecoding.validateStored"
                : failures + " PACK ROUND TRIP FAILURES");
        } finally {
            system.close();
            workers.shutdownNow();
        }
        System.exit(failures == 0 ? 0 : 1);
    }

    private static PackFetcher.KeySource granted(byte[] secret) {
        return identity -> CompletableFuture.completedFuture(PackFormat.keySpec(PackFormat.containerKey(secret,
            identity.containerId().bytes())));
    }

    /** Stands in for the network transfer: serves what YSM's server would send and counts the calls. */
    private static final class CountingNetwork implements RemoteChunkFetcher {
        private final ModelContent content;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger delivered = new AtomicInteger();

        private CountingNetwork(ModelContent content) {
            this.content = content;
        }

        @Override
        public CompletableFuture<Void> fetch(ModelFileIdentity identity, List<ChunkInfo> chunks,
            ChunkReceiver receiver) {
            calls.incrementAndGet();
            try {
                for (var chunk : chunks) {
                    receiver.accept(chunk, ArrayBuffer.borrow(content.chunks().readStoredVerifiedBytes(chunk)));
                    delivered.incrementAndGet();
                }
                return CompletableFuture.completedFuture(null);
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
    }

    private static byte[] bytes(UniBuffer buffer) {
        var nio = buffer.nio();
        var out = new byte[nio.remaining()];
        nio.get(out);
        return out;
    }

    private static void copy(Path source, Path target) throws IOException {
        try (var files = Files.walk(source)) {
            for (var file : (Iterable<Path>)files::iterator) {
                var copy = target.resolve(source.relativize(file).toString());
                if (Files.isDirectory(file))
                    Files.createDirectories(copy);
                else
                    Files.copy(file, copy);
            }
        }
    }
}
