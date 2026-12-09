package com.ysmguard.cache;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.spec.SecretKeySpec;

/**
 * Client cache keys, held in memory only. While a connection with a server key is open, that key encrypts every
 * protected cache file written, in all pools alike ({@link CachePolicy}: {@code r} server chunks and metadata,
 * {@code b} bakes, compiled expressions and animation inputs, {@code p} previews), and it is remembered for reading
 * until the game exits. A server key is the durable per-player key HMAC-SHA256(server secret, "cache/v1" + UUID): a
 * protected server sends it after the handshake; in single player the client derives the one its integrated server
 * would send ({@code com.ysmguard.net.LocalCacheKey}). The next connection to that server (or single player with the
 * same {@code config/ysmguard/server-secret.bin} and account) gets the same key and reads the files again. Without such
 * a connection (main menu, servers without ysmguard) files use a random key of this process, so they cannot be read
 * after a restart; such files are marked {@link Key#ephemeral() ephemeral} and deleted at the next start.
 */
public final class CacheKeys {
    /** {@code ephemeral}: the key dies with this process (files written under it are useless afterwards). */
    public record Key(byte[] id, SecretKeySpec spec, boolean ephemeral) {}

    private static final Key PROCESS = create(randomBytes(), true);
    private static final Map<String, Key> KNOWN = new ConcurrentHashMap<>();
    private static volatile Key current = PROCESS;
    private static Object owner;

    static {
        KNOWN.put(hex(PROCESS.id()), PROCESS);
    }

    private CacheKeys() {}

    public static Key forWrite() {
        return current;
    }

    public static Key forRead(byte[] id) {
        return KNOWN.get(hex(id));
    }

    /** Installs the server key of the connection {@code session} (sent by a protected server, or single player's). */
    public static synchronized void begin(byte[] raw, Object session) {
        var key = create(raw, false);
        Arrays.fill(raw, (byte)0);
        KNOWN.put(hex(key.id()), key);
        current = key;
        owner = session;
    }

    /** Reverts writes to the process key when the connection that installed the current key closes. */
    public static synchronized void end(Object session) {
        if (owner == session) {
            current = PROCESS;
            owner = null;
        }
    }

    public static boolean serverKeyActive() {
        return current != PROCESS;
    }

    private static Key create(byte[] raw, boolean ephemeral) {
        if (raw.length != 32)
            throw new IllegalArgumentException("Cache key must be 32 bytes");
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update("ysmguard/cache-key-id".getBytes(StandardCharsets.US_ASCII));
            digest.update(raw);
            return new Key(Arrays.copyOf(digest.digest(), 8), new SecretKeySpec(raw, "AES"), ephemeral);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] randomBytes() {
        var raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        return raw;
    }

    private static String hex(byte[] id) {
        return HexFormat.of().formatHex(id);
    }
}
