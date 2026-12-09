package com.ysmguard.cache;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Which YSM client cache files hold model content, and the start-up cleanup of files nobody can read any more.
 *
 * <p>YSM keeps every cache object at {@code <cache>/f/<pool>/<16 hex digits>}, staged at
 * {@code <cache>/f/<pool>/s/<same name>} and published by an atomic rename. {@code <cache>} is a directory named
 * {@code cache} (the local {@code ysm/cache} and every global cache root are). Protected pools: {@code r} (server model
 * metadata and chunks: meshes, textures, animations, sounds), {@code b} (baked geometry with the source mesh, animation
 * inputs, compiled expressions) and {@code p} (previews). Pool {@code c} holds conversions of the player's own local
 * model files and stays plain, as do YSM's SQLite indexes, guards and probe files.
 *
 * <p>The three protected pools are encrypted alike, under the key {@link CacheKeys#forWrite()} returns when the file is
 * created: the durable per-player key of a protected server, or in single player of the integrated server, while such
 * a connection is open (the purge keeps those files; the next connection with the same key reads them), else the
 * process key (main menu, servers without ysmguard), whose files the purge deletes at the next start.
 */
public final class CachePolicy {
    static final Set<String> POOLS = Set.of("r", "b", "p");
    /** Regions of the cache layout before YSM's storage module (ysmguard 1.0.0); the current YSM never reads them. */
    static final Set<String> LEGACY_REGIONS = Set.of("remote", "bake", "previews");
    private static final Logger LOG = LoggerFactory.getLogger(CachePolicy.class);
    private static final Pattern OBJECT = Pattern.compile("[0-9a-f]{16}");
    private static final Pattern LEGACY_OBJECT =
        Pattern.compile(".+\\.(bin|ysm-cache|image)(\\.(tmp|corrupt)-[0-9a-fA-F-]{36})?");
    /** A staging file this old is debris of a crashed writer, never one some live process is still writing. */
    private static final Duration STAGING_GRACE = Duration.ofHours(1);
    private static final Set<Path> PURGED = ConcurrentHashMap.newKeySet();

    private CachePolicy() {}

    /** A cache object of a protected pool, published or staged. */
    public static boolean protectedObject(Path file) {
        var name = file.getFileName();
        if (name == null || !OBJECT.matcher(name.toString()).matches())
            return false;
        var pool = file.getParent();
        if (pool != null && "s".equals(name(pool)))
            pool = pool.getParent();
        if (pool == null || !POOLS.contains(name(pool)))
            return false;
        var layout = pool.getParent();
        if (layout == null || !"f".equals(name(layout)))
            return false;
        var root = layout.getParent();
        return root != null && "cache".equals(name(root));
    }

    public static boolean protectedFile(Path directory, String name) {
        return protectedObject(directory.resolve(name));
    }

    private static String name(Path path) {
        var name = path.getFileName();
        return name == null ? "" : name.toString();
    }

    /**
     * Once per cache root and process, before YSM uses it: deletes protected objects that no later connection can read
     * (plaintext ones, those written under a dead process key) and staging debris of that kind; with {@code legacy} also
     * every object of the pre-storage-module layout. YSM treats a deleted object as a cache miss.
     */
    public static int purge(Path cacheRoot, boolean legacy) {
        var root = cacheRoot.toAbsolutePath().normalize();
        if (!PURGED.add(root))
            return 0;
        var removed = 0;
        var staleBefore = Instant.now().minus(STAGING_GRACE);
        for (var pool : POOLS) {
            var published = root.resolve("f").resolve(pool);
            removed += purgeObjects(published, null);
            removed += purgeObjects(published.resolve("s"), staleBefore);
        }
        if (legacy)
            for (var region : LEGACY_REGIONS)
                removed += purgeLegacy(root.resolve(region));
        if (removed > 0)
            LOG.info("ysmguard: removed {} unreadable or unencrypted YSM cache files from {}", removed, root);
        return removed;
    }

    private static int purgeObjects(Path directory, Instant staleBefore) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            return 0;
        var removed = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (var file : files) {
                if (!OBJECT.matcher(file.getFileName().toString()).matches()
                    || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || durable(file))
                    continue;
                if (staleBefore != null && Files.getLastModifiedTime(file).toInstant().isAfter(staleBefore))
                    continue;
                removed += delete(file);
            }
        } catch (IOException | RuntimeException failure) {
            LOG.warn("ysmguard: could not scan {}: {}", directory, failure.toString());
        }
        return removed;
    }

    private static int purgeLegacy(Path region) {
        if (!Files.isDirectory(region, LinkOption.NOFOLLOW_LINKS))
            return 0;
        var removed = 0;
        try (Stream<Path> files = Files.walk(region)) {
            for (var file : (Iterable<Path>)files::iterator) {
                if (LEGACY_OBJECT.matcher(file.getFileName().toString()).matches()
                    && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    removed += delete(file);
            }
        } catch (IOException | RuntimeException failure) {
            LOG.warn("ysmguard: could not scan {}: {}", region, failure.toString());
        }
        return removed;
    }

    private static int delete(Path file) {
        try {
            return Files.deleteIfExists(file) ? 1 : 0;
        } catch (IOException busy) {
            LOG.warn("ysmguard: could not delete YSM cache file {}: {}", file, busy.toString());
            return 0;
        }
    }

    /** Written under a server key; see {@link EncryptedFileChannel#durable}. */
    private static boolean durable(Path file) {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            var head = ByteBuffer.allocate(EncryptedFileChannel.HEADER);
            while (head.hasRemaining() && channel.read(head) > 0) {
            }
            return !head.hasRemaining() && EncryptedFileChannel.durable(head.array());
        } catch (IOException unreadable) {
            // Leave files the scan cannot open (locked by another process) to YSM's own validation.
            return true;
        }
    }
}
