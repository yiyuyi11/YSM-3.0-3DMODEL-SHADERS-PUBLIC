package com.ysmnpr.endfield;

import java.util.concurrent.atomic.LongAdder;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

/**
 * {@code debugTiming=true}: averaged per-frame cost of each stage, logged every {@code debugTimingSeconds} seconds
 * (over the frames in between), followed once by that frame's antialiasing classes (NprRenderer.logAa) and eye
 * adaptation ({@link #adapt}); nothing is logged per frame.
 * capture = NativeRenderer.render into the character's cell (native skinning + direct write), upload = glBufferSubData
 * (fallback) or explicit flush, plus fence waits (persistent), draw = CPU time of the batched passes, gpu =
 * GL_TIME_ELAPSED of those passes (read back a few frames later, never stalling), ysm = debug clones drawn through
 * YSM's path, extract = GeoModelState.extract (native pose + springs, summed over YSM's worker threads; "skipped" =
 * extracts the animation LOD held back), frame = time between two post-level hooks (1000/frame = FPS).
 */
public final class NprTiming {
    private static final int QUERIES = 4;

    public static volatile boolean on;
    /** The periodic line went out this frame: the frame's details (antialiasing classes, adaptation) follow it once. */
    static boolean details;
    private static boolean adaptLogged;
    private static long capture, upload, draw, gpu, ysm, frameSum, lastFrame, lastLog;
    private static int frames, gpuSamples, captures, reused, ysmDraws, batches, draws;
    private static final LongAdder EXTRACT_NANOS = new LongAdder();
    private static final LongAdder EXTRACTS = new LongAdder();
    private static final LongAdder SKIPPED = new LongAdder();
    private static final int[] query = new int[QUERIES];
    private static final boolean[] pending = new boolean[QUERIES];
    private static int next;
    private static boolean active;
    // ---- GPU time split by pass: timestamps at the pass boundaries of the frame's draw (mark), each interval counted
    // for the pass that opened it; same ring slot as the frame's TIME_ELAPSED query and read back with it ----
    static final int SPLIT_SETUP = 0;
    static final int SPLIT_SHADOW_MAP = 1;
    static final int SPLIT_BODY = 2;
    static final int SPLIT_OVERLAY = 3;
    static final int SPLIT_OUTLINE = 4;
    static final int SPLIT_FILL = 5;
    static final int SPLIT_RESOLVE = 6;
    private static final int SPLIT_END = -1;
    private static final String[] SPLIT_NAMES = {"setup", "self-shadow map", "body", "brows + overlays", "outline",
        "crack fill", "AA resolve"};
    private static final int MARKS = 96;
    private static final int[][] markQuery = new int[QUERIES][MARKS];
    private static final int[][] markSplit = new int[QUERIES][MARKS];
    private static final int[] marks = new int[QUERIES];
    private static final long[] split = new long[SPLIT_NAMES.length];
    private static int splitSamples;

    private NprTiming() {}

    /** Start of the post-level hook: frame accounting and the periodic log. */
    static void frame() {
        on = NprConfig.bool("debugTiming");
        details = false;
        adaptLogged = false;
        var now = System.nanoTime();
        if (!on) {
            lastFrame = 0;
            return;
        }
        if (lastFrame != 0) {
            frameSum += now - lastFrame;
            frames++;
        } else {
            lastLog = now; // timing (re)started: the first period begins
        }
        lastFrame = now;
        collectGpu();
        if (frames > 0 && now - lastLog >= (long)(Math.max(NprConfig.f("debugTimingSeconds"), 0.1f) * 1e9)) {
            lastLog = now;
            details = true;
            var n = (double)frames;
            var parts = new StringBuilder();
            for (var k = 0; k < SPLIT_NAMES.length; k++) {
                parts.append(k == 0 ? "" : ", ").append(SPLIT_NAMES[k]).append(' ').append(splitSamples > 0
                    ? String.format("%.3f", split[k] / (double)splitSamples / 1e6) : "-");
                split[k] = 0;
            }
            EndfieldNpr.LOG.info(String.format(
                "Endfield NPR timing over %d frames: frame %.2f ms (%.2f fps) | capture %.3f ms (%.1f skinned, "
                    + "%.1f reused /frame) | upload %.3f ms | draw cpu %.3f ms (%.1f draws in %.1f batches) | "
                    + "draw gpu %.3f ms (%s) | ysm clones %.3f ms (%.1f) | extract %.3f ms (%.2f /frame, %.2f skipped)",
                frames, frameSum / n / 1e6, 1e9 / (frameSum / n), capture / n / 1e6, captures / n, reused / n,
                upload / n / 1e6, draw / n / 1e6, draws / n, batches / n,
                gpuSamples > 0 ? gpu / (double)gpuSamples / 1e6 : -1.0, parts, ysm / n / 1e6, ysmDraws / n,
                EXTRACT_NANOS.sumThenReset() / n / 1e6, EXTRACTS.sumThenReset() / n, SKIPPED.sumThenReset() / n));
            capture = upload = draw = gpu = ysm = frameSum = 0;
            frames = gpuSamples = captures = reused = ysmDraws = batches = draws = splitSamples = 0;
        }
    }

    static void capture(long nanos) {
        capture += nanos;
        captures++;
    }

    static void reused() {
        reused++;
    }

    static void upload(long nanos) {
        upload += nanos;
    }

    static void draw(long nanos) {
        draw += nanos;
    }

    static void batches(int groups, int drawn) {
        batches += groups;
        draws += drawn;
    }

    static void ysm(long nanos) {
        ysm += nanos;
        ysmDraws++;
    }

    /** From YSM's animation workers (GeoModelStateMixin). */
    public static void extract(long nanos) {
        EXTRACT_NANOS.add(nanos);
        EXTRACTS.increment();
    }

    public static void extractSkipped() {
        if (on) {
            SKIPPED.increment();
        }
    }

    /**
     * debugTiming: eye-adaptation input (adapted level, this frame's level with full weather dimming) and result, once
     * per periodic line (the characters of a frame share the adapted level).
     */
    static void adapt(float ownLight, float weatherLight, float exposure) {
        if (details && !adaptLogged) {
            adaptLogged = true;
            EndfieldNpr.LOG.info(String.format("Endfield NPR adapt: own light %.3f (with full weather dimming %.3f) | "
                + "exposure %.3f", ownLight, weatherLight, exposure));
        }
    }

    static void beginGpu() {
        if (query[0] == 0) {
            for (var i = 0; i < QUERIES; i++) {
                query[i] = GL15.glGenQueries();
            }
        }
        active = !pending[next]; // ring full: the oldest result is still in flight, skip this frame's sample
        if (active) {
            GL15.glBeginQuery(GL33.GL_TIME_ELAPSED, query[next]);
            marks[next] = 0;
            mark(SPLIT_SETUP);
        }
    }

    /** The frame's draw enters pass {@code k} (SPLIT_*): one GPU timestamp, only between beginGpu and endGpu. */
    static void mark(int k) {
        if (!active) {
            return;
        }
        var i = marks[next];
        if (i >= MARKS) {
            return;
        }
        if (markQuery[next][i] == 0) {
            markQuery[next][i] = GL15.glGenQueries();
        }
        GL33.glQueryCounter(markQuery[next][i], GL33.GL_TIMESTAMP);
        markSplit[next][i] = k;
        marks[next] = i + 1;
    }

    static void endGpu() {
        if (!active) {
            return;
        }
        mark(SPLIT_END);
        GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
        pending[next] = true;
        next = (next + 1) % QUERIES;
        active = false;
    }

    private static void collectGpu() {
        for (var i = 0; i < QUERIES; i++) {
            if (pending[i] && GL15.glGetQueryObjecti(query[i], GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                gpu += GL33.glGetQueryObjecti64(query[i], GL15.GL_QUERY_RESULT);
                gpuSamples++;
                pending[i] = false;
                collectSplit(i);
            }
        }
    }

    /** The split of ring slot {@code slot}: skipped when its last timestamp is not back yet (never stalls). */
    private static void collectSplit(int slot) {
        var n = marks[slot];
        if (n < 2 || GL15.glGetQueryObjecti(markQuery[slot][n - 1], GL15.GL_QUERY_RESULT_AVAILABLE) == 0) {
            return;
        }
        var previous = GL33.glGetQueryObjecti64(markQuery[slot][0], GL15.GL_QUERY_RESULT);
        for (var j = 1; j < n; j++) {
            var t = GL33.glGetQueryObjecti64(markQuery[slot][j], GL15.GL_QUERY_RESULT);
            var k = markSplit[slot][j - 1];
            if (k >= 0) {
                split[k] += t - previous;
            }
            previous = t;
        }
        splitSamples++;
    }
}
