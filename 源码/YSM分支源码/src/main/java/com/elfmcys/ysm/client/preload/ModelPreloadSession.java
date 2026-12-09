package com.elfmcys.ysm.client.preload;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.model.catalog.ConversionAdmission;
import com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.client.ClientModelRenderTargetManager;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.service.ClientModelService;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;

/**
 * The preload step after joining a server: once the server's model list is published, a blocking screen
 * ({@link ModelPreloadScreen}, "模型预加载中", replacing the terrain screen) warms every server model this process has not
 * warmed yet, so that later switches and players coming into view read bakes, BC7 textures (or decoded ones) and
 * compiled expressions instead of producing them. Order: the local player's selection, then the models players in
 * tracking range wear (looked at again before each start), then the rest of the list by path. While the screen is up
 * the boost workers run decode and bake on every core but one; each model gets {@link #MODEL_TIMEOUT_MILLIS} and is
 * skipped on failure or timeout, so one bad model cannot hold the screen. Skip ends it at once. Nothing preloads once
 * the screen is gone: the world's loads are on demand only, by priority (ClientResourceScheduler). The client option
 * ModelPreload turns the step off; -Dysm.preload=false turns it off regardless. Client thread only.
 */
@Mod.EventBusSubscriber(value = Dist.CLIENT)
public final class ModelPreloadSession {
    private static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("ysm.preload"));
    /** A model's warm job still running after this long is cancelled and skipped (a 4096 model warms in 1-3 s). */
    static final long MODEL_TIMEOUT_MILLIS = 20_000;
    /**
     * Memory a warm job reserves (ConversionAdmission): the decoded atlas and specular map of a 4096 x 4096 model when
     * it has no BC7 copy, the geometry definition it reads and the bakes it makes.
     */
    private static final long WARM_BYTES = 256L << 20;
    /** Content identities warmed in this process; a later join skips them. */
    private static final Set<Object> WARMED = new HashSet<>();

    private enum Phase {
        /** Not in a world. */
        IDLE,
        /** In a world, waiting for the server's model list (and a free screen). */
        WAITING,
        RUNNING,
        /** Done or skipped for this connection. */
        DONE
    }

    private static Phase phase = Phase.IDLE;
    @Nullable
    private static ModelPreloadSession active;

    private record Job(ModelId model, String path, int index, long startedNanos,
        CompletableFuture<ClientModelRenderTargetManager.Warmed> future) {
    }

    private final ClientModelService service;
    private final ArrayDeque<ModelId> rest = new ArrayDeque<>();
    private final Map<ModelId, ClientCatalogEntry> candidates = new LinkedHashMap<>();
    private final Set<ModelId> started = new HashSet<>();
    private final Map<ModelId, Job> running = new LinkedHashMap<>();
    private final int total;
    private final int workers;
    private final long startedNanos = System.nanoTime();
    private int finished;
    private int warmed;
    private int failed;
    private int timedOut;
    private boolean ended;
    private String current = "";
    private long fetchMs;
    private long animationMs;
    private long bakeMs;
    private long textureMs;
    private int baked;
    private int decoded;
    private int bc7;
    private int cached;

    private ModelPreloadSession(ClientModelService service) {
        this.service = service;
        workers = Math.max(1, service.preloadWorkers(true));
        service.catalog().models().values().stream().filter(entry -> !entry.builtin())
            .filter(entry -> !WARMED.contains(identity(entry)))
            .sorted(Comparator.comparing(ClientCatalogEntry::displayPath))
            .forEach(entry -> candidates.put(entry.modelHash(), entry));
        rest.addAll(candidates.keySet());
        total = candidates.size();
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END)
            return;
        var minecraft = Minecraft.getInstance();
        var service = YesSteveModel.isAvailable() ? ClientModelService.current().orElse(null) : null;
        if (service == null || minecraft.level == null || minecraft.player == null) {
            if (active != null)
                active.end("left the world");
            active = null;
            phase = Phase.IDLE;
            return;
        }
        if (phase == Phase.IDLE)
            phase = Phase.WAITING;
        if (phase == Phase.WAITING) {
            if (!ENABLED || !ClientConfig.MODEL_PRELOAD.get()) {
                phase = Phase.DONE;
                return;
            }
            // The server's list (and with it the pack keys it grants) is needed; a screen the player opened is left.
            var screen = minecraft.screen;
            if (!service.catalog().remotePublished() || screen != null && !(screen instanceof ReceivingLevelScreen))
                return;
            active = new ModelPreloadSession(service);
            phase = Phase.RUNNING;
            if (active.total == 0) {
                active.end(null);
                active = null;
                phase = Phase.DONE;
                return;
            }
            service.preloadBoost(true);
            minecraft.setScreen(new ModelPreloadScreen(active));
        }
        if (phase == Phase.RUNNING && active != null) {
            if (active.service != service)
                active.end("the model service changed");
            else
                active.advance();
            if (active.ended) {
                if (minecraft.screen instanceof ModelPreloadScreen screen && screen.session() == active)
                    minecraft.setScreen(null);
                active = null;
                phase = Phase.DONE;
            }
        }
    }

    /** One tick: takes in finished jobs, cancels timed-out ones, starts the next models. */
    private void advance() {
        if (ended)
            return;
        var now = System.nanoTime();
        for (var it = running.values().iterator(); it.hasNext();) {
            var job = it.next();
            if (job.future.isDone()) {
                it.remove();
                settle(job, now);
            } else if (now - job.startedNanos >= MODEL_TIMEOUT_MILLIS * 1_000_000L) {
                it.remove();
                job.future.cancel(false);
                finished++;
                timedOut++;
                YesSteveModel.LOGGER.warn("[YSM] preload {}/{} {}: timed out after {} s, skipped", job.index, total,
                    job.path, MODEL_TIMEOUT_MILLIS / 1000);
            }
        }
        while (running.size() < workers) {
            var model = next();
            if (model == null)
                break;
            var permit = ConversionAdmission.shared().tryAcquirePreload(WARM_BYTES);
            if (permit == null && !running.isEmpty()) {
                // memory is reserved by the other jobs (or a conversion waits): try the same model again next tick
                started.remove(model);
                rest.addFirst(model);
                break;
            }
            var entry = candidates.get(model);
            var index = finished + running.size() + 1;
            CompletableFuture<ClientModelRenderTargetManager.Warmed> future;
            try {
                future = service.warm(service.resourceRequest(model, RenderTargetIds.PLAYER, texture(model),
                    ModelResourcePurpose.FULL, AbstractClientPlayer.class));
            } catch (RuntimeException refused) {
                // denied by the server's policy now, or the session ended under it
                if (permit != null)
                    permit.close();
                finished++;
                failed++;
                YesSteveModel.LOGGER.info("[YSM] preload {}/{} {}: not started ({})", index, total,
                    entry.displayPath(), refused.toString());
                continue;
            }
            if (permit != null)
                future.whenComplete((result, failure) -> permit.close());
            running.put(model, new Job(model, entry.displayPath(), index, System.nanoTime(), future));
            current = entry.displayPath();
        }
        if (running.isEmpty() && rest.isEmpty())
            end(null);
    }

    /** The next model to warm: the local player's selection, then models worn in range, then the list by path. */
    private @Nullable ModelId next() {
        var selection = selection().modelId();
        if (selection != null && candidates.containsKey(selection) && started.add(selection)) {
            rest.remove(selection);
            return selection;
        }
        var demands = service.demands();
        for (var worn : demands == null ? List.<PublishedModelId>of() : demands.entityModels()) {
            if (worn instanceof PublishedModelId.Model model && candidates.containsKey(model.hash())
                && started.add(model.hash())) {
                rest.remove(model.hash());
                return model.hash();
            }
        }
        while (!rest.isEmpty()) {
            var model = rest.poll();
            if (started.add(model))
                return model;
        }
        return null;
    }

    private String texture(ModelId model) {
        var selection = selection();
        return model.equals(selection.modelId()) ? selection.texture() : "";
    }

    /** The local player's selection; the intrinsic default once the session is gone. */
    private SelectionTarget selection() {
        var owner = service.selection();
        return owner == null ? new SelectionTarget(null, "") : owner.authority();
    }

    private void settle(Job job, long now) {
        finished++;
        var elapsed = (now - job.startedNanos) / 1_000_000L;
        try {
            var warmedResult = job.future.join();
            var result = warmedResult.result();
            warmed++;
            WARMED.add(identity(candidates.get(job.model)));
            fetchMs += warmedResult.fetchMillis();
            animationMs += result.animationMs();
            bakeMs += result.bakeMs();
            textureMs += result.textureMs();
            baked += result.baked();
            decoded += result.decoded();
            bc7 += result.bc7();
            cached += result.cached();
            YesSteveModel.LOGGER.debug("[YSM] preload {}/{} {}: {} ms (fetch {} ms, animation {} ms, bake {} ms: {} of {} "
                + "baked, textures {} ms: {} bc7, {} decoded, {} cached)", job.index, total, job.path, elapsed,
                warmedResult.fetchMillis(), result.animationMs(), result.bakeMs(), result.baked(),
                result.bakesChecked(), result.textureMs(), result.bc7(), result.decoded(), result.cached());
        } catch (CancellationException | CompletionException failure) {
            failed++;
            var cause = failure.getCause() == null ? failure : failure.getCause();
            YesSteveModel.LOGGER.warn("[YSM] preload {}/{} {}: failed after {} ms, skipped: {}", job.index, total,
                job.path, elapsed, cause.toString());
        }
    }

    /** Skip pressed: running jobs are cancelled and the world opens now; the models load on demand instead. */
    void skip() {
        end("skipped");
    }

    /**
     * Ends the step: cancels running jobs, parks the boost workers and logs the summary.
     *
     * @param stopped why it stopped early (skip, left the world), or null when every model was tried
     */
    private void end(@Nullable String stopped) {
        if (ended)
            return;
        ended = true;
        for (var job : running.values())
            job.future.cancel(false);
        running.clear();
        service.preloadBoost(false);
        if (total == 0)
            return;
        var seconds = (System.nanoTime() - startedNanos) / 1_000_000L / 1000.0;
        YesSteveModel.LOGGER.info("[YSM] model preload {}: {} of {} models warmed in {} s on {} workers ({} failed, {} "
            + "timed out, {} not reached); summed over models: fetch {} ms, animation {} ms, bake {} ms ({} baked), "
            + "textures {} ms ({} bc7, {} decoded, {} cached)", stopped == null ? "finished" : stopped, warmed, total,
            String.format(Locale.ROOT, "%.1f", seconds), workers, failed, timedOut, total - finished, fetchMs,
            animationMs, bakeMs, baked, textureMs, bc7, decoded, cached);
    }

    private static Object identity(ClientCatalogEntry entry) {
        return entry.content().representation().identity();
    }

    // Screen view

    int total() {
        return total;
    }

    int finished() {
        return finished;
    }

    int failed() {
        return failed + timedOut;
    }

    long elapsedSeconds() {
        return (System.nanoTime() - startedNanos) / 1_000_000_000L;
    }

    /** The models in progress, the most recently started first (at most three). */
    List<String> inProgress() {
        var paths = new ArrayList<String>();
        for (var job : running.values())
            paths.add(0, job.path);
        if (paths.isEmpty() && !current.isEmpty())
            paths.add(current);
        return paths.size() > 3 ? paths.subList(0, 3) : paths;
    }

    boolean ended() {
        return ended;
    }
}
