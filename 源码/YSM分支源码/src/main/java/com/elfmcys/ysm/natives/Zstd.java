package com.elfmcys.ysm.natives;

import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.buffer.annotation.Owned;
import com.elfmcys.ysm.natives.buffer.BufferArgument;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.Reference;

public final class Zstd {
    private static final int OP_COMPRESS = 1;
    private static final int OP_DECOMPRESS = 2;
    /**
     * Levels and sizes compressed on several threads (zstd's multithreaded mode, {@link #nZstdMt}): the slow levels of
     * large chunks, such as a converted model's player data at 16.
     */
    private static final int MT_MIN_LEVEL = 10;
    private static final int MT_MIN_BYTES = 8 << 20;
    /** The bytes of a multithreaded frame depend on the level and this job size, never on the number of workers. */
    private static final int MT_JOB_BYTES = 4 << 20;
    private static final int MT_WORKERS = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
    /** Natives from before {@link #nZstdMt}: every compression then runs on one thread. */
    private static volatile boolean mtAbsent;

    private Zstd() {}

    /**
     * Compresses source at level; a large chunk at a slow level ({@link #MT_MIN_LEVEL}, {@link #MT_MIN_BYTES}) on
     * several threads when the natives can, else (natives without the entry, or zstd built without threads) on this
     * one. The two make different bytes of the same content.
     */
    @Owned
    public static BufferStorage compressAndHash(UniBuffer source, byte @Nullable [] hash, BufferType outputType,
        int level) {
        var args = BufferArgument.packInput(source);
        Object result = null;
        try {
            if (level >= MT_MIN_LEVEL && source.size() >= MT_MIN_BYTES && !mtAbsent) {
                try {
                    result = nZstdMt(args.obj(), args.flags(), hash, level, MT_WORKERS, MT_JOB_BYTES,
                        outputType.id());
                } catch (UnsatisfiedLinkError absent) {
                    mtAbsent = true;
                }
            }
            if (result == null) {
                result = nZstd(args.obj(), args.flags(), hash, level, outputType.id(), OP_COMPRESS);
            }
        } finally {
            Reference.reachabilityFence(source);
        }
        if (result == null) {
            throw new IllegalStateException("Native zstd compression returned no result");
        }
        return BufferArgument.unpackOutput(result);
    }

    @Owned
    public static BufferStorage decompressAndValidate(UniBuffer source, int outputSize, byte @Nullable [] hash,
        BufferType outputType) {
        var args = BufferArgument.packInput(source);
        final Object result;
        try {
            result = nZstd(args.obj(), args.flags(), hash, outputSize, outputType.id(), OP_DECOMPRESS);
        } finally {
            Reference.reachabilityFence(source);
        }
        if (result == null) {
            throw new InvalidDataException();
        }
        return BufferArgument.unpackOutput(result);
    }

    private static native Object nZstd(Object source, long sourceFlags, byte @Nullable [] hashResult, int outputParam,
        int outputType, int op);

    /** Compression on workers threads in jobs of jobBytes; null when zstd was built without threads. */
    private static native Object nZstdMt(Object source, long sourceFlags, byte @Nullable [] hashResult, int level,
        int workers, int jobBytes, int outputType);

    /** The native decoder rejected the stored bytes, decoded length, or content hash. */
    public static final class InvalidDataException extends RuntimeException {
        private InvalidDataException() {
            super("Native zstd decompression rejected its input");
        }
    }
}
