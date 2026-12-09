package com.ysmguard.pack;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The encrypted model pack ({@code *.ysmpack}): the stored bytes of YSM model chunks exported by the server and
 * shipped with the client modpack. A client can only decrypt a model's chunks with the per-container key the server
 * grants at runtime (pure Java, no Minecraft or YSM types).
 * <pre>
 * header  "YGPK" | u16 version (1) | u16 reserved (0) | u32 entries | u64 index bytes | SHA-256(index):32
 * index   entry*: containerId:32 | u16 n + modelId (UTF-8) | u16 n + chunk type (UTF-8) | u32 stored size | u64 data offset
 * data    AES-256-CTR(key_c, iv_chunk) of each chunk's stored bytes, at its (absolute) data offset
 * </pre>
 * {@code key_c = HMAC-SHA256(server secret, "ysmguard-pack-v1" || containerId)};
 * {@code iv_chunk = SHA-256("ysmguard-pack-iv-v1" || containerId || UTF-8 chunk type)[0..16]}. Integers are big-endian.
 * The data is not authenticated here: a client only accepts a decrypted chunk after YSM's own validation against the
 * chunk hash in the server's metadata ({@code ChunkDecoding.validateStored}).
 */
public final class PackFormat {
    public static final String EXTENSION = ".ysmpack";
    public static final short VERSION = 1;
    public static final int CONTAINER_ID_BYTES = 32;
    public static final int KEY_BYTES = 32;
    public static final int HEADER_BYTES = 4 + 2 + 2 + 4 + 8 + 32;
    static final byte[] MAGIC = {'Y', 'G', 'P', 'K'};
    static final int MAX_ENTRIES = 1 << 20;
    static final long MAX_INDEX_BYTES = 64L << 20;
    static final int MAX_STRING_BYTES = 1024;
    private static final byte[] KEY_LABEL = "ysmguard-pack-v1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] IV_LABEL = "ysmguard-pack-iv-v1".getBytes(StandardCharsets.US_ASCII);

    private PackFormat() {}

    /** One chunk of the index. */
    public record Entry(byte[] containerId, String modelId, String type, int size, long offset) {}

    /** {@code key_c}: the key of every chunk of one model container. */
    public static byte[] containerKey(byte[] secret, byte[] containerId) {
        requireContainerId(containerId);
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update(KEY_LABEL);
            mac.update(containerId);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", e);
        }
    }

    /** {@code iv_chunk}: unique per container and chunk type, so no key ever encrypts two chunks from the same counter. */
    public static byte[] chunkIv(byte[] containerId, String type) {
        requireContainerId(containerId);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(IV_LABEL);
            digest.update(containerId);
            digest.update(type.getBytes(StandardCharsets.UTF_8));
            return Arrays.copyOf(digest.digest(), 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /** AES-256-CTR over {@code data[offset, offset + length)} in place; the same call encrypts and decrypts. */
    public static void crypt(SecretKeySpec key, byte[] iv, byte[] data, int offset, int length) {
        try {
            var cipher = Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new IvParameterSpec(iv));
            if (cipher.doFinal(data, offset, length, data, offset) != length)
                throw new IllegalStateException("AES-CTR returned a short block");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-CTR is unavailable", e);
        }
    }

    public static SecretKeySpec keySpec(byte[] key) {
        if (key.length != KEY_BYTES)
            throw new IllegalArgumentException("Pack key must be " + KEY_BYTES + " bytes");
        return new SecretKeySpec(key, "AES");
    }

    /** Serialized index; entries keep their order. */
    static byte[] encodeIndex(List<Entry> entries) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            for (var entry : entries) {
                requireContainerId(entry.containerId());
                out.write(entry.containerId());
                writeString(out, entry.modelId());
                writeString(out, entry.type());
                out.writeInt(entry.size());
                out.writeLong(entry.offset());
            }
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return bytes.toByteArray();
    }

    static byte[] header(int entries, byte[] index) {
        var out = ByteBuffer.allocate(HEADER_BYTES);
        out.put(MAGIC).putShort(VERSION).putShort((short)0).putInt(entries).putLong(index.length).put(sha256(index));
        return out.array();
    }

    /** Index bounds from a header; the index follows the header directly. */
    record Header(int entries, long indexBytes, byte[] indexDigest) {}

    static Header parseHeader(byte[] header, long fileSize) throws IOException {
        var in = ByteBuffer.wrap(header);
        var magic = new byte[MAGIC.length];
        in.get(magic);
        if (!Arrays.equals(magic, MAGIC))
            throw new IOException("Not a ysmguard pack");
        var version = in.getShort();
        if (version != VERSION)
            throw new IOException("Unsupported pack version " + version);
        in.getShort();
        var entries = in.getInt();
        var indexBytes = in.getLong();
        if (entries < 0 || entries > MAX_ENTRIES || indexBytes < 0 || indexBytes > MAX_INDEX_BYTES
            || HEADER_BYTES + indexBytes > fileSize)
            throw new IOException("Pack index out of bounds");
        var digest = new byte[32];
        in.get(digest);
        return new Header(entries, indexBytes, digest);
    }

    /** Parses and checks an index: digest, string bounds, and every chunk inside the data region of the file. */
    static List<Entry> parseIndex(Header header, byte[] index, long fileSize) throws IOException {
        if (!MessageDigest.isEqual(sha256(index), header.indexDigest()))
            throw new IOException("Pack index digest mismatch");
        var in = ByteBuffer.wrap(index);
        var dataStart = HEADER_BYTES + index.length;
        var entries = new ArrayList<Entry>(header.entries());
        try {
            for (var i = 0; i < header.entries(); i++) {
                var containerId = new byte[CONTAINER_ID_BYTES];
                in.get(containerId);
                var modelId = readString(in);
                var type = readString(in);
                var size = in.getInt();
                var offset = in.getLong();
                if (size < 0 || offset < dataStart || offset > fileSize - size)
                    throw new IOException("Pack chunk out of bounds: " + type);
                entries.add(new Entry(containerId, modelId, type, size, offset));
            }
        } catch (java.nio.BufferUnderflowException truncated) {
            throw new IOException("Truncated pack index");
        }
        if (in.hasRemaining())
            throw new IOException("Trailing pack index bytes");
        return entries;
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    static byte[] utf8(String text) {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_STRING_BYTES)
            throw new IllegalArgumentException("Pack string too long: " + text);
        return bytes;
    }

    private static void writeString(DataOutputStream out, String text) throws IOException {
        var bytes = utf8(text);
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static String readString(ByteBuffer in) throws IOException {
        var length = Short.toUnsignedInt(in.getShort());
        if (length > MAX_STRING_BYTES || length > in.remaining())
            throw new IOException("Bad pack string length");
        var bytes = new byte[length];
        in.get(bytes);
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException malformed) {
            throw new IOException("Malformed pack string", malformed);
        }
    }

    private static void requireContainerId(byte[] containerId) {
        if (containerId.length != CONTAINER_ID_BYTES)
            throw new IllegalArgumentException("Container id must be " + CONTAINER_ID_BYTES + " bytes");
    }
}
