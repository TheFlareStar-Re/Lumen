package cn.star.lumen.light.region;

import cn.star.lumen.config.LumenConfig;
import cn.star.lumen.light.engine.LumenBlockLightEngine;
import cn.star.lumen.light.engine.LumenSkyLightEngine;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class OwnedRegionCacheTest {
    @Test
    void evictsIdleRegionsWhileAnotherWorkerRemainsActive() {
        OwnedRegionCache cache = new OwnedRegionCache();
        RuntimeRegionState active = cache.getOrCreate(bounds(0));
        active.retain();
        for (int x = 1; x < 100; x++) {
            assertNotNull(cache.getOrCreate(bounds(x), 3, Long.MAX_VALUE));
            assertTrue(cache.size() <= 3);
            assertSame(active, cache.get(0));
        }
        active.release();
    }

    @Test
    void pendingPublicationPinsArraysAfterWorkerFinishes() {
        OwnedRegionCache cache = new OwnedRegionCache();
        RuntimeRegionState state = cache.getOrCreate(bounds(0));
        state.retain();
        state.retain();
        state.release();
        assertNull(cache.getOrCreate(bounds(1), 1, Long.MAX_VALUE));
        assertSame(state, cache.get(0));
        state.release();
        RuntimeRegionState replacement = cache.getOrCreate(bounds(1), 1, Long.MAX_VALUE);
        assertNotNull(replacement);
        assertSame(state.data().blockLight, replacement.data().blockLight);
        assertNull(cache.get(0));
        assertEquals(1, state.epoch());
    }

    @Test
    void enforcesByteBudgetAndKeepsCacheHits() {
        OwnedRegionCache cache = new OwnedRegionCache();
        long bytes = 5L * bounds(0).volume();
        RuntimeRegionState first = cache.getOrCreate(bounds(0), 128, 2 * bytes);
        assertSame(first, cache.getOrCreate(bounds(0), 128, 2 * bytes));
        cache.getOrCreate(bounds(1), 128, 2 * bytes);
        cache.getOrCreate(bounds(2), 128, 2 * bytes);
        assertEquals(2, cache.size());
        assertEquals(2 * bytes, cache.arrayBytes());
    }

    @Test
    void shapeReplacementWaitsForPublicationAndClearInvalidatesResults() {
        OwnedRegionCache cache = new OwnedRegionCache();
        RuntimeRegionState original = cache.getOrCreate(bounds(0));
        original.retain();
        RegionBounds taller = new RegionBounds(0, 0, 1, 0, 16, 16,
                0, 32, 0, 2, 32, 256, 8192);
        assertNull(cache.getOrCreate(taller, 10, Long.MAX_VALUE));
        original.release();
        RuntimeRegionState replacement = cache.getOrCreate(taller, 10, Long.MAX_VALUE);
        assertNotSame(original, replacement);
        assertEquals(1, original.epoch());
        replacement.retain();
        cache.clear();
        assertEquals(1, replacement.epoch());
        replacement.release();
        assertEquals(0, cache.arrayBytes());
    }

    @Test
    void transfersArraysButResetsCoordinatesContentsAndState() {
        OwnedRegionCache cache = new OwnedRegionCache();
        RuntimeRegionState original = cache.getOrCreate(bounds(0));
        Object source = new Object();
        long epoch = original.epoch();
        original.complete(epoch, source, Map.of(0L, source));
        RegionLightData old = original.data();
        Arrays.fill(old.opacity, (byte) 15);
        Arrays.fill(old.emission, (byte) 14);
        Arrays.fill(old.materialFlags, (byte) 123);
        Arrays.fill(old.blockLight, (byte) 13);
        Arrays.fill(old.skyLight, (byte) 12);
        old.markCoreBlockSectionsDirty();
        old.markCoreSkySectionsDirty();

        RuntimeRegionState replacement = cache.getOrCreate(bounds(-7), 1, Long.MAX_VALUE);
        RegionLightData data = replacement.data();
        assertNotSame(original, replacement);
        assertNotSame(old, data);
        assertSame(old.opacity, data.opacity);
        assertSame(old.emission, data.emission);
        assertSame(old.materialFlags, data.materialFlags);
        assertSame(old.blockLight, data.blockLight);
        assertSame(old.skyLight, data.skyLight);
        assertEquals(bounds(-7), data.bounds);
        assertEquals(0, data.index(-112, 0, 0));
        assertEquals(-7, data.sectionPosFromLinear(0).x());
        assertFalse(replacement.initializedFor(source));
        assertFalse(replacement.initializedForSources(Map.of(0L, source)));
        assertFalse(replacement.inUse());
        assertEquals(0, replacement.epoch());
        assertFalse(original.complete(epoch, source, Map.of(0L, source)));
        assertTrue(data.dirtyBlockSections.isEmpty());
        assertTrue(data.dirtySkySections.isEmpty());
        assertNotSame(old.dirtyBlockSections, data.dirtyBlockSections);
        assertNotSame(old.dirtySkySections, data.dirtySkySections);
    }

    @Test
    void repeatedChurnKeepsOnlyBudgetedArraySets() {
        OwnedRegionCache cache = new OwnedRegionCache();
        Set<Object> arrays = Collections.newSetFromMap(new IdentityHashMap<>());
        long bytes = 5L * bounds(0).volume();
        for (int x = 0; x < 1000; x++) {
            RegionLightData data = cache.getOrCreate(bounds(x), 128, 3 * bytes).data();
            Collections.addAll(arrays, data.opacity, data.emission, data.materialFlags, data.blockLight, data.skyLight);
            assertTrue(cache.arrayBytes() <= 3 * bytes);
        }
        assertEquals(15, arrays.size());
        assertEquals(3, cache.size());
        cache.clear();
        RegionLightData afterClear = cache.getOrCreate(bounds(0), 128, 3 * bytes).data();
        assertFalse(arrays.contains(afterClear.blockLight));
        assertEquals(bytes, cache.arrayBytes());
    }

    @Test
    void incompatibleShapeDoesNotBorrowEqualCapacityArrays() {
        OwnedRegionCache cache = new OwnedRegionCache();
        RuntimeRegionState original = cache.getOrCreate(bounds(0));
        RegionBounds shiftedHeight = new RegionBounds(1, 0, 1, 0, 16, 16,
                -16, 0, -1, 1, 16, 256, 4096);
        RuntimeRegionState replacement = cache.getOrCreate(shiftedHeight, 1, Long.MAX_VALUE);
        assertNotSame(original.data().opacity, replacement.data().opacity);
        assertNotSame(original.data().materialFlags, replacement.data().materialFlags);
        assertNotSame(original.data().blockLight, replacement.data().blockLight);
        assertEquals(5L * shiftedHeight.volume(), cache.arrayBytes());
    }

    @Test
    void reusedRegionComputesSameLightAsFreshRegion() {
        OwnedRegionCache cache = new OwnedRegionCache();
        RegionLightData old = cache.getOrCreate(bounds(0)).data();
        old.emission[old.localIndex(1, 8, 8)] = 14;
        LumenBlockLightEngine block = new LumenBlockLightEngine();
        LumenSkyLightEngine sky = new LumenSkyLightEngine();
        block.compute(old);
        sky.compute(old);

        RegionLightData reused = cache.getOrCreate(bounds(5), 1, Long.MAX_VALUE).data();
        RegionLightData fresh = new RegionLightData(bounds(5));
        for (RegionLightData data : new RegionLightData[]{reused, fresh}) {
            data.beginFullPopulate();
            Arrays.fill(data.opacity, (byte) 0);
            Arrays.fill(data.emission, (byte) 0);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    data.opacity[data.localIndex(x, 12, z)] = 15;
                }
            }
            data.emission[data.localIndex(12, 3, 8)] = 10;
            data.markEmittingSectionLocal(12, 3, 8);
            block.compute(data);
            sky.compute(data);
        }
        assertArrayEquals(fresh.blockLight, reused.blockLight);
        assertArrayEquals(fresh.skyLight, reused.skyLight);
        assertEquals(fresh.dirtyBlockSections, reused.dirtyBlockSections);
        assertEquals(fresh.dirtySkySections, reused.dirtySkySections);
    }

    @Test
    void evictIdleRemovesExpiredIdleRegionsAndInvalidatesState() {
        OwnedRegionCache cache = new OwnedRegionCache();
        RuntimeRegionState state = cache.getOrCreate(bounds(0));
        Object source = new Object();
        assertTrue(state.complete(state.epoch(), source, Map.of(0L, source)));
        long ttl = 5_000_000_000L;
        long accessedAt = state.lastAccessNanos();

        assertEquals(0, cache.evictIdle(accessedAt + ttl, 0L));
        assertEquals(0, cache.evictIdle(accessedAt + ttl, -1L));
        assertEquals(0, cache.evictIdle(accessedAt + ttl - 1L, ttl));
        assertEquals(1, cache.size());
        assertTrue(state.initialized());

        assertEquals(1, cache.evictIdle(accessedAt + ttl, ttl));
        assertEquals(0, cache.size());
        assertEquals(0, cache.arrayBytes());
        assertNull(cache.get(bounds(0).coreRegionKey()));
        assertFalse(state.initialized());
        assertEquals(1, state.epoch());
    }

    @Test
    void evictIdleSkipsInUseRegionsUntilReleased() {
        OwnedRegionCache cache = new OwnedRegionCache();
        RuntimeRegionState state = cache.getOrCreate(bounds(0));
        Object source = new Object();
        assertTrue(state.complete(state.epoch(), source, Map.of(0L, source)));
        state.retain();
        long ttl = 5_000_000_000L;
        long accessedAt = state.lastAccessNanos();

        assertEquals(0, cache.evictIdle(accessedAt + ttl, ttl));
        assertEquals(1, cache.size());
        assertEquals(5L * bounds(0).volume(), cache.arrayBytes());
        assertTrue(state.initialized());

        state.release();
        assertEquals(1, cache.evictIdle(state.lastAccessNanos() + ttl, ttl));
        assertEquals(0, cache.size());
        assertEquals(0, cache.arrayBytes());
        assertFalse(state.initialized());
    }

    @Test
    void touchRefreshesIdleTimerAndProtectsHotRegion() {
        OwnedRegionCache cache = new OwnedRegionCache();
        RuntimeRegionState cold = cache.getOrCreate(bounds(0));
        RuntimeRegionState hot = cache.getOrCreate(bounds(1));
        while (System.nanoTime() <= cold.lastAccessNanos()) {
            Thread.onSpinWait();
        }
        hot.touch();
        long delta = hot.lastAccessNanos() - cold.lastAccessNanos();
        assertTrue(delta > 0L);
        long ttl = Math.max(1_000_000_000L, delta + 1_000_000_000L);
        long bytes = 5L * bounds(0).volume();

        assertEquals(1, cache.evictIdle(cold.lastAccessNanos() + ttl, ttl));
        assertNull(cache.get(bounds(0).coreRegionKey()));
        assertSame(hot, cache.get(bounds(1).coreRegionKey()));
        assertEquals(bytes, cache.arrayBytes());

        assertEquals(1, cache.evictIdle(hot.lastAccessNanos() + ttl, ttl));
        assertEquals(0, cache.size());
        assertEquals(0, cache.arrayBytes());
    }

    @Test
    void trimToBudgetAfterTighteningEvictsOldestIdleAndReusesArraysOnNextAdmission() {
        OwnedRegionCache cache = new OwnedRegionCache();
        long bytes = 5L * bounds(0).volume();
        RuntimeRegionState[] states = new RuntimeRegionState[5];
        long previousAccess = Long.MIN_VALUE;
        for (int i = 0; i < states.length; i++) {
            while (System.nanoTime() <= previousAccess) {
                Thread.onSpinWait();
            }
            states[i] = cache.getOrCreate(bounds(i), 128, 5 * bytes);
            previousAccess = states[i].lastAccessNanos();
        }
        assertEquals(5, cache.size());
        assertEquals(5 * bytes, cache.arrayBytes());

        cache.trimToBudget(128, 2 * bytes);
        assertEquals(2, cache.size());
        assertEquals(2 * bytes, cache.arrayBytes());
        for (int i = 0; i < 3; i++) {
            assertNull(cache.get(bounds(i).coreRegionKey()));
            assertEquals(1, states[i].epoch());
        }
        assertSame(states[3], cache.get(bounds(3).coreRegionKey()));
        assertSame(states[4], cache.get(bounds(4).coreRegionKey()));

        RuntimeRegionState admitted = cache.getOrCreate(bounds(5), 128, 2 * bytes);
        assertNotNull(admitted);
        assertEquals(2, cache.size());
        assertEquals(2 * bytes, cache.arrayBytes());
        assertNull(cache.get(bounds(3).coreRegionKey()));
        assertSame(states[3].data().blockLight, admitted.data().blockLight);
        assertSame(states[3].data().skyLight, admitted.data().skyLight);
    }

    @Test
    void configBudgetAndIdleTimeoutDefaultsAndOverrides() {
        int savedBudgetMB = LumenConfig.cacheBudgetMB;
        int savedTimeoutSeconds = LumenConfig.regionIdleTimeoutSeconds;
        String savedCacheBytesProp = System.getProperty("lumen.runtime.cacheBytes");
        String savedTimeoutProp = System.getProperty("lumen.runtime.regionIdleTimeoutSeconds");
        try {
            System.clearProperty("lumen.runtime.cacheBytes");
            System.clearProperty("lumen.runtime.regionIdleTimeoutSeconds");
            assertEquals(12, LumenConfig.maxCachedRegions);
            assertEquals(24, LumenConfig.cacheBudgetMB);
            assertEquals(24L * 1024 * 1024, LumenConfig.cacheBudgetBytes());
            assertEquals(20, LumenConfig.regionIdleTimeoutSeconds);
            assertEquals(20_000_000_000L, LumenConfig.regionIdleTimeoutNanos());

            System.setProperty("lumen.runtime.cacheBytes", "16777216");
            System.setProperty("lumen.runtime.regionIdleTimeoutSeconds", "0");
            assertEquals(16_777_216L, LumenConfig.cacheBudgetBytes());
            assertEquals(0L, LumenConfig.regionIdleTimeoutNanos());

            System.setProperty("lumen.runtime.regionIdleTimeoutSeconds", "45");
            assertEquals(45_000_000_000L, LumenConfig.regionIdleTimeoutNanos());
        } finally {
            restoreProperty("lumen.runtime.cacheBytes", savedCacheBytesProp);
            restoreProperty("lumen.runtime.regionIdleTimeoutSeconds", savedTimeoutProp);
            LumenConfig.cacheBudgetMB = savedBudgetMB;
            LumenConfig.regionIdleTimeoutSeconds = savedTimeoutSeconds;
        }
    }

    @Test
    void regionLightDataPoolReusesMatchingVolumeAndEvictsIdle() {
        RegionLightDataPool pool = new RegionLightDataPool(2);
        RegionLightData first = pool.acquire(bounds(0));
        RegionLightData second = pool.acquire(bounds(1));
        RegionLightData third = pool.acquire(bounds(2));
        Arrays.fill(first.skyLight, (byte) 9);
        pool.release(first);
        pool.release(second);
        pool.release(third);
        assertEquals(2, pool.size());

        RegionLightData borrowed = pool.acquire(bounds(3));
        assertSame(third.blockLight, borrowed.blockLight);
        assertSame(third.skyLight, borrowed.skyLight);
        assertTrue(borrowed.dirtyBlockSections.isEmpty());
        assertTrue(borrowed.dirtySkySections.isEmpty());
        assertEquals(1, pool.size());

        // 单并发高频复用时 LIFO 只触碰队尾热条目，队头冷条目仍会在空闲超时后被驱逐。
        RegionLightData cold = pool.acquire(bounds(7));
        pool.release(cold);
        pool.release(borrowed);
        assertEquals(2, pool.size());
        long hotWindowNanos = 20_000_000L;
        try {
            Thread.sleep(30L);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
        RegionLightData hotBorrow = pool.acquire(bounds(8));
        assertSame(borrowed.blockLight, hotBorrow.blockLight);
        pool.release(hotBorrow);
        assertEquals(1, pool.evictIdle(System.nanoTime(), hotWindowNanos, 0));
        assertEquals(1, pool.size());
        RegionLightData remaining = pool.acquire(bounds(9));
        assertSame(hotBorrow.blockLight, remaining.blockLight);
        pool.clear();

        RegionLightData worldgenNoFlags = pool.acquire(bounds(6), false);
        assertNull(worldgenNoFlags.materialFlags);
        assertEquals(4L * bounds(6).volume(), worldgenNoFlags.arrayBytes());
        pool.release(borrowed);
        pool.release(worldgenNoFlags);
        assertEquals(2, pool.size());

        assertEquals(0, pool.evictIdle(System.nanoTime() + 1_000_000_000L, 0L));
        assertEquals(1, pool.evictIdle(System.nanoTime() + 60_000_000_000L, 20_000_000_000L, 1));
        assertEquals(1, pool.size());
        assertEquals(1, pool.evictIdle(System.nanoTime() + 60_000_000_000L, 20_000_000_000L));
        assertEquals(0, pool.size());

        OwnedRegionCache cache = new OwnedRegionCache(pool);
        RuntimeRegionState unloadedState = cache.getOrCreate(bounds(4));
        cache.onChunkUnloaded(4, 0);
        assertEquals(1, pool.size());

        RuntimeRegionState reusedFromUnload = cache.getOrCreate(bounds(5));
        assertSame(unloadedState.data().blockLight, reusedFromUnload.data().blockLight);
        assertEquals(0, pool.size());

        // 空闲 TTL 淘汰先回池复用，真正释放由 RegionLightDataPool.evictIdle 控制。
        assertEquals(1, cache.evictIdle(reusedFromUnload.lastAccessNanos() + 25_000_000_000L, 20_000_000_000L));
        assertEquals(1, pool.size());
        assertEquals(1, pool.evictIdle(System.nanoTime() + 60_000_000_000L, 20_000_000_000L, 0));
        assertEquals(0, pool.size());
    }

    @Test
    void regionLightDataPoolReusesSpareMaterialFlagsAcrossModes() {
        RegionLightDataPool pool = new RegionLightDataPool(2);
        RegionLightData runtime = pool.acquire(bounds(0), true);
        byte[] originalFlags = runtime.materialFlags;
        assertNotNull(originalFlags);
        pool.release(runtime);
        assertEquals(1, pool.size());
        assertEquals(0, pool.spareFlagsSize());

        RegionLightData worldgen = pool.acquire(bounds(1), false);
        assertNull(worldgen.materialFlags);
        assertSame(runtime.blockLight, worldgen.blockLight);
        assertEquals(0, pool.size());
        assertEquals(1, pool.spareFlagsSize());

        pool.release(worldgen);
        assertEquals(1, pool.size());
        assertEquals(1, pool.spareFlagsSize());

        RegionLightData runtimeAgain = pool.acquire(bounds(2), true);
        assertSame(worldgen.blockLight, runtimeAgain.blockLight);
        assertSame(originalFlags, runtimeAgain.materialFlags);
        assertEquals(0, pool.size());
        assertEquals(0, pool.spareFlagsSize());

        // 验证 spareMaterialFlags 超时驱逐与 clear。
        pool.release(runtimeAgain);
        RegionLightData worldgenAgain = pool.acquire(bounds(3), false);
        assertNull(worldgenAgain.materialFlags);
        assertEquals(1, pool.spareFlagsSize());
        pool.evictIdle(System.nanoTime() + 60_000_000_000L, 20_000_000_000L, 1);
        assertEquals(1, pool.spareFlagsSize());
        pool.evictIdle(System.nanoTime() + 60_000_000_000L, 20_000_000_000L, 0);
        assertEquals(0, pool.spareFlagsSize());

        pool.release(runtimeAgain);
        pool.acquire(bounds(4), false);
        assertEquals(1, pool.spareFlagsSize());
        pool.clear();
        assertEquals(0, pool.size());
        assertEquals(0, pool.spareFlagsSize());
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static RegionBounds bounds(int chunkX) {
        return new RegionBounds(chunkX, 0, 1, 0, 16, 16,
                0, 16, 0, 1, 16, 256, 4096);
    }
}
