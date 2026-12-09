import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.ysmguard.net.Handshake;
import com.ysmguard.pack.PackFetcher;
import com.ysmguard.pack.PackFormat;
import com.ysmguard.pack.PackKeyClient;
import com.ysmguard.pack.PackLibrary;
import com.ysmguard.pack.PackWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Offline checks of the encrypted model pack (pure Java plus YSM's value types, no natives): key and IV derivation
 * against fixed vectors (computed with Python's hmac/hashlib/cryptography), the file format round trip and damage
 * handling, the pack key messages, the client key cache, and the fetcher wrapper against a fake network fetcher.
 */
public class PackTest {
    static final HexFormat HEX = HexFormat.of();
    static final byte[] SECRET = range(0, 32);
    static final ExecutorService WORKERS = Executors.newFixedThreadPool(2, task -> daemon(task, "pack-worker"));
    static final ExecutorService NETWORK = Executors.newSingleThreadExecutor(task -> daemon(task, "fake-network"));
    static int failures;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok)
            failures++;
    }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("ysmguard-pack");
        try {
            derivation();
            messages();
            format(root.resolve("format"));
            damaged(root.resolve("damaged"));
            keyClient();
            fetcher(root.resolve("fetch"));
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                files.sorted(Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
            }
        }
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILURES");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ---- derivation -------------------------------------------------------------------------------------------------

    static void derivation() throws Exception {
        var container = range(32, 64);
        var key = PackFormat.containerKey(SECRET, container);
        check(HEX.formatHex(key).equals("9f85c59cfddfc79c0a973d9a30c5ab80cec263c3d24bd31843556843fed1eed8"),
            "key_c = HMAC-SHA256(secret, \"ysmguard-pack-v1\" || containerId) matches the fixed vector");
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET, "HmacSHA256"));
        mac.update("ysmguard-pack-v1".getBytes(StandardCharsets.US_ASCII));
        check(Arrays.equals(key, mac.doFinal(container)), "key_c matches an independent HMAC computation");
        check(Arrays.equals(key, PackFormat.containerKey(SECRET.clone(), container.clone())), "key_c is stable");
        var otherContainer = container.clone();
        otherContainer[31] ^= 1;
        var otherSecret = SECRET.clone();
        otherSecret[0] ^= 1;
        check(!Arrays.equals(key, PackFormat.containerKey(SECRET, otherContainer))
            && !Arrays.equals(key, PackFormat.containerKey(otherSecret, container)),
            "key_c differs per container and per server secret");
        check(HEX.formatHex(PackFormat.chunkIv(container, "mesh")).equals("0becfb2afc592b3e54fd4f015c5ac1b4")
            && HEX.formatHex(PackFormat.chunkIv(container, "texture/默认")).equals("ab29c9c73720d3e90400fbf50308ba03"),
            "iv_chunk = SHA-256(\"ysmguard-pack-iv-v1\" || containerId || UTF-8 type)[0..16] matches the fixed vectors");
        var data = range(0, 100);
        PackFormat.crypt(PackFormat.keySpec(key), PackFormat.chunkIv(container, "texture/默认"), data, 0, data.length);
        check(HEX.formatHex(data).equals("c2892a796be2c727469ad78f87c063f7f4bb16bdfa93279e52e434c861e612f0aca26079513699c0"
            + "2e19bb74d7523dcb8b40dcfc2e2e920ac552031db265df7298533c37f09e8ffdb3315aa2fc61815153d554a1f35e9efe2bc78d1647"
            + "0de872a30a3e74"), "AES-256-CTR(key_c, iv_chunk) matches the fixed vector");
        PackFormat.crypt(PackFormat.keySpec(key), PackFormat.chunkIv(container, "texture/默认"), data, 0, data.length);
        check(Arrays.equals(data, range(0, 100)), "AES-CTR decrypts in place");
    }

    // ---- messages ---------------------------------------------------------------------------------------------------

    static void messages() throws Exception {
        var server = new Handshake.Server();
        var reply = Handshake.respond(server.hello());
        var serverSession = server.accept(reply.clientHello());
        var clientSession = reply.session();
        var container = range(64, 96);
        var model = "hash:" + "ab".repeat(32);
        var request = Handshake.packKeyRequest(7, model, container);
        var opened = Handshake.open(serverSession, Handshake.seal(clientSession, Handshake.INNER_PACK_KEY_REQUEST,
            request, 0, request.length));
        var parsed = Handshake.parsePackKeyRequest(opened);
        check(parsed.requestId() == 7 && parsed.modelId().equals(model) && Arrays.equals(parsed.containerId(), container),
            "pack key request round trip through the sealed channel");
        var key = range(1, 33);
        var answer = Handshake.packKeyResponse(7, key);
        var granted = Handshake.parsePackKeyResponse(Handshake.open(clientSession, Handshake.seal(serverSession,
            Handshake.INNER_PACK_KEY_RESPONSE, answer, 0, answer.length)));
        check(granted.requestId() == 7 && Arrays.equals(granted.key(), key), "granted response round trip");
        var none = Handshake.packKeyResponse(8, null);
        var denied = Handshake.parsePackKeyResponse(Handshake.open(clientSession, Handshake.seal(serverSession,
            Handshake.INNER_PACK_KEY_RESPONSE, none, 0, none.length)));
        check(denied.requestId() == 8 && denied.key() == null && none.length == 5, "denied response carries no key");
        var full = concat(new byte[] {Handshake.INNER_PACK_KEY_REQUEST}, request);
        check(throwsOn(() -> Handshake.parsePackKeyRequest(Arrays.copyOf(full, full.length - 1)))
            && throwsOn(() -> Handshake.parsePackKeyRequest(concat(full, new byte[] {'x'})))
            && throwsOn(() -> Handshake.parsePackKeyRequest(Arrays.copyOf(full, 10)))
            && throwsOn(() -> Handshake.packKeyRequest(1, "", container))
            && throwsOn(() -> Handshake.packKeyRequest(1, model, new byte[31])),
            "malformed pack key requests rejected");
        var fullAnswer = concat(new byte[] {Handshake.INNER_PACK_KEY_RESPONSE}, answer);
        var badFlag = fullAnswer.clone();
        badFlag[5] = 2;
        check(throwsOn(() -> Handshake.parsePackKeyResponse(Arrays.copyOf(fullAnswer, fullAnswer.length - 1)))
            && throwsOn(() -> Handshake.parsePackKeyResponse(badFlag))
            && throwsOn(() -> Handshake.parsePackKeyResponse(new byte[] {Handshake.INNER_PACK_KEY_RESPONSE, 0, 0, 0, 1, 1}))
            && throwsOn(() -> Handshake.parsePackKeyResponse(new byte[] {Handshake.INNER_PACK_KEY_RESPONSE, 0})),
            "malformed pack key responses rejected");
    }

    // ---- format -----------------------------------------------------------------------------------------------------

    /** A test model: its identity, stored chunk bytes and YSM descriptors (hash = SHA-256 here; see VALID). */
    record Model(ModelFileIdentity identity, Map<String, byte[]> data, Map<String, ChunkInfo> chunks) {
        static Model random(String name, long seed, int... sizes) throws Exception {
            var random = new Random(seed);
            var container = new byte[32];
            random.nextBytes(container);
            var data = new LinkedHashMap<String, byte[]>();
            var chunks = new LinkedHashMap<String, ChunkInfo>();
            for (var i = 0; i < sizes.length; i++) {
                var bytes = new byte[sizes[i]];
                random.nextBytes(bytes);
                var type = "c" + i;
                data.put(type, bytes);
                chunks.put(type, chunk(type, bytes));
            }
            return new Model(new ModelFileIdentity(ModelId.parse("test/" + name), new Hash256(container)), data, chunks);
        }

        byte[] containerId() {
            return identity.containerId().bytes();
        }

        PackWriter.Container container() {
            var list = new ArrayList<PackWriter.Chunk>();
            data.forEach((type, bytes) -> list.add(new PackWriter.Chunk(type, bytes.length, bytes::clone)));
            return new PackWriter.Container(containerId(), identity.modelId().toString(), list);
        }

        List<ChunkInfo> all() {
            return List.copyOf(chunks.values());
        }
    }

    static ChunkInfo chunk(String type, byte[] bytes) throws Exception {
        return new ChunkInfo(type, "none", 0, bytes.length, bytes.length, 0, 0, 0, sha256(bytes));
    }

    static PackWriter.Result write(Path file, byte[] secret, Model... models) throws IOException {
        return PackWriter.write(file, Arrays.stream(models).map(Model::container).toList(),
            container -> PackFormat.containerKey(secret, container));
    }

    static void format(Path dir) throws Exception {
        var a = Model.random("alpha", 1, 1, 100, 70_000);
        var b = Model.random("beta", 2, 5000, 1 << 20);
        var c = Model.random("gamma", 3, 33);
        var file = dir.resolve("models.ysmpack");
        var result = write(file, SECRET, a, b, c);
        check(result.containers() == 3 && result.chunks() == 6 && result.bytes() == 1 + 100 + 70_000 + 5000 + (1 << 20) + 33,
            "writer reports 3 models, 6 chunks, " + result.bytes() + " bytes");
        check(listing(dir).equals(List.of("models.ysmpack")), "atomic write leaves no temp file " + listing(dir));
        var raw = Files.readAllBytes(file);
        check(new String(raw, 0, 4, StandardCharsets.US_ASCII).equals("YGPK") && raw[4] == 0 && raw[5] == 1,
            "header magic YGPK, version 1");
        var leaked = false;
        for (var model : List.of(a, b, c))
            for (var bytes : model.data().values())
                if (bytes.length >= 64)
                    leaked |= indexOf(raw, Arrays.copyOf(bytes, 64)) >= 0;
        check(!leaked, "pack does not contain plaintext chunk bytes");
        try (var library = PackLibrary.open(dir)) {
            check(library.files() == 1 && library.containers() == 3 && library.chunks() == 6, "library indexes 3 models, 6 chunks");
            var ok = true;
            for (var model : List.of(a, b, c)) {
                var key = PackFormat.keySpec(PackFormat.containerKey(SECRET, model.containerId()));
                var stored = library.container(model.containerId());
                ok &= stored.keySet().equals(model.data().keySet());
                for (var entry : model.data().entrySet()) {
                    var slot = stored.get(entry.getKey()).get(0);
                    ok &= slot.modelId().equals(model.identity().modelId().toString()) && slot.size() == entry.getValue().length;
                    var bytes = slot.read();
                    PackFormat.crypt(key, PackFormat.chunkIv(model.containerId(), entry.getKey()), bytes, 0, bytes.length);
                    ok &= Arrays.equals(bytes, entry.getValue());
                }
            }
            check(ok, "every chunk reads back and decrypts to its stored bytes (positional reads)");
            var slot = library.container(a.containerId()).get("c2").get(0);
            var wrong = slot.read();
            PackFormat.crypt(PackFormat.keySpec(PackFormat.containerKey(range(1, 33), a.containerId())),
                PackFormat.chunkIv(a.containerId(), "c2"), wrong, 0, wrong.length);
            check(!Arrays.equals(wrong, a.data().get("c2")), "another server's key does not decrypt");
            check(library.container(new byte[32]).isEmpty(), "unknown container has no entries");
        }
        var b2 = Model.random("beta", 4, 4000);
        write(file, SECRET, a, b2);
        try (var library = PackLibrary.open(dir)) {
            check(library.containers() == 2 && library.container(b.containerId()).isEmpty()
                && library.container(b2.containerId()).containsKey("c0") && listing(dir).equals(List.of("models.ysmpack")),
                "re-export replaces the pack atomically (changed model: old container gone, new one present)");
        }
        // An older second pack with the same container: the newest file's copy comes first.
        var older = dir.resolve("older.ysmpack");
        write(older, SECRET, a);
        Files.setLastModifiedTime(older, FileTime.from(Instant.now().minus(Duration.ofDays(1))));
        try (var library = PackLibrary.open(dir)) {
            var slots = library.container(a.containerId()).get("c0");
            check(library.files() == 2 && slots.size() == 2 && slots.get(0).file().getFileName().toString().equals("models.ysmpack"),
                "several packs: all copies indexed, newest file first");
        }
        var stale = dir.resolve(".models.ysmpack-123.tmp");
        Files.write(stale, new byte[10]);
        write(file, SECRET, a);
        check(!Files.exists(stale), "a stale temp file of a crashed export is removed by the next export");
    }

    static void damaged(Path dir) throws Exception {
        var a = Model.random("alpha", 1, 1, 100, 70_000);
        var good = dir.resolve("good.ysmpack");
        write(good, SECRET, a);
        var raw = Files.readAllBytes(good);
        var index = raw.clone();
        index[PackFormat.HEADER_BYTES + 3] ^= 1;
        Files.write(dir.resolve("index.ysmpack"), index);
        Files.write(dir.resolve("truncated.ysmpack"), Arrays.copyOf(raw, raw.length - 10));
        Files.write(dir.resolve("garbage.ysmpack"), range(0, 200));
        Files.write(dir.resolve("empty.ysmpack"), new byte[0]);
        var version = raw.clone();
        version[5] = 9;
        Files.write(dir.resolve("version.ysmpack"), version);
        Files.write(dir.resolve("notes.txt"), range(0, 10));
        try (var library = PackLibrary.open(dir)) {
            check(library.files() == 1 && library.chunks() == 3,
                "damaged index, truncated data, garbage, empty and unknown-version packs are skipped; the good one is used");
            check(library.container(a.containerId()).get("c0").get(0).file().equals(good), "entries come from the good pack");
        }
        try (var library = PackLibrary.open(dir.resolve("missing"))) {
            check(library.files() == 0 && library.container(a.containerId()).isEmpty(), "missing folder = empty library");
        }
    }

    // ---- key client -------------------------------------------------------------------------------------------------

    static void keyClient() throws Exception {
        var a = Model.random("alpha", 1, 10);
        var b = Model.random("beta", 2, 10);
        var sent = Collections.synchronizedList(new ArrayList<Handshake.PackKeyRequest>());
        var keys = new PackKeyClient(request -> sent.add(Handshake.parsePackKeyRequest(
            concat(new byte[] {Handshake.INNER_PACK_KEY_REQUEST}, request))), Duration.ofMillis(300), Duration.ofMillis(200));
        var first = keys.key(a.identity());
        var second = keys.key(a.identity());
        check(sent.size() == 1 && first == second && !first.isDone(), "concurrent fetches of one container share one request");
        var request = sent.get(0);
        check(request.modelId().equals("test/alpha") && Arrays.equals(request.containerId(), a.containerId()),
            "request names the model and container");
        var raw = range(5, 37);
        keys.accept(request.requestId(), raw);
        check(first.isDone() && Arrays.equals(first.join().getEncoded(), range(5, 37)), "granted key delivered");
        check(Arrays.equals(raw, new byte[32]), "received key bytes are wiped");
        check(keys.key(a.identity()).join() != null && sent.size() == 1, "granted key cached for the connection");
        var deniedFuture = keys.key(b.identity());
        keys.accept(sent.get(1).requestId(), null);
        check(deniedFuture.join() == null, "denied request completes with no key");
        check(keys.key(b.identity()).join() == null && sent.size() == 2, "a fresh denial is remembered briefly");
        Thread.sleep(250);
        var retry = keys.key(b.identity());
        check(sent.size() == 3 && !retry.isDone(), "after the denial memory a new fetch asks again (policy may change)");
        var start = System.nanoTime();
        check(throwsOn(() -> retry.get(5, TimeUnit.SECONDS)) && retry.isCompletedExceptionally()
            && (System.nanoTime() - start) / 1_000_000 >= 200, "unanswered request times out");
        keys.accept(sent.get(2).requestId(), range(40, 72));
        var late = keys.key(b.identity());
        check(sent.size() == 3 && late.isDone() && Arrays.equals(late.join().getEncoded(), range(40, 72)),
            "a grant arriving after the timeout is kept for the next fetch");
        var c = Model.random("gamma", 3, 10);
        var waiting = keys.key(c.identity());
        keys.close();
        check(waiting.join() == null, "disconnect answers waiting requests with no key");
        var count = sent.size();
        check(keys.key(a.identity()).join() == null && sent.size() == count, "after disconnect: no keys, no requests");
        keys.accept(sent.get(count - 1).requestId(), range(0, 32));
        var broken = new PackKeyClient(r -> {
            throw new IllegalStateException("connection gone");
        });
        check(broken.key(a.identity()).join() == null, "a request that cannot be sent yields no key");
        PackKeyClient.begin(broken);
        check(PackKeyClient.current() == broken, "current connection's keys registered");
        PackKeyClient.end(new PackKeyClient(r -> {}));
        check(PackKeyClient.current() == broken, "another connection's end leaves the current keys");
        PackKeyClient.end(broken);
        check(PackKeyClient.current() == null, "disconnect unregisters the keys");
    }

    // ---- fetcher ----------------------------------------------------------------------------------------------------

    /** YSM's ChunkDecoding.validateStored, as far as these test descriptors go: stored size and hash. */
    static final PackFetcher.Validator VALID = (stored, chunk) -> {
        var bytes = bytes(stored);
        if (bytes.length != chunk.size() || !Arrays.equals(sha256(bytes), chunk.hash()))
            throw new IOException("Incorrect chunk data hash: " + chunk.type());
    };

    /** The server side of the network fetcher: delivers from its own copy, like ClientAssetTransfer on its thread. */
    static final class FakeNetwork implements RemoteChunkFetcher {
        final Map<String, byte[]> served = new ConcurrentHashMap<>();
        final List<List<String>> calls = Collections.synchronizedList(new ArrayList<>());
        final List<CompletableFuture<Void>> futures = Collections.synchronizedList(new ArrayList<>());
        volatile boolean deliver = true;
        volatile IOException failure;

        FakeNetwork(Model... models) {
            for (var model : models)
                served.putAll(model.data());
        }

        @Override
        public CompletableFuture<Void> fetch(ModelFileIdentity identity, List<ChunkInfo> chunks, ChunkReceiver receiver) {
            if (chunks.isEmpty())
                throw new IllegalArgumentException("Model action member count is invalid");
            calls.add(chunks.stream().map(ChunkInfo::type).sorted().toList());
            var future = new CompletableFuture<Void>();
            futures.add(future);
            if (failure != null)
                NETWORK.execute(() -> future.completeExceptionally(failure));
            else if (deliver)
                NETWORK.execute(() -> {
                    try {
                        for (var chunk : chunks)
                            receiver.accept(chunk, ArrayBuffer.borrow(served.get(chunk.type()).clone()));
                        future.complete(null);
                    } catch (IOException | RuntimeException rejected) {
                        future.completeExceptionally(rejected);
                    }
                });
            return future;
        }
    }

    /** YSM's receiver: keeps one copy per chunk type (and rejects duplicates), remembers the delivering thread. */
    static final class Collector implements RemoteChunkFetcher.ChunkReceiver {
        final Map<String, byte[]> got = new ConcurrentHashMap<>();
        final Map<String, String> threads = new ConcurrentHashMap<>();
        volatile String reject;

        @Override
        public void accept(ChunkInfo chunk, UniBuffer bytes) throws IOException {
            if (chunk.type().equals(reject))
                throw new IOException("Remote transfer returned an unexpected chunk");
            if (got.putIfAbsent(chunk.type(), bytes(bytes)) != null)
                throw new IOException("Remote transfer returned a chunk more than once: " + chunk.type());
            threads.put(chunk.type(), Thread.currentThread().getName());
        }

        boolean holds(Model model, List<ChunkInfo> chunks) {
            if (got.size() != chunks.size())
                return false;
            for (var chunk : chunks)
                if (!Arrays.equals(got.get(chunk.type()), model.data().get(chunk.type())))
                    return false;
            return true;
        }

        boolean fromPack(String... types) {
            for (var type : types)
                if (!threads.getOrDefault(type, "").startsWith("pack-worker"))
                    return false;
            return true;
        }
    }

    static PackFetcher.KeySource granted(byte[] secret, AtomicInteger requests) {
        return identity -> {
            requests.incrementAndGet();
            return CompletableFuture.completedFuture(PackFormat.keySpec(
                PackFormat.containerKey(secret, identity.containerId().bytes())));
        };
    }

    static PackFetcher fetcher(RemoteChunkFetcher network, PackFetcher.KeySource keys, PackLibrary library) {
        return new PackFetcher(network, keys, () -> library, WORKERS, VALID);
    }

    static void fetcher(Path dir) throws Exception {
        var a = Model.random("alpha", 1, 1, 100, 70_000, 4096);
        var b = Model.random("beta", 2, 5000, 1 << 20);
        var packDir = dir.resolve("pack");
        write(packDir.resolve("models.ysmpack"), SECRET, a, b);
        try (var library = PackLibrary.open(packDir)) {
            // All chunks in the pack, key granted: nothing goes to the network.
            var network = new FakeNetwork(a, b);
            var collector = new Collector();
            var requests = new AtomicInteger();
            fetcher(network, granted(SECRET, requests), library).fetch(a.identity(), a.all(), collector).get(10, TimeUnit.SECONDS);
            check(collector.holds(a, a.all()) && network.calls.isEmpty() && requests.get() == 1
                && collector.fromPack("c0", "c1", "c2", "c3"),
                "all in pack: every chunk decrypted and validated on a pack worker, no network fetch, one key request");

            // Partial: one requested chunk is not in the pack.
            var extraBytes = range(0, 77);
            var extra = chunk("z-extra", extraBytes);
            var withExtra = new Model(a.identity(), new LinkedHashMap<>(a.data()), new LinkedHashMap<>(a.chunks()));
            withExtra.data().put("z-extra", extraBytes);
            withExtra.chunks().put("z-extra", extra);
            network = new FakeNetwork(withExtra);
            collector = new Collector();
            fetcher(network, granted(SECRET, requests), library).fetch(a.identity(), withExtra.all(), collector)
                .get(10, TimeUnit.SECONDS);
            check(collector.holds(withExtra, withExtra.all()) && network.calls.equals(List.of(List.of("z-extra")))
                && collector.fromPack("c0", "c1", "c2", "c3") && !collector.fromPack("z-extra"),
                "partial: pack chunks from the pack, the missing one from the network");

            // Corrupt entry: that chunk alone comes from the network.
            var corruptDir = dir.resolve("corrupt");
            Files.createDirectories(corruptDir);
            var corruptFile = Files.copy(packDir.resolve("models.ysmpack"), corruptDir.resolve("models.ysmpack"));
            var slot = library.container(a.containerId()).get("c2").get(0);
            flip(corruptFile, slot.offset() + 1234);
            try (var corrupt = PackLibrary.open(corruptDir)) {
                network = new FakeNetwork(a);
                collector = new Collector();
                fetcher(network, granted(SECRET, requests), corrupt).fetch(a.identity(), a.all(), collector)
                    .get(10, TimeUnit.SECONDS);
                check(collector.holds(a, a.all()) && network.calls.equals(List.of(List.of("c2")))
                    && collector.fromPack("c0", "c1", "c3"), "corrupt entry: only that chunk from the network");
            }

            // Two packs, the newer copy corrupt: the older valid copy is used.
            var older = corruptDir.resolve("older.ysmpack");
            Files.copy(packDir.resolve("models.ysmpack"), older);
            Files.setLastModifiedTime(older, FileTime.from(Instant.now().minus(Duration.ofDays(1))));
            try (var both = PackLibrary.open(corruptDir)) {
                network = new FakeNetwork(a);
                collector = new Collector();
                fetcher(network, granted(SECRET, requests), both).fetch(a.identity(), a.all(), collector)
                    .get(10, TimeUnit.SECONDS);
                check(both.container(a.containerId()).get("c2").size() == 2 && collector.holds(a, a.all())
                    && network.calls.isEmpty(), "a rejected copy falls through to another pack's valid copy");
            }

            // Another server's pack (wrong key): every chunk fails validation and comes from the network.
            network = new FakeNetwork(a);
            collector = new Collector();
            fetcher(network, granted(range(1, 33), requests), library).fetch(a.identity(), a.all(), collector)
                .get(10, TimeUnit.SECONDS);
            check(collector.holds(a, a.all()) && network.calls.equals(List.of(List.of("c0", "c1", "c2", "c3"))),
                "wrong key: nothing passes validation, all chunks from the network");

            // Key denied: all from the network.
            network = new FakeNetwork(a);
            collector = new Collector();
            fetcher(network, identity -> CompletableFuture.completedFuture(null), library).fetch(a.identity(), a.all(),
                collector).get(10, TimeUnit.SECONDS);
            check(collector.holds(a, a.all()) && network.calls.equals(List.of(List.of("c0", "c1", "c2", "c3")))
                && !collector.fromPack("c0"), "key denied: all chunks from the network");

            // Key request times out (real key client, server never answers).
            network = new FakeNetwork(a);
            collector = new Collector();
            var silent = new PackKeyClient(request -> {}, Duration.ofMillis(200), Duration.ofSeconds(5));
            var start = System.nanoTime();
            fetcher(network, silent::key, library).fetch(a.identity(), a.all(), collector).get(10, TimeUnit.SECONDS);
            check(collector.holds(a, a.all()) && network.calls.size() == 1 && (System.nanoTime() - start) >= 200_000_000L,
                "key timeout: all chunks from the network after the timeout");

            // Container not in any pack: straight to the network, no key request.
            var unknown = Model.random("delta", 9, 300, 400);
            network = new FakeNetwork(unknown);
            collector = new Collector();
            var before = requests.get();
            fetcher(network, granted(SECRET, requests), library).fetch(unknown.identity(), unknown.all(), collector)
                .get(10, TimeUnit.SECONDS);
            check(collector.holds(unknown, unknown.all()) && network.calls.equals(List.of(List.of("c0", "c1")))
                && requests.get() == before, "container not in the pack: whole list to the network, no key request");

            // Network failure fails the fetch.
            network = new FakeNetwork(a);
            network.failure = new IOException("boom");
            var failed = fetcher(network, identity -> CompletableFuture.completedFuture(null), library)
                .fetch(a.identity(), a.all(), new Collector());
            check(causeMessage(failed).equals("boom"), "a network failure fails the fetch");

            // Receiver rejects a pack chunk: the fetch fails like a rejected transfer.
            collector = new Collector();
            collector.reject = "c1";
            network = new FakeNetwork(a);
            var rejected = fetcher(network, granted(SECRET, requests), library).fetch(a.identity(), a.all(), collector);
            check(causeMessage(rejected).contains("unexpected chunk") && network.calls.isEmpty(),
                "receiver rejection fails the fetch");

            // Cancellation while the key is pending: the started network part is cancelled, the pack part never runs.
            network = new FakeNetwork(withExtra);
            network.deliver = false;
            collector = new Collector();
            var key = new CompletableFuture<SecretKeySpec>();
            var result = fetcher(network, identity -> key, library).fetch(a.identity(), withExtra.all(), collector);
            result.cancel(false);
            key.complete(PackFormat.keySpec(PackFormat.containerKey(SECRET, a.containerId())));
            Thread.sleep(200);
            check(network.futures.size() == 1 && network.futures.get(0).isCancelled() && collector.got.isEmpty()
                && network.calls.size() == 1, "cancellation cancels the network part; no pack work after it");

            // Cancellation after the key was denied: the network part (started late) is cancelled too.
            var late = new FakeNetwork(a);
            late.deliver = false;
            var denial = new CompletableFuture<SecretKeySpec>();
            result = fetcher(late, identity -> denial, library).fetch(a.identity(), a.all(), new Collector());
            denial.complete(null);
            waitFor(() -> late.futures.size() == 1);
            result.cancel(false);
            waitFor(() -> late.futures.get(0).isCancelled());
            check(late.futures.get(0).isCancelled() && result.isCancelled(),
                "cancellation propagates to a network part started after the denial");

            // A network part completes only the network share: the fetch waits for the pack part too.
            var split = new FakeNetwork(withExtra);
            var slowKey = new CompletableFuture<SecretKeySpec>();
            collector = new Collector();
            result = fetcher(split, identity -> slowKey, library).fetch(a.identity(), withExtra.all(), collector);
            waitFor(() -> split.futures.size() == 1 && split.futures.get(0).isDone());
            var earlyDone = result.isDone();
            slowKey.complete(PackFormat.keySpec(PackFormat.containerKey(SECRET, a.containerId())));
            result.get(10, TimeUnit.SECONDS);
            check(!earlyDone && split.futures.get(0).isDone() && collector.holds(withExtra, withExtra.all()),
                "the fetch completes when both parts are done");
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    interface Action {
        void run() throws Exception;
    }

    interface Condition {
        boolean holds();
    }

    static boolean throwsOn(Action action) {
        try {
            action.run();
            return false;
        } catch (Exception expected) {
            return true;
        }
    }

    static void waitFor(Condition condition) throws InterruptedException {
        for (var i = 0; i < 500 && !condition.holds(); i++)
            Thread.sleep(10);
    }

    static String causeMessage(CompletableFuture<Void> future) {
        try {
            future.get(10, TimeUnit.SECONDS);
            return "completed";
        } catch (ExecutionException failure) {
            return String.valueOf(failure.getCause().getMessage());
        } catch (CancellationException | InterruptedException | TimeoutException other) {
            return other.toString();
        }
    }

    static void flip(Path file, long position) throws IOException {
        try (var channel = java.nio.channels.FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            var one = ByteBuffer.allocate(1);
            channel.read(one, position);
            one.flip();
            var value = (byte)(one.get() ^ 0x40);
            channel.write(ByteBuffer.wrap(new byte[] {value}), position);
        }
    }

    static List<String> listing(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    static byte[] bytes(UniBuffer buffer) {
        var nio = buffer.nio();
        var out = new byte[nio.remaining()];
        nio.get(out);
        return out;
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] range(int from, int to) {
        var out = new byte[to - from];
        for (var i = 0; i < out.length; i++)
            out[i] = (byte)(from + i);
        return out;
    }

    static byte[] concat(byte[] a, byte[] b) {
        var out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (var i = 0; i + needle.length <= haystack.length; i++) {
            for (var j = 0; j < needle.length; j++)
                if (haystack[i + j] != needle[j])
                    continue outer;
            return i;
        }
        return -1;
    }

    static Thread daemon(Runnable task, String name) {
        var thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }
}
