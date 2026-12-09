import com.ysmguard.cache.CacheKeys;
import com.ysmguard.cache.CachePolicy;
import com.ysmguard.cache.EncryptedFileChannel;
import com.ysmguard.net.Handshake;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Random;

/** Offline checks of the pure-Java parts: handshake + record protection, encrypted cache channel, cache path policy. */
public class CryptoTest {
    static int failures;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok)
            failures++;
    }

    public static void main(String[] args) throws Exception {
        handshake();
        cacheChannel();
        policy();
        purge();
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILURES");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void handshake() throws Exception {
        var server = new Handshake.Server();
        var reply = Handshake.respond(server.hello());
        var serverSession = server.accept(reply.clientHello());
        var clientSession = reply.session();
        var frame = new byte[30 * 1024 + 14];
        new Random(1).nextBytes(frame);
        for (var i = 0; i < 3; i++) {
            var sealed = Handshake.seal(serverSession, Handshake.INNER_YSM, frame, 0, frame.length);
            var opened = Handshake.open(clientSession, sealed);
            check(opened[0] == Handshake.INNER_YSM && Arrays.equals(Arrays.copyOfRange(opened, 1, opened.length), frame),
                "S2C record " + i + " round trip (" + sealed.length + " bytes on the wire)");
        }
        var up = Handshake.seal(clientSession, Handshake.INNER_YSM, frame, 0, frame.length);
        check(up.length <= 32767, "largest YSM frame + sealing fits Minecraft's 32767-byte serverbound limit");
        check(Arrays.equals(Arrays.copyOfRange(Handshake.open(serverSession, up), 1, frame.length + 1), frame),
            "C2S record round trip");
        var plainProbe = Arrays.copyOf(frame, 64);
        check(indexOf(up, plainProbe) < 0, "ciphertext does not contain the plaintext");
        var replay = Handshake.seal(serverSession, Handshake.INNER_YSM, frame, 0, 100);
        Handshake.open(clientSession, replay);
        check(throwsOn(() -> Handshake.open(clientSession, replay)), "replayed record rejected");
        var forged = Handshake.seal(serverSession, Handshake.INNER_YSM, frame, 0, 100);
        forged[20] ^= 1;
        check(throwsOn(() -> Handshake.open(clientSession, forged)), "modified record rejected");
        var other = new Handshake.Server();
        var otherReply = Handshake.respond(other.hello());
        var wrongKey = Handshake.seal(otherReply.session(), Handshake.INNER_YSM, frame, 0, 100);
        check(throwsOn(() -> Handshake.open(serverSession, wrongKey)), "record from another session rejected");
    }

    static void cacheChannel() throws Exception {
        var dir = Files.createTempDirectory("ysmguard-test").resolve("ysm/cache/f/r");
        Files.createDirectories(dir.resolve("s"));
        var file = dir.resolve("0000000000000001");
        var data = new byte[300_017];
        new Random(2).nextBytes(data);
        try (var channel = EncryptedFileChannel.open(open(file, true), true)) {
            channel.write(ByteBuffer.wrap(data, 0, 100_000));
            channel.write(ByteBuffer.wrap(data, 100_000, data.length - 100_000));
            check(channel.size() == data.length, "logical size after write");
        }
        var raw = Files.readAllBytes(file);
        check(raw.length == data.length + EncryptedFileChannel.HEADER, "physical size = header + data");
        check(Arrays.equals(Arrays.copyOf(raw, 4), EncryptedFileChannel.MAGIC), "file starts with YGC1");
        check(indexOf(raw, Arrays.copyOfRange(data, 5000, 5064)) < 0, "file does not contain the plaintext");
        try (var channel = EncryptedFileChannel.open(open(file, false), false)) {
            var all = ByteBuffer.allocate(data.length);
            while (all.hasRemaining() && channel.read(all) > 0) {
            }
            check(Arrays.equals(all.array(), data), "sequential read decrypts");
            var random = new Random(3);
            var ok = true;
            for (var i = 0; i < 200; i++) {
                var at = random.nextInt(data.length);
                var len = Math.min(random.nextInt(70_000) + 1, data.length - at);
                var part = ByteBuffer.allocateDirect(len);
                channel.position(at);
                while (part.hasRemaining() && channel.read(part) > 0) {
                }
                part.flip();
                var got = new byte[len];
                part.get(got);
                ok &= Arrays.equals(got, Arrays.copyOfRange(data, at, at + len));
            }
            check(ok, "200 random-offset reads (direct buffers, unaligned) decrypt");
            var out = new java.io.ByteArrayOutputStream();
            channel.transferTo(1234, 50_000, Channels.newChannel(out));
            check(Arrays.equals(out.toByteArray(), Arrays.copyOfRange(data, 1234, 51_234)), "transferTo decrypts");
            channel.position(data.length);
            check(channel.read(ByteBuffer.allocate(10)) == -1, "EOF at logical size");
        }
        // Inputs.newInputStream path used by CacheFile.readAllBytes
        try (var channel = EncryptedFileChannel.open(open(file, false), false)) {
            check(Arrays.equals(Channels.newInputStream(channel).readAllBytes(), data), "stream read decrypts");
        }
        check(!EncryptedFileChannel.durable(Arrays.copyOf(raw, EncryptedFileChannel.HEADER)),
            "file written without a server connection is marked ephemeral");
        var plain = dir.resolve("0000000000000002");
        Files.write(plain, data);
        try (var channel = EncryptedFileChannel.open(open(plain, false), false)) {
            check(channel.size() == 0 && channel.read(ByteBuffer.allocate(16)) == -1,
                "pre-existing plaintext file reads as empty (cache miss)");
        }
        // A file written under a server key reads as empty once that key is unknown: simulate by a foreign key id.
        var foreign = dir.resolve("0000000000000003");
        var bytes = Files.readAllBytes(file);
        bytes[8] ^= 0x55;
        Files.write(foreign, bytes);
        try (var channel = EncryptedFileChannel.open(open(foreign, false), false)) {
            check(channel.size() == 0, "file under an unknown key reads as empty");
        }
        // YSM's staging cycle under a server key (AtomicSharedCache.reserve/publish, CacheFile): create the staging
        // file exclusively, write through outputStream (position 0 + truncate 0), validate by reading the same channel
        // back, force, rename into the pool, then read the published file through a fresh read-only channel.
        var serverKey = new byte[32];
        new Random(4).nextBytes(serverKey);
        var token = new Object();
        CacheKeys.begin(serverKey.clone(), token);
        var staged = dir.resolve("s/0000000000000004");
        try (var channel = EncryptedFileChannel.open(FileChannel.open(staged, StandardOpenOption.READ,
            StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW), true)) {
            channel.position(0);
            channel.truncate(0);
            var out = Channels.newOutputStream(channel);
            out.write(data, 0, 70_000);
            out.write(data, 70_000, 30_000);
            channel.position(0);
            check(Arrays.equals(Channels.newInputStream(channel).readNBytes(100_000), Arrays.copyOf(data, 100_000))
                && channel.size() == 100_000, "staging channel validates by reading itself back");
            channel.force(true);
        }
        CacheKeys.end(token);
        check(!CacheKeys.serverKeyActive(), "disconnect reverts to the process key");
        var published = Files.move(staged, dir.resolve("0000000000000004"), StandardCopyOption.ATOMIC_MOVE);
        check(EncryptedFileChannel.durable(Arrays.copyOf(Files.readAllBytes(published), EncryptedFileChannel.HEADER)),
            "file written under a server key is durable");
        try (var channel = EncryptedFileChannel.open(open(published, false), false)) {
            check(channel.size() == 100_000
                && Arrays.equals(Channels.newInputStream(channel).readAllBytes(), Arrays.copyOf(data, 100_000)),
                "published server-key file readable in the same process");
        }
    }

    static void policy() {
        var root = Path.of("/game/ysm/cache");
        check(CachePolicy.protectedFile(root.resolve("f/r/s"), "0123456789abcdef"), "remote object being staged");
        check(CachePolicy.protectedObject(root.resolve("f/r/0123456789abcdef")), "published remote object");
        check(CachePolicy.protectedObject(root.resolve("f/b/fedcba9876543210")), "bake / compiled expression object");
        check(CachePolicy.protectedObject(root.resolve("f/p/s/00000000000000ff")), "preview object being staged");
        check(CachePolicy.protectedObject(Path.of("/home/u/.cache/ysm/cache/f/r/0123456789abcdef")),
            "global cache root (XDG_CACHE_HOME/ysm/cache)");
        check(!CachePolicy.protectedObject(root.resolve("f/c/0123456789abcdef")), "converted local models untouched");
        check(!CachePolicy.protectedObject(root.resolve("f/r/0123456789ABCDEF")), "non-canonical id untouched");
        check(!CachePolicy.protectedObject(root.resolve("f/remote.sqlite")), "SQLite indexes untouched");
        check(!CachePolicy.protectedFile(root.resolve("f"), ".guard"), "directory guard untouched");
        check(!CachePolicy.protectedFile(root, ".ysm-probe-123e4567-e89b-12d3-a456-426614174000"), "probe untouched");
        check(!CachePolicy.protectedObject(root.resolve("remote/ab12/ff-zst.bin")), "old layout no longer wrapped");
        check(!CachePolicy.protectedObject(Path.of("/srv/ysm/models/f/r/0123456789abcdef")), "model sources untouched");
    }

    static void purge() throws Exception {
        var root = Files.createTempDirectory("ysmguard-purge").resolve("ysm/cache");
        Files.createDirectories(root.resolve("f/r/s"));
        Files.createDirectories(root.resolve("f/b"));
        Files.createDirectories(root.resolve("f/p/s"));
        Files.createDirectories(root.resolve("f/c"));
        Files.createDirectories(root.resolve("remote/ab12"));
        Files.createDirectories(root.resolve("remote/locks"));
        Files.createDirectories(root.resolve("bake/geometry-0.1.5-unstable/x"));
        var payload = new byte[4096];
        new Random(5).nextBytes(payload);
        var token = new Object();
        CacheKeys.begin(new byte[32], token);
        var durable = write(root.resolve("f/r/0000000000000010"), payload);
        CacheKeys.end(token);
        var ephemeral = write(root.resolve("f/r/0000000000000011"), payload);
        var plain = Files.write(root.resolve("f/b/0000000000000012"), payload);
        var fresh = Files.write(root.resolve("f/p/s/0000000000000013"), payload);
        var stale = Files.write(root.resolve("f/p/s/0000000000000014"), payload);
        Files.setLastModifiedTime(stale, FileTime.from(Instant.now().minus(Duration.ofHours(2))));
        var converted = Files.write(root.resolve("f/c/0000000000000015"), payload);
        var index = Files.write(root.resolve("f/remote.sqlite"), payload);
        var legacyChunk = Files.write(root.resolve("remote/ab12/ff-zst.bin"), payload);
        var legacyBake = Files.write(root.resolve("bake/geometry-0.1.5-unstable/x/z.geo.ysm-cache"), payload);
        var legacyLock = Files.write(root.resolve("remote/locks/x.lck"), payload);
        var removed = CachePolicy.purge(root, true);
        check(Files.exists(durable) && Files.exists(converted) && Files.exists(index) && Files.exists(fresh)
            && Files.exists(legacyLock), "purge keeps server-key objects, converted objects, indexes, fresh staging");
        check(!Files.exists(ephemeral) && !Files.exists(plain) && !Files.exists(stale),
            "purge removes process-key objects, plaintext objects and stale plaintext staging");
        check(!Files.exists(legacyChunk) && !Files.exists(legacyBake), "purge removes the dead pre-storage layout");
        check(removed == 5, "purge count " + removed);
        write(root.resolve("f/r/0000000000000016"), payload);
        check(CachePolicy.purge(root, true) == 0 && Files.exists(root.resolve("f/r/0000000000000016")),
            "a root is purged once per process");
    }

    static Path write(Path file, byte[] data) throws Exception {
        try (var channel = EncryptedFileChannel.open(open(file, true), true)) {
            channel.write(ByteBuffer.wrap(data));
        }
        return file;
    }

    static FileChannel open(Path file, boolean write) throws Exception {
        return write ? FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE,
            StandardOpenOption.CREATE) : FileChannel.open(file, StandardOpenOption.READ);
    }

    interface Action {
        void run() throws Exception;
    }

    static boolean throwsOn(Action action) {
        try {
            action.run();
            return false;
        } catch (Exception expected) {
            return true;
        }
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
}
