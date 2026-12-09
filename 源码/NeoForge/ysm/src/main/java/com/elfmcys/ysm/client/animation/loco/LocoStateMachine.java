package com.elfmcys.ysm.client.animation.loco;

import java.util.Locale;

/**
 * Walk and run starts and stops for models that carry the importer's {@code loco:*} clips: which clip the main
 * controller plays, from which render time, at which rate, and how long the previous pose takes to decay into it.
 * Pure logic, no Minecraft or YSM types, so the offline harness (tools/loco) drives this very class.
 *
 * <p>
 * States: REST (the idle clip through YSM's own player), START ({@code loco:<gait>_start} from idle's first frame),
 * LOOP (the gait's loop, played so that one cycle takes exactly N ticks, N = round(loop seconds x 20); its phase is
 * carried), STOP ({@code loco:<gait>_stop_<k>_<l|r>}, k = the loop's bucket on the tick the body starts to slow down),
 * SETTLE ({@code loco:<gait>_settle_<l|r>}, ending exactly on idle's first frame, then REST), TAP (a start released
 * within {@link #TAP_TICKS}: the idle clip, decaying from the start's pose, then REST), AIR (the predicate's jump while
 * the loop's phase runs on) and NONE (any other state of the predicate: its own clip, as without loco clips).
 * Gaits: walk (Minecraft walking) and run (sprinting).
 *
 * <p>
 * Detection, once per client tick from the horizontal displacement of that tick: the local player's movement input
 * says at once whether it wants to move, and the body has to actually move (a wall stops it); for remote players
 * (positions interpolated over three ticks) a start is a rise of the displacement, a stop a drop under the recent
 * speed that the next tick confirms. Over 2 blocks in a tick is a teleport and resets. Airborne ticks while moving
 * (stairs, a block's edge) keep the loop for up to {@link #AIR_GRACE} ticks unless the body rises (a jump).
 *
 * <p>
 * Stops begin on the tick the body begins to slow down; the stop clips bake Minecraft's deceleration from that tick,
 * so they start at their time 0 on that tick's render time. A restart within {@link #EARLY_TICKS} of a stop's
 * beginning returns to the loop at the phase it would have had, a later one plays the start again, both decaying from
 * the current pose over {@link #BLEND_TICKS}. Walk and run switch with the phase kept.
 *
 * <p>
 * A loop's phase follows the steps the body walks, as Minecraft counts them for its footstep sounds (Entity.move adds
 * 0.6 per block to moveDist and a step sounds as moveDist passes each whole number): one cycle per two steps, with
 * the loop's foot plants on the whole numbers. The local player's own moveDist drives it; a remote player's moveDist
 * does not advance on this client (its positions are set, not moved), so the machine counts 0.6 per block of its
 * displacement instead: the same pace, but the plants fall where they started relative to the server's sounds. Each
 * tick the phase walks the tick's steps and closes {@link #ALIGN_KEEP}'s complement of its offset to the nearest plant
 * alignment, so a loop entered at the pose's phase (from a start, a switch, a jump) settles onto the sounds. Walk's
 * layer, the slow walk (walk_slow, its plants turned onto the jog's), plays on the loop's phase, cross-faded in by the
 * playback at its blend_weight share; from {@link #SOUND_SHARE} of it on, the pace is the body's speed over the blended
 * stride (each walk loop's length is its cycle at its speed: walk at {@link #WALK_SPEED}, walk_slow at
 * {@link #SNEAK_SPEED}), so the slow walk and the blend do not slide and are not on the sounds; at and under the
 * figure's own walk speed (the importer's blend_weight) the slow walk plays alone, at the game's cadence there. Mostly
 * slow, a stop eases out to idle over {@link #EASE_TICKS}; moving on within {@link #EARLY_TICKS} of it (a key let go
 * of for a tick or two, switching keys to turn) returns to the loop where it would be. A slow start eases straight into
 * the loop wherever it begins (idle, an ease, a settle, a late restart from a stop), never through the start clip,
 * which is the jog's: for the local player a push (the tick's displacement less what the ground kept of the tick
 * before) under walking's; a remote body, known only by its interpolated positions, always starts so and takes the
 * start (as far in as the body has come) once it passes {@link #REMOTE_JOG} within {@link #REMOTE_DECIDE} ticks, as
 * Minecraft's walk start does by its third tick and a slow walk never does.
 */
public final class LocoStateMachine {
    public static final int WALK = 0;
    public static final int RUN = 1;

    /**
     * What the main predicate matched: idle, walk or run (gait), the jump, or any other state. Coming from another
     * state, idle (REST) begins only when the predicate itself says idle, so those states end exactly as before.
     */
    public static final int STAND = 0;
    public static final int AIRBORNE = 1;
    public static final int OTHER = 2;
    public static final int GAIT = 3;

    /** Output: the predicate's own clip, the idle clip (both through YSM's player), or a loco segment. */
    public static final int PASS = 0;
    public static final int IDLE = 1;
    public static final int LOCO = 2;

    /** A tick gap (frames not animated, other controllers in charge) after which the history is stale. */
    private static final int STALE = 4;
    /** Blocks per tick beyond which a displacement is a teleport. */
    private static final double TELEPORT = 2.0;
    /** Blocks per tick the local player's body has to move for its input to count (pushing into a wall does not). */
    private static final double LOCAL_MOVE = 0.03;
    /** Share of the recent speed under which the local player's body counts as blocked (two ticks in a row). */
    private static final double BLOCKED = 0.3;
    /** Remote players: a rise over the two ticks before by this factor starts movement (above REMOTE_MOVE blocks). */
    private static final double RISE = 1.15;
    private static final double REMOTE_MOVE = 0.025;
    /**
     * Remote bodies (other players, maids): entering the loop from another state needs this speed, under the slowest
     * walk (Endfield's, about 1.2 blocks a second, the slow-walk mod's default).
     */
    private static final double REMOTE_LOOP = 0.04;
    /** Remote players: a tick under this share of the recent speed may begin a stop; the next tick confirms it. */
    private static final double REMOTE_DROP = 0.88;
    /** Airborne ticks that keep the loop (a step down, stairs) when the body is not rising. */
    private static final int AIR_GRACE = 2;
    /**
     * Ticks a different sprint flag has to last before walk and run switch; remote players get more, because their
     * sprint flag arrives at once while their interpolated positions show the stop two or three ticks later.
     */
    private static final int GAIT_DEBOUNCE = 2;
    private static final int REMOTE_GAIT_DEBOUNCE = 5;
    /** A start released within this many ticks goes back to idle instead of stopping. */
    static final float TAP_TICKS = 4f;
    /** A restart within this many ticks of a stop's beginning resumes the loop; later ones play the start. */
    static final float EARLY_TICKS = 5f;
    /** Ticks over which a pose decays into a segment that does not continue it exactly. */
    static final float BLEND_TICKS = 4f;
    /** The same for a stop entered a tick late or off the loop's grid (the poses differ by about a tick). */
    static final float SHORT_BLEND_TICKS = 3f;
    /** moveDist per block walked (Entity.move); a step sounds at each whole moveDist. */
    static final double STEPS_PER_BLOCK = 0.6;
    /**
     * Loop phase of the foot plants (left there, right half a cycle on; EndfieldLocomotion.plant of the shipped data):
     * the jog (walk, and the gun set's run, which jogs) and the sprint (run). walk_slow is turned onto the jog's.
     */
    static final float JOG_PLANT = 0.8468f;
    static final float SPRINT_PLANT = 0.8288f;
    /** Share of the phase's offset from the plants on the steps that one tick keeps. */
    static final float ALIGN_KEEP = 0.85f;
    /** Blocks per second at which walk and walk_slow play at their own pace (their lengths are their cycles there). */
    static final float WALK_SPEED = 4.317f;
    static final float SNEAK_SPEED = 1.295f;
    /**
     * Loop cycles per tick of walk_slow's own cadence (A_actor_girl_walk_loop lasts 1.0667 s: 1.875 steps a second).
     * Aiming down the sights walks at it whatever the speed (the user takes the slide over a hurried step), but never
     * faster than the stride-matched pace, so creeping does not run the legs.
     */
    static final float AIM_WALK_RATE = 1f / (1.0667f * 20f);
    /** Layer share under which the loop stays on the footsteps (the smoothed share only nears 0). */
    static final float SOUND_SHARE = 0.02f;
    /** Walking's push per tick on the ground, and the share of the speed the ground keeps each tick. */
    private static final double WALK_PUSH = 0.098;
    private static final double GROUND_KEEPS = 0.546;
    /** A local start pushing less than this share of walking's push walks slowly: the loop eases in, no start clip. */
    private static final double SLOW_PUSH = 0.85;
    /**
     * Remote bodies: a start eases into the loop, and becomes the start clip when the displacement passes this (blocks
     * per tick, 2.4 blocks a second) within {@link #REMOTE_DECIDE} ticks: a walk start's interpolated positions do so
     * by the third tick after the start shows, a slow walk (the slow-walk mod, a strolling maid) never does.
     */
    private static final double REMOTE_JOG = 0.12;
    private static final float REMOTE_DECIDE = 4f;
    /** Layer share from which a stop eases out to idle in place of the stop clips. */
    private static final float SLOW_SHARE = 0.5f;
    /** Ticks over which a slow walk eases in from idle and out to it. */
    static final float EASE_TICKS = 6f;

    /** The model's clips, looked up by name. */
    public interface Model {
        /** Length of the named clip in seconds; negative when the model lacks it. */
        float seconds(String clip);

        int handOff(String start);

        /** The playing layer's cross-fade share (0..1), 0 when none plays. */
        float layerShare();
    }

    /** One client tick of the entity, as the predicate reads it on the first frame that sees the tick. */
    public static final class Tick {
        public int tick;
        /** Displacement of the tick, blocks. */
        public double dx;
        public double dy;
        public double dz;
        public boolean onGround;
        public boolean sprinting;
        /** The local player's movement input: 1 pressed, 0 released; -1 unknown (remote players). */
        public int intent = -1;
        /** The displacement points backward (the predicate's walk_back test): no start or loop for it. */
        public boolean backward;
        /** The local player's moveDist after the tick (Entity.moveDist); NaN for a remote player. */
        public double steps = Double.NaN;
        /** TACZ's aim down the sights (the gun set): the layered walk paces at {@link #AIM_WALK_RATE}. */
        public boolean aiming;
    }

    /** This frame's request; one instance, overwritten by every frame. */
    public static final class Output {
        public int kind;
        public String clip;
        /** Render time (ticks) at which the clip is at {@link #start}. */
        public float origin;
        /** Clip time (ticks) at {@link #origin}. */
        public float start;
        /** Clip ticks per tick. */
        public float rate;
        public boolean loop;
        /** The slow loop cross-faded over the clip on its phase (a walk loop's), or null. */
        public String layer;
        /** Ticks over which the previous pose's offset decays; 0 when the clip continues the previous one exactly. */
        public float blend;
        /** Changes whenever a new segment begins. */
        public int serial;
        /** For a start: the loop whose bucket (of {@link #buckets}) the start hands off to, matched by the playback. */
        public String handOffLoop;
        public int buckets;
    }

    private enum State { NONE, REST, START, LOOP, STOP, SETTLE, TAP, AIR }

    /** One gait's clips. */
    private static final class Gait {
        final String name;
        final String loop;
        final String start;
        final String[] settle;
        /** The slow loop cross-faded over the loop, or null. */
        final String layer;
        /** Loop phase of the loop's foot plants. */
        final float plant;
        float loopTicks;
        float startTicks;
        float layerTicks;
        final float[] settleTicks = new float[2];
        int buckets;
        String[] stops;
        float[] stopTicks;
        boolean[] stopRight;
        boolean[] stopKnown;

        Gait(String prefix, String name, String layer, float plant) {
            this.name = prefix + "loco:" + name;
            this.loop = prefix + name;
            this.start = this.name + "_start";
            this.settle = new String[] {this.name + "_settle_l", this.name + "_settle_r"};
            this.layer = layer == null ? null : prefix + layer;
            this.plant = plant;
        }
    }

    /**
     * Ticks a gun's stance (tac:idle: hips turned, feet apart) takes to blend in after a settle, which ends on idle's
     * first frame, and out of at a start, which begins there.
     */
    static final float STANCE_TICKS = 6f;

    /**
     * Longest walk or run loop the stop tables (one bucket per tick) cover: a gait cycle is a second or two. A clip with
     * an endless or absurd length (a broken or hand-written animation_length) leaves the set unavailable, so the model
     * plays its plain walk and run, instead of a table the VM cannot allocate.
     */
    static final float MAX_LOOP_TICKS = 20f * 60f;

    /** The clip set: "" for the main set (walk, run, idle, loco:*), "tac:" for TACZ's gun legs (tac:walk, tac:loco:*). */
    private final String prefix;
    private final Gait[] gaits;
    private String idleName;
    /** Why the last {@link #attach} found the set unusable despite having the clips; null when it did not. */
    private String rejection;
    /** Ticks the set's idle takes to blend in after a settle and out of at a start (0: the settle ends on it). */
    private float stanceTicks;
    private final Output output = new Output();
    private Model model;
    private boolean available;
    private float idleTicks;

    /** The main set. */
    public LocoStateMachine() {
        this("");
    }

    /** The set whose clips are prefix + the main set's names (idle: prefix + idle where the model has it). */
    public LocoStateMachine(String prefix) {
        this.prefix = prefix;
        // The gun set's run (tac:run) jogs at sprint pace.
        this.gaits = new Gait[] {new Gait(prefix, "walk", "walk_slow", JOG_PLANT),
            new Gait(prefix, "run", null, prefix.isEmpty() ? SPRINT_PLANT : JOG_PLANT)};
    }

    private State state = State.NONE;
    private int gait;
    // The segment playing (states START to TAP).
    private String clip;
    private float origin;
    private float start;
    private float rate = 1f;
    private boolean looping;
    private float blend;
    private int serial;
    /** Render time at which a non-looping segment ends. */
    private float end;
    // The loop's timeline (also kept running through AIR and estimated during START): phase = phase0 + (t - loopOrigin) / N.
    private boolean loopKnown;
    private float loopOrigin;
    private float phase0;
    /** Loop phase per tick. */
    private float phaseRate;
    /** The layer's share as of the loop's latest tick. */
    private float loopShare;
    /** Steps walked (moveDist) after the latest tick and after the one before. */
    private double steps;
    private double stepsBefore;
    /** Horizontal blocks the body moved in the latest tick. */
    private double moved;
    /** The latest tick's aim down the sights (Tick.aiming). */
    private boolean aiming;
    // A stop (or a slow walk's ease to idle): the bucket it entered at, its side, its beginning.
    private int stopBucket;
    private boolean stopRight;
    private float stopOrigin;
    /** A remote start eased into the loop: its render time and the loop's serial, while it may still become the start. */
    private float remoteStart = Float.NaN;
    private int remoteStartSerial;
    // Ticks.
    private int lastTick;
    private boolean ticked;
    /** Displacements of the last ticks, newest first. */
    private final double[] speeds = new double[4];
    private int speedCount;
    private boolean pendingStop;
    private float pendingBoundary;
    private int blockedTicks;
    private int airTicks;
    private int gaitVotes;
    /** The latest tick's horizontal displacement, and its push (less what the ground kept of the tick before). */
    private double lastDx;
    private double lastDz;
    private double tickPush;

    /**
     * Reads the model's clips; every request after this is for this model. Returns whether it has walk and run with
     * their starts and settles (the stops are looked up when needed).
     */
    public boolean attach(Model model) {
        this.model = model;
        reset();
        available = true;
        idleName = !prefix.isEmpty() && model.seconds(prefix + "idle") >= 0f ? prefix + "idle" : "idle";
        stanceTicks = idleName.equals("idle") ? 0f : STANCE_TICKS;
        var idle = model.seconds(idleName);
        idleTicks = idle * 20f;
        available = idle >= 0f && Float.isFinite(idle);
        rejection = available || idle < 0f ? null : idleName + " " + idle + " s";
        for (var g : gaits) {
            g.loopTicks = model.seconds(g.loop) * 20f;
            g.startTicks = model.seconds(g.start) * 20f;
            g.layerTicks = g.layer == null ? -1f : model.seconds(g.layer) * 20f;
            g.settleTicks[0] = model.seconds(g.settle[0]) * 20f;
            g.settleTicks[1] = model.seconds(g.settle[1]) * 20f;
            available &= g.loopTicks > 0f && g.startTicks > 0f && g.settleTicks[0] >= 0f && g.settleTicks[1] >= 0f;
            if (!(g.loopTicks <= MAX_LOOP_TICKS) && g.loopTicks > 0f || !Float.isFinite(g.startTicks)
                || !Float.isFinite(g.layerTicks) || !Float.isFinite(g.settleTicks[0])
                || !Float.isFinite(g.settleTicks[1])) {
                available = false;
                rejection = String.format(Locale.ROOT, "%s %s s, %s %s s, %s %s s, %s %s s", g.loop, g.loopTicks / 20f,
                    g.start, g.startTicks / 20f, g.settle[0], g.settleTicks[0] / 20f, g.settle[1],
                    g.settleTicks[1] / 20f);
            }
            g.buckets = Math.max(2, Math.round(Math.min(g.loopTicks, MAX_LOOP_TICKS)));
            g.stops = new String[g.buckets];
            g.stopTicks = new float[g.buckets];
            g.stopRight = new boolean[g.buckets];
            g.stopKnown = new boolean[g.buckets];
        }
        return available;
    }

    /** Clip lengths that made the last {@link #attach} refuse the set (endless or longer than a minute), else null. */
    public String rejection() {
        return rejection;
    }

    public boolean available() {
        return available;
    }

    /** Forgets everything about the entity's motion (a new model, or the entity seen again after a while). */
    public void reset() {
        state = State.NONE;
        ticked = false;
        forget();
    }

    private void forget() {
        speedCount = 0;
        pendingStop = false;
        blockedTicks = 0;
        airTicks = 0;
        gaitVotes = 0;
        loopKnown = false;
        remoteStart = Float.NaN;
    }

    /**
     * One animation frame. family: what the predicate matched; sample: the entity's latest tick (new ticks are noticed
     * by its number); now: the frame's render time in ticks; partial: the frame's partial tick (now - partial is the
     * render time at which the latest tick began to show).
     */
    public Output frame(int family, Tick sample, float now, float partial) {
        if (!available) {
            return pass(PASS);
        }
        if (family == OTHER) {
            // Every other state plays as before; its ticks still count for the motion history.
            if (!ticked || sample.tick != lastTick) {
                push(observe(sample));
            }
            state = State.NONE;
            loopKnown = false;
            return pass(PASS);
        }
        if (!ticked || sample.tick != lastTick) {
            var boundary = now - partial;
            var d = observe(sample);
            advance(boundary);
            tick(family, sample, d, boundary);
        }
        advance(now);
        return emit();
    }

    /** Notes a new tick; returns its displacement (0 for a teleport, which resets the history like a long gap). */
    private double observe(Tick sample) {
        var gap = ticked ? sample.tick - lastTick : Integer.MAX_VALUE;
        ticked = true;
        lastTick = sample.tick;
        var d = Math.sqrt(sample.dx * sample.dx + sample.dz * sample.dz);
        stepsBefore = steps;
        steps = Double.isNaN(sample.steps) ? steps + STEPS_PER_BLOCK * (d > TELEPORT ? 0 : d) : sample.steps;
        if (gap > STALE) {
            stepsBefore = steps;
        }
        var reset = gap <= 0 || gap > STALE || d > TELEPORT;
        var dx = d > TELEPORT ? 0 : sample.dx;
        var dz = d > TELEPORT ? 0 : sample.dz;
        var pushX = reset ? dx : dx - GROUND_KEEPS * lastDx;
        var pushZ = reset ? dz : dz - GROUND_KEEPS * lastDz;
        tickPush = Math.sqrt(pushX * pushX + pushZ * pushZ);
        lastDx = dx;
        lastDz = dz;
        if (reset) {
            // Not seen for a while, or teleported: whatever played is no longer this body's motion.
            forget();
            if (state != State.NONE && state != State.AIR) {
                state = State.NONE;
            }
            return d > TELEPORT ? 0 : d;
        }
        return d;
    }

    private void tick(int family, Tick s, double d, float boundary) {
        var recent = recent();
        var previous = speedCount > 0 ? speeds[0] : 0;
        var beforePrevious = speedCount > 1 ? speeds[1] : 0;
        push(d);
        moved = d;
        aiming = s.aiming;
        var wanted = s.sprinting ? RUN : WALK;
        gaitVotes = wanted != gait ? gaitVotes + 1 : 0;
        var local = s.intent >= 0;

        if (!s.onGround || family == AIRBORNE) {
            airTicks++;
            if ((state == State.START || state == State.LOOP) && s.dy <= 0 && airTicks <= AIR_GRACE) {
                return; // a step down: the gait goes on
            }
            if (state == State.START) {
                estimateLoop();
            } else if (state != State.LOOP && state != State.AIR) {
                loopKnown = false;
            }
            state = State.AIR;
            return;
        }
        airTicks = 0;

        // Wants to move and does: the local player's input, else a rise of a remote player's displacement.
        boolean moving;
        if (local) {
            moving = s.intent > 0 && d > LOCAL_MOVE && !s.backward;
        } else {
            moving = d > REMOTE_MOVE && d > RISE * Math.max(previous, beforePrevious) && !s.backward;
        }
        if (state == State.LOOP && serial == remoteStartSerial && d > REMOTE_JOG
            && boundary - remoteStart <= REMOTE_DECIDE) {
            // A remote start that turns out to be a walk's: its start, as far in as the body has come.
            beginStart(boundary, boundary - remoteStart, BLEND_TICKS);
            return;
        }
        switch (state) {
            case NONE, AIR -> {
                var going = local ? moving : d > REMOTE_LOOP && !s.backward;
                if (going) {
                    var phase = loopKnown ? phaseAt(boundary) : 0f;
                    gait = wanted;
                    enterLoop(Math.round(phase * gaits[gait].buckets), boundary, BLEND_TICKS);
                } else if (family == STAND || family == GAIT && local && s.intent > 0
                    && gaits[wanted].layerTicks > 0f && tickPush < SLOW_PUSH * WALK_PUSH) {
                    // Idle; a slow walk not going yet (reversing out of walk_back) waits there too, as the predicate's
                    // plain walk is the jog.
                    state = State.REST;
                }
            }
            case REST -> {
                if (moving) {
                    gait = wanted;
                    begin(local, d, boundary, Math.max(BLEND_TICKS, stanceTicks));
                }
            }
            case START -> {
                var stop = stopping(s, d, recent, boundary, local);
                if (!Float.isNaN(stop)) {
                    if (start + stop - origin < TAP_TICKS) {
                        beginTap(boundary);
                    } else {
                        estimateLoop();
                        beginStop(stop, BLEND_TICKS);
                    }
                } else if (gaitVotes >= (local ? GAIT_DEBOUNCE : REMOTE_GAIT_DEBOUNCE)) {
                    // Same share of the other gait's start.
                    var share = (boundary - origin + start) / gaits[gait].startTicks;
                    gait = wanted;
                    gaitVotes = 0;
                    beginStart(boundary, share * gaits[gait].startTicks, BLEND_TICKS);
                }
            }
            case LOOP -> {
                var stop = stopping(s, d, recent, boundary, local);
                if (!Float.isNaN(stop)) {
                    if (loopShare >= SLOW_SHARE) {
                        ease(stop);
                    } else {
                        beginStop(stop, stop < boundary ? SHORT_BLEND_TICKS : 0f);
                    }
                } else if (gaitVotes >= (local ? GAIT_DEBOUNCE : REMOTE_GAIT_DEBOUNCE)) {
                    var phase = phaseAt(boundary);
                    gait = wanted;
                    gaitVotes = 0;
                    enterLoop(Math.round(phase * gaits[gait].buckets), boundary, BLEND_TICKS);
                } else {
                    loopShare = gaits[gait].layerTicks > 0f ? Math.max(0f, Math.min(1f, model.layerShare())) : 0f;
                    walk(boundary);
                }
            }
            case STOP -> {
                if (moving) {
                    var elapsed = boundary - stopOrigin;
                    if (elapsed < EARLY_TICKS) {
                        // Early: the loop where it would be now (the same share of the other gait's cycle).
                        var phase = (stopBucket + elapsed) / gaits[gait].buckets;
                        gait = wanted;
                        enterLoop(Math.round(phase * gaits[gait].buckets), boundary, BLEND_TICKS);
                    } else {
                        gait = wanted;
                        begin(local, d, boundary, BLEND_TICKS);
                    }
                }
            }
            case SETTLE, TAP -> {
                if (moving) {
                    if (state == State.TAP && loopKnown && boundary - stopOrigin < EARLY_TICKS) {
                        // A slow walk's ease let go of for a moment (keys switched to turn): the loop where it is now.
                        var phase = phaseAt(boundary);
                        gait = wanted;
                        enterLoop(Math.round(phase * gaits[gait].buckets), boundary, BLEND_TICKS);
                    } else {
                        gait = wanted;
                        begin(local, d, boundary, BLEND_TICKS);
                    }
                }
            }
        }
    }

    /**
     * Whether the body began to stop: returns the render time of the tick it began on, or NaN. The local player stops
     * when its input is released or its body is blocked for two ticks; a remote player when a drop under the recent
     * speed lasts a second tick.
     */
    private float stopping(Tick s, double d, double recent, float boundary, boolean local) {
        if (local) {
            if (s.intent == 0) {
                blockedTicks = 0;
                return boundary;
            }
            if (d < BLOCKED * recent || blockedTicks > 0 && d < LOCAL_MOVE) {
                if (++blockedTicks >= 2) {
                    blockedTicks = 0;
                    return boundary - 1f;
                }
            } else {
                blockedTicks = 0;
            }
            return Float.NaN;
        }
        if (pendingStop) {
            pendingStop = false;
            if (d < REMOTE_DROP * recent2()) {
                return pendingBoundary;
            }
            return Float.NaN;
        }
        if (d < REMOTE_DROP * recent) {
            pendingStop = true;
            pendingBoundary = boundary;
        }
        return Float.NaN;
    }

    /** The speed before the pending stop's tick (the history holds that tick and the one after it). */
    private double recent2() {
        var max = 0.0;
        for (var i = 2; i < speedCount; i++) {
            max = Math.max(max, speeds[i]);
        }
        return max;
    }

    private double recent() {
        var max = 0.0;
        for (var i = 0; i < speedCount; i++) {
            max = Math.max(max, speeds[i]);
        }
        return max;
    }

    private void push(double d) {
        System.arraycopy(speeds, 0, speeds, 1, speeds.length - 1);
        speeds[0] = d;
        speedCount = Math.min(speedCount + 1, speeds.length);
    }

    // ---- segments ------------------------------------------------------------------------------------------------

    /**
     * A start of the gait (from idle, an ease, a settle, a late restart from a stop): a slow walk eases straight into the
     * loop, else the start clip. Slow: the local player's push under {@link #SLOW_PUSH} of walking's; a remote body not
     * yet past {@link #REMOTE_JOG} (the loop may still become the start, see {@link #tick}).
     */
    private void begin(boolean local, double d, float at, float blendTicks) {
        if (gaits[gait].layerTicks > 0f && (local ? tickPush < SLOW_PUSH * WALK_PUSH : d <= REMOTE_JOG)) {
            // Mostly slow until the playback has the layer's share (its pace, and a stop before then eases out too).
            loopShare = 1f;
            enterLoop(0, at, Math.max(EASE_TICKS, stanceTicks));
            remoteStart = local ? Float.NaN : at;
            remoteStartSerial = serial;
        } else {
            beginStart(at, 0f, blendTicks);
        }
    }

    private void beginStart(float at, float clipTicks, float blendTicks) {
        var g = gaits[gait];
        state = State.START;
        segment(g.start, at, clipTicks, 1f, false, blendTicks);
        end = at + (g.startTicks - clipTicks);
        loopKnown = false;
        // The start is the jog's: the loop it hands off to has none of the slow walk until the playback says so.
        loopShare = 0f;
    }

    private void enterLoop(int bucket, float at, float blendTicks) {
        var g = gaits[gait];
        var k = Math.floorMod(bucket, g.buckets);
        state = State.LOOP;
        segment(g.loop, at, k * g.loopTicks / g.buckets, 0f, true, blendTicks);
        loopKnown = true;
        loopOrigin = at;
        phase0 = k / (float)g.buckets;
        phaseRate = 0f;
        walk(at);
    }

    /**
     * The loop from render time at (a tick's beginning, or a segment's) over the tick's walk, its phase there kept: the
     * steps walked in the tick (the offset from the nearest phase with plants on whole steps shrunk to
     * {@link #ALIGN_KEEP} of itself, by at most half those steps so the loop never turns back), or with the layer in,
     * the cycles of the stride cross-faded by its share (the segment goes on: same serial).
     */
    private void walk(float at) {
        var g = gaits[gait];
        var phase = phaseAt(at);
        var share = g.layerTicks > 0f ? loopShare : 0f;
        phase0 = phase;
        loopOrigin = at;
        if (share < SOUND_SHARE) {
            var walked = (float)((steps - stepsBefore) / 2);
            var aligned = g.plant + (float)((stepsBefore / 2) % 1.0);
            var offset = phase - aligned;
            offset -= 0.5f * Math.round(offset / 0.5f);
            var limit = 0.5f * Math.abs(walked);
            phaseRate = walked - Math.max(-limit, Math.min(limit, offset * (1f - ALIGN_KEEP)));
        } else {
            // Strides in blocks x 20.
            var stride = WALK_SPEED * g.loopTicks + share * (SNEAK_SPEED * g.layerTicks - WALK_SPEED * g.loopTicks);
            phaseRate = (float)(moved * 20 / stride);
            if (aiming) {
                phaseRate = Math.min(phaseRate, AIM_WALK_RATE);
            }
        }
        origin = at;
        start = phase * g.loopTicks;
        rate = phaseRate * g.loopTicks;
    }

    /** Eases from the current pose to idle (a mostly slow walk stopping): the idle clip, then REST. */
    private void ease(float at) {
        state = State.TAP;
        segment(idleName, at, 0f, 1f, false, Math.max(EASE_TICKS, stanceTicks));
        end = at + Math.max(idleTicks, blend);
        stopOrigin = at;
    }

    /** The stop of the loop's bucket at render time at (a tick's beginning). */
    private void beginStop(float at, float blendTicks) {
        var g = gaits[gait];
        var phase = loopKnown ? phaseAt(at) : 0f;
        var exact = phase * g.buckets;
        var k = Math.floorMod(Math.round(exact), g.buckets);
        if (Math.abs(exact - Math.round(exact)) > 0.05f && blendTicks == 0f) {
            blendTicks = SHORT_BLEND_TICKS;
        }
        if (!stop(g, k)) {
            // A model without this stop: straight to idle through YSM's own transition.
            state = State.REST;
            return;
        }
        state = State.STOP;
        stopBucket = k;
        stopRight = g.stopRight[k];
        stopOrigin = at;
        segment(g.stops[k], at, 0f, 1f, false, blendTicks);
        end = at + g.stopTicks[k];
    }

    private void beginTap(float at) {
        state = State.TAP;
        segment(idleName, at, 0f, 1f, false, Math.max(BLEND_TICKS, stanceTicks));
        end = at + Math.max(idleTicks, blend);
    }

    private void segment(String name, float at, float clipTicks, float ticksPerTick, boolean loop, float blendTicks) {
        clip = name;
        origin = at;
        start = clipTicks;
        rate = ticksPerTick;
        looping = loop;
        blend = blendTicks;
        serial++;
    }

    /** Chains segments that end before time: start to loop, stop to settle, settle and tap to rest. */
    private void advance(float time) {
        for (var guard = 0; guard < 4; guard++) {
            if (state == State.START && time >= end) {
                var g = gaits[gait];
                var k = model.handOff(g.start);
                enterLoop(Math.max(k, 0), end, k < 0 ? BLEND_TICKS : 0f);
            } else if (state == State.STOP && time >= end) {
                var g = gaits[gait];
                var side = stopRight ? 1 : 0;
                state = State.SETTLE;
                var at = end;
                segment(g.settle[side], at, 0f, 1f, false, 0f);
                end = at + g.settleTicks[side];
            } else if (state == State.SETTLE && time >= end && stanceTicks > 0f) {
                // The settle ends on idle's first frame; the set's own stance decays in from there.
                var at = end;
                state = State.TAP;
                segment(idleName, at, 0f, 1f, false, stanceTicks);
                end = at + Math.max(idleTicks, stanceTicks);
            } else if ((state == State.SETTLE || state == State.TAP) && time >= end) {
                state = State.REST;
            } else {
                return;
            }
        }
    }

    /** During a start: the loop's timeline as if the loop ran up to the start's end. */
    private void estimateLoop() {
        var g = gaits[gait];
        var k = model.handOff(g.start);
        loopKnown = k >= 0;
        loopOrigin = end;
        phase0 = Math.max(k, 0) / (float)g.buckets;
        phaseRate = 1f / g.buckets;
    }

    private float phaseAt(float time) {
        var phase = phase0 + (time - loopOrigin) * phaseRate;
        return phase - (float)Math.floor(phase);
    }

    /** Looks up the stop of bucket k: loco:gait_stop_k_l or _r, k with two digits or without. */
    private boolean stop(Gait g, int k) {
        if (!g.stopKnown[k]) {
            g.stopKnown[k] = true;
            var padded = String.format(Locale.ROOT, "%s_stop_%02d_", g.name, k);
            var plain = g.name + "_stop_" + k + "_";
            for (var prefix : new String[] {padded, plain}) {
                for (var side = 0; side < 2 && g.stops[k] == null; side++) {
                    var name = prefix + (side == 0 ? "l" : "r");
                    var seconds = model.seconds(name);
                    if (seconds >= 0f) {
                        g.stops[k] = name;
                        g.stopTicks[k] = seconds * 20f;
                        g.stopRight[k] = side == 1;
                    }
                }
            }
        }
        return g.stops[k] != null;
    }

    private Output emit() {
        return switch (state) {
            case NONE, AIR -> pass(PASS);
            case REST -> pass(IDLE);
            default -> {
                var out = output;
                out.kind = LOCO;
                out.clip = clip;
                out.origin = origin;
                out.start = start;
                out.rate = rate;
                out.loop = looping;
                out.layer = state == State.LOOP ? gaits[gait].layer : null;
                out.blend = blend;
                out.serial = serial;
                out.handOffLoop = state == State.START ? gaits[gait].loop : null;
                out.buckets = gaits[gait].buckets;
                yield out;
            }
        };
    }

    private Output pass(int kind) {
        output.kind = kind;
        output.clip = null;
        return output;
    }

    /** For the harness and debugging: the state's name and the segment. */
    public String describe() {
        return state + (state == State.NONE || state == State.REST || state == State.AIR ? "" : " " + clip);
    }

    public int buckets(int gait) {
        return gaits[gait].buckets;
    }

    /** Whether the gait's loop plays and the latest tick seen is tick (a fresh state, not one left from before). */
    public boolean looping(int gait, int tick) {
        return state == State.LOOP && this.gait == gait && ticked && lastTick == tick;
    }

    /** The loop's timeline while {@link #looping}: phase = phase0 + (render ticks - origin) x phase rate. */
    public float loopOrigin() {
        return loopOrigin;
    }

    public float loopPhase0() {
        return phase0;
    }

    /** Loop phase per render tick. */
    public float loopPhaseRate() {
        return phaseRate;
    }

    /** The playing segment's serial (in a loop: the loop's). */
    public int serial() {
        return serial;
    }
}
