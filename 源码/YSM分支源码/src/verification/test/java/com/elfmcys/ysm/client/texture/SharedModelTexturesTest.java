package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.model.resource.client.DelayedReleaseQueue;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SharedModelTexturesTest {
    private static final int DELAY = 2;

    private final List<ResourceLocation> released = new ArrayList<>();
    private final SharedModelTextures table =
        new SharedModelTextures(released::add, new DelayedReleaseQueue<>(DELAY));

    @BeforeAll
    static void establishRenderOwner() {
        if (!RenderSystem.isOnRenderThread()) {
            RenderSystem.initRenderThread();
        }
    }

    @Test
    void oneHandlePerKeyIsSharedAndCountedOnce() {
        var handle = install("set", 100, "set/base");
        assertSame(handle, table.acquire("set"));
        assertSame(handle, table.acquire("set"));
        assertNull(table.acquire("other"));
        assertEquals(new SharedModelTextures.Stats(1, 100, 1, 0), table.stats());
        assertEquals(location("set/base"), handle.location());
        assertEquals(100, handle.bytes());
    }

    @Test
    void theLastReleaseDeletesOnlyAfterTheDelayAndReleasesEveryRegistration() {
        var handle = install("set", 100, "set/base", "set/normal", "set/specular");
        var second = table.acquire("set");
        table.release(second);
        tick(DELAY + 1);
        assertEquals(List.of(), released);
        assertEquals(new SharedModelTextures.Stats(1, 100, 0, 0), table.stats());

        table.release(handle);
        assertEquals(new SharedModelTextures.Stats(1, 100, 0, 1), table.stats());
        tick(DELAY);
        assertEquals(List.of(), released);
        tick(1);
        assertEquals(List.of(location("set/specular"), location("set/normal"), location("set/base")), released);
        assertEquals(new SharedModelTextures.Stats(0, 0, 0, 0), table.stats());
        assertNull(table.acquire("set"));
    }

    @Test
    void takingAnIdleHandleBeforeItsDeletionRevivesIt() {
        var handle = install("set", 100, "set/base");
        table.release(handle);
        tick(DELAY);
        assertSame(handle, table.acquire("set"));
        tick(DELAY * 3);
        assertEquals(List.of(), released);
        assertEquals(new SharedModelTextures.Stats(1, 100, 0, 0), table.stats());

        table.release(handle);
        tick(DELAY + 1);
        assertEquals(List.of(location("set/base")), released);
    }

    @Test
    void aDeletedKeyIsInstalledAfreshAsANewHandle() {
        var first = install("set", 100, "set/1");
        table.release(first);
        tick(DELAY + 1);
        var second = install("set", 100, "set/2");
        assertEquals(location("set/2"), second.location());
        assertSame(second, table.acquire("set"));
    }

    @Test
    void releasingMoreOftenThanAcquiredOrInstallingTwiceFails() {
        var handle = install("set", 100, "set/base");
        assertThrows(IllegalStateException.class, () -> install("set", 100, "set/other"));
        table.release(handle);
        assertThrows(IllegalStateException.class, () -> table.release(handle));
        tick(DELAY + 1);
        assertThrows(IllegalStateException.class, () -> table.release(handle));
    }

    private SharedModelTextures.Handle install(String key, long bytes, String... paths) {
        var locations = new ArrayList<ResourceLocation>();
        for (var path : paths) {
            locations.add(location(path));
        }
        return table.install(key, new AbstractTexture() {
            @Override
            public void load(ResourceManager resourceManager) {
            }
        }, locations, bytes);
    }

    private void tick(int ticks) {
        for (var tick = 0; tick < ticks; tick++) {
            table.tick();
        }
    }

    @SuppressWarnings("removal")
    private static ResourceLocation location(String path) {
        return new ResourceLocation("ysm", path);
    }
}
