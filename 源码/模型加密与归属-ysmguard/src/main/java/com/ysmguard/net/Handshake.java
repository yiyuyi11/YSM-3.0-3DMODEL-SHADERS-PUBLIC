package com.ysmguard.net;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Arrays;

/**
 * Wire messages of the {@code ysmguard:v1} channel (pure Java, no Minecraft types):
 * <pre>
 * HELLO        S→C  [1][version][u16 len][server X25519 public (X.509)][salt:32]
 * CLIENT_HELLO C→S  [2][version][u16 len][client X25519 public (X.509)]
 * SEALED       both [3][counter:8][AES-256-GCM([inner type][inner bytes]) + tag:16]
 * </pre>
 * Inner types: 1 = one YSM frame (the payload of YSM's own channel), 2 = per-player cache key (32 bytes, S→C),
 * 3 = pack key request (C→S), 4 = pack key response (S→C); see {@link #packKeyRequest} and {@link #packKeyResponse}.
 * A client only sends 3 to a server that registered the {@code ysmguard:pack} channel ({@link GuardNet#remoteHasPack};
 * a 1.1.0 server would close the connection on an unknown inner type); the server answers each request with one 4.
 */
public final class Handshake {
    public static final byte HELLO = 1;
    public static final byte CLIENT_HELLO = 2;
    public static final byte SEALED = 3;
    public static final byte VERSION = 1;
    public static final byte INNER_YSM = 1;
    public static final byte INNER_CACHE_KEY = 2;
    public static final byte INNER_PACK_KEY_REQUEST = 3;
    public static final byte INNER_PACK_KEY_RESPONSE = 4;
    static final int SALT_BYTES = 32;
    static final int CONTAINER_ID_BYTES = 32;
    static final int PACK_KEY_BYTES = 32;
    static final int MAX_MODEL_ID_BYTES = 255;

    private Handshake() {}

    /** Server half: created when the server decides to protect a connection. */
    public static final class Server {
        private final KeyPair pair = GuardCrypto.newKeyPair();
        private final byte[] salt = GuardCrypto.random(SALT_BYTES);
        private final byte[] encodedPublic = GuardCrypto.encodePublic(pair);

        public byte[] hello() {
            var out = ByteBuffer.allocate(2 + 2 + encodedPublic.length + SALT_BYTES);
            out.put(HELLO).put(VERSION).putShort((short)encodedPublic.length).put(encodedPublic).put(salt);
            return out.array();
        }

        public GuardCrypto.Session accept(byte[] clientHello) throws GeneralSecurityException {
            var in = ByteBuffer.wrap(clientHello);
            if (in.remaining() < 4 || in.get() != CLIENT_HELLO || in.get() != VERSION)
                throw new GeneralSecurityException("Bad client hello");
            var clientPublic = readKey(in);
            if (in.hasRemaining())
                throw new GeneralSecurityException("Trailing client hello bytes");
            return GuardCrypto.deriveSession(true, pair.getPrivate(), clientPublic, salt, encodedPublic, clientPublic);
        }
    }

    public record ClientReply(byte[] clientHello, GuardCrypto.Session session) {}

    /** Client half: answers one HELLO with a fresh key pair. */
    public static ClientReply respond(byte[] hello) throws GeneralSecurityException {
        var in = ByteBuffer.wrap(hello);
        if (in.remaining() < 4 || in.get() != HELLO || in.get() != VERSION)
            throw new GeneralSecurityException("Bad server hello");
        var serverPublic = readKey(in);
        if (in.remaining() != SALT_BYTES)
            throw new GeneralSecurityException("Bad server hello salt");
        var salt = new byte[SALT_BYTES];
        in.get(salt);
        var pair = GuardCrypto.newKeyPair();
        var encoded = GuardCrypto.encodePublic(pair);
        var session = GuardCrypto.deriveSession(false, pair.getPrivate(), serverPublic, salt, serverPublic, encoded);
        var out = ByteBuffer.allocate(2 + 2 + encoded.length);
        out.put(CLIENT_HELLO).put(VERSION).putShort((short)encoded.length).put(encoded);
        return new ClientReply(out.array(), session);
    }

    private static byte[] readKey(ByteBuffer in) throws GeneralSecurityException {
        var length = Short.toUnsignedInt(in.getShort());
        if (length == 0 || length > in.remaining())
            throw new GeneralSecurityException("Bad key length");
        var key = new byte[length];
        in.get(key);
        return key;
    }

    /** {@code [inner type][bytes]} sealed into one record. */
    public static byte[] seal(GuardCrypto.Session session, byte innerType, byte[] data, int offset, int length)
        throws GeneralSecurityException {
        var inner = new byte[1 + length];
        inner[0] = innerType;
        System.arraycopy(data, offset, inner, 1, length);
        try {
            return session.seal(SEALED, inner, 0, inner.length);
        } finally {
            Arrays.fill(inner, (byte)0);
        }
    }

    /** Opens a SEALED record into {@code [inner type][bytes]}. */
    public static byte[] open(GuardCrypto.Session session, byte[] record) throws GeneralSecurityException {
        if (record.length == 0 || record[0] != SEALED)
            throw new GeneralSecurityException("Not a sealed record");
        var inner = session.open(record);
        if (inner.length == 0)
            throw new GeneralSecurityException("Empty sealed record");
        return inner;
    }

    /** A client's request for the pack key of one model container. */
    public record PackKeyRequest(int requestId, String modelId, byte[] containerId) {}

    /** The server's answer; {@code key} is null when the request was denied. */
    public record PackKeyResponse(int requestId, byte[] key) {}

    /** Inner bytes of a pack key request: {@code [request id:4][containerId:32][u8 n][modelId, ASCII]}. */
    public static byte[] packKeyRequest(int requestId, String modelId, byte[] containerId) {
        var id = modelId.getBytes(StandardCharsets.US_ASCII);
        if (containerId.length != CONTAINER_ID_BYTES || id.length == 0 || id.length > MAX_MODEL_ID_BYTES)
            throw new IllegalArgumentException("Bad pack key request");
        return ByteBuffer.allocate(4 + CONTAINER_ID_BYTES + 1 + id.length).putInt(requestId).put(containerId)
            .put((byte)id.length).put(id).array();
    }

    /** Parses an opened record {@code [INNER_PACK_KEY_REQUEST][request]}. */
    public static PackKeyRequest parsePackKeyRequest(byte[] inner) {
        try {
            var in = ByteBuffer.wrap(inner);
            if (in.get() != INNER_PACK_KEY_REQUEST)
                throw new IllegalArgumentException("Not a pack key request");
            var requestId = in.getInt();
            var containerId = new byte[CONTAINER_ID_BYTES];
            in.get(containerId);
            var length = Byte.toUnsignedInt(in.get());
            if (length == 0 || length != in.remaining())
                throw new IllegalArgumentException("Bad pack key request length");
            var id = new byte[length];
            in.get(id);
            for (var b : id)
                if (b < 0x21 || b > 0x7e)
                    throw new IllegalArgumentException("Bad model id in pack key request");
            return new PackKeyRequest(requestId, new String(id, StandardCharsets.US_ASCII), containerId);
        } catch (BufferUnderflowException truncated) {
            throw new IllegalArgumentException("Truncated pack key request");
        }
    }

    /** Inner bytes of a pack key response: {@code [request id:4][1][key:32]} granted, {@code [request id:4][0]} denied. */
    public static byte[] packKeyResponse(int requestId, byte[] key) {
        if (key == null)
            return ByteBuffer.allocate(5).putInt(requestId).put((byte)0).array();
        if (key.length != PACK_KEY_BYTES)
            throw new IllegalArgumentException("Bad pack key");
        return ByteBuffer.allocate(5 + PACK_KEY_BYTES).putInt(requestId).put((byte)1).put(key).array();
    }

    /** Parses an opened record {@code [INNER_PACK_KEY_RESPONSE][response]}; the caller wipes {@code inner}. */
    public static PackKeyResponse parsePackKeyResponse(byte[] inner) {
        var granted = inner.length == 1 + 5 + PACK_KEY_BYTES && inner[5] == 1;
        if (inner[0] != INNER_PACK_KEY_RESPONSE || !granted && (inner.length != 1 + 5 || inner[5] != 0))
            throw new IllegalArgumentException("Bad pack key response");
        var requestId = ByteBuffer.wrap(inner, 1, 4).getInt();
        return new PackKeyResponse(requestId, granted ? Arrays.copyOfRange(inner, 6, 6 + PACK_KEY_BYTES) : null);
    }
}
