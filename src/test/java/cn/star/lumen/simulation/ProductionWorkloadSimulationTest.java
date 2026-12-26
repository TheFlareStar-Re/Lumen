package cn.star.lumen.simulation;

import cn.star.lumen.config.LumenConfig;
import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.engine.LumenBlockLightEngine;
import cn.star.lumen.light.engine.LumenPublishEngine;
import cn.star.lumen.light.engine.LumenSkyLightEngine;
import cn.star.lumen.light.region.OwnedRegionCache;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.region.RegionLightDataPool;
import cn.star.lumen.light.region.RuntimeRegionState;
import cn.star.lumen.light.runtime.LumenRelightResult;
import cn.star.lumen.light.runtime.LumenSectionData;
import cn.star.lumen.light.storage.IncrementalSectionStorageSync;
import cn.star.lumen.light.storage.OptimisticLong2IntOpenHashMap;
import cn.star.lumen.light.storage.OptimisticLong2ObjectOpenHashMap;
import cn.star.lumen.light.storage.SharedUniformDataLayer;
import cn.star.lumen.light.util.IntBucketQueue;
import com.sun.management.ThreadMXBean;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.IdMapper;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.lighting.BlockLightSectionStorage;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.lighting.SkyLightSectionStorage;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ProductionWorkloadSimulationTest {
    private static final long OVERWORLD_VOLUME = 48L * 48L * 384L;
    private static final long NETHER_VOLUME = 48L * 48L * 256L;
    private static final long STEADY_RESIDENT_LIMIT_BYTES = 30L * 1024L * 1024L;
    private static final long CACHE_TTL_NANOS = 20_000_000_000L;
    private static final long POOL_TTL_NANOS = 40_000_000_000L;

    // 静态常量 MethodHandle 可被 HotSpot C2 完全常量折叠，消除反射调用自身分配噪声。
    private static final Class<?> SNAPSHOT_CLASS = findClass("cn.star.lumen.light.engine.RuntimeSectionSnapshot");
    private static final MethodHandle BORROW_LONG = unreflectStaticHandle(SNAPSHOT_CLASS, "borrowLongArray", int.class);
    private static final MethodHandle RETURN_LONG = unreflectStaticHandle(SNAPSHOT_CLASS, "returnLongArray", long[].class);
    private static final MethodHandle BORROW_INT = unreflectStaticHandle(SNAPSHOT_CLASS, "borrowIntArray", int.class);
    private static final MethodHandle RETURN_INT = unreflectStaticHandle(SNAPSHOT_CLASS, "returnIntArray", int[].class);
    private static final MethodHandle BORROW_SHORT = unreflectStaticHandle(SNAPSHOT_CLASS, "borrowShortArray");
    private static final MethodHandle RETURN_SHORT = unreflectStaticHandle(SNAPSHOT_CLASS, "returnShortArray", short[].class);

    @Test
    void overworldAndNetherLongRunningPoolAndCacheSimulation() throws Exception {
        int savedBudgetMB = LumenConfig.cacheBudgetMB;
        int savedMaxRegions = LumenConfig.maxCachedRegions;
        String savedCacheBytesProp = System.getProperty("lumen.runtime.cacheBytes");
        try {
            System.clearProperty("lumen.runtime.cacheBytes");
            LumenConfig.cacheBudgetMB = 24;
            LumenConfig.maxCachedRegions = 12;
            long budgetBytes = LumenConfig.cacheBudgetBytes();
            int maxEntries = LumenConfig.maxCachedRegions;
            assertEquals(24L * 1024L * 1024L, budgetBytes);
            assertEquals(12, maxEntries);

            RegionLightDataPool pool = new RegionLightDataPool(12);
            OwnedRegionCache overworldCache = new OwnedRegionCache(pool);
            OwnedRegionCache netherCache = new OwnedRegionCache(pool);

            IdentityHashMap<byte[], Integer> uniqueArrays = new IdentityHashMap<>();
            IdentityHashMap<byte[], Integer> uniqueMaterialFlags = new IdentityHashMap<>();
            AtomicLong baselineNoPoolBytes = new AtomicLong();

            ExecutorService worldgenPool = Executors.newFixedThreadPool(12);
            long peakBurstResidentBytes = 0L;
            long maxPostEvictSteadyBytes = 0L;
            long maxActiveSteadyBytes = 0L;
            int totalWorldgenTasks = 0;
            int totalRuntimeMisses = 0;
            int totalRuntimeHits = 0;

            try {
                // 阶段 1：连续 10 轮 12 并发世界生成突发 + 高频运行时变更 + 区块卸载，验证长周期高复用率。
                int burstRounds = 10;
                for (int round = 0; round < burstRounds; round++) {
                    final int roundId = round;
                    CyclicBarrier barrier = new CyclicBarrier(12);
                    List<Future<?>> futures = new ArrayList<>(12);
                    for (int worker = 0; worker < 12; worker++) {
                        final int workerId = worker;
                        futures.add(worldgenPool.submit(() -> {
                            boolean nether = workerId >= 8;
                            int cx = roundId * 32 + workerId * 2;
                            int cz = (roundId & 3) * 16 + (nether ? 100 : 0);
                            RegionBounds bounds = nether ? netherBounds(cx, cz) : overworldBounds(cx, cz);
                            barrier.await(10, TimeUnit.SECONDS);
                            RegionLightData data = pool.acquire(bounds, false);
                            try {
                                assertNull(data.materialFlags);
                                baselineNoPoolBytes.addAndGet(4L * bounds.volume());
                                synchronized (uniqueArrays) {
                                    recordArrays(uniqueArrays, uniqueMaterialFlags, data);
                                }
                                // 模拟世界生成阶段写入部分脏数据，检验池复用后的计算隔离性。
                                data.opacity[0] = 15;
                                data.skyLight[0] = (byte) ((roundId + workerId) & 15);
                                data.blockLight[0] = (byte) ((workerId + 3) & 15);
                            } finally {
                                pool.release(data);
                            }
                            return null;
                        }));
                    }
                    for (Future<?> future : futures) {
                        future.get(15, TimeUnit.SECONDS);
                    }
                    totalWorldgenTasks += 12;

                    // 运行时高频方块变更：主世界 6 区 + 下界 4 区触发 miss/预算淘汰回池，穿插热区命中。
                    for (int i = 0; i < 6; i++) {
                        int cx = round * 16 + i * 3;
                        RegionBounds bounds = overworldBounds(cx, round * 3);
                        boolean miss = overworldCache.get(bounds.coreRegionKey()) == null;
                        RuntimeRegionState state = overworldCache.getOrCreate(bounds, maxEntries, budgetBytes);
                        assertNotNull(state);
                        assertNotNull(state.data().materialFlags);
                        if (miss) {
                            baselineNoPoolBytes.addAndGet(5L * bounds.volume());
                            totalRuntimeMisses++;
                        }
                        state.retain();
                        synchronized (uniqueArrays) {
                            recordArrays(uniqueArrays, uniqueMaterialFlags, state.data());
                        }
                        state.release();
                        assertTrue(overworldCache.arrayBytes() <= budgetBytes);
                        assertTrue(overworldCache.size() <= maxEntries);
                    }
                    for (int hit = 0; hit < 16; hit++) {
                        int cx = round * 16 + (2 + (hit & 3)) * 3;
                        RegionBounds bounds = overworldBounds(cx, round * 3);
                        RuntimeRegionState hitState = overworldCache.getOrCreate(bounds, maxEntries, budgetBytes);
                        assertNotNull(hitState);
                        totalRuntimeHits++;
                    }
                    for (int i = 0; i < 4; i++) {
                        int cx = round * 16 + i * 3;
                        RegionBounds bounds = netherBounds(cx, round * 3);
                        boolean miss = netherCache.get(bounds.coreRegionKey()) == null;
                        RuntimeRegionState state = netherCache.getOrCreate(bounds, maxEntries, budgetBytes);
                        assertNotNull(state);
                        assertNotNull(state.data().materialFlags);
                        if (miss) {
                            baselineNoPoolBytes.addAndGet(5L * bounds.volume());
                            totalRuntimeMisses++;
                        }
                        state.retain();
                        synchronized (uniqueArrays) {
                            recordArrays(uniqueArrays, uniqueMaterialFlags, state.data());
                        }
                        state.release();
                        assertTrue(netherCache.arrayBytes() <= budgetBytes);
                        assertTrue(netherCache.size() <= maxEntries);
                    }

                    long burstResident = residentMemoryBytes(overworldCache, netherCache, pool);
                    if (burstResident > peakBurstResidentBytes) {
                        peakBurstResidentBytes = burstResident;
                    }

                    // 卸载部分区块触发 5 数组对象回收到 pool。
                    overworldCache.onChunkUnloaded(round * 16 + 2 * 3, round * 3);
                    overworldCache.onChunkUnloaded(round * 16 + 3 * 3, round * 3);
                    netherCache.onChunkUnloaded(round * 16 + 2 * 3, round * 3);
                }

                // 阶段 2：多轮模拟时钟空闲淘汰（cache.evictIdle 回池 + pool.evictIdle minRetained=2 释放）与稳态常驻回归。
                for (int idleRound = 0; idleRound < 3; idleRound++) {
                    long simCacheNow = System.nanoTime() + CACHE_TTL_NANOS + 5_000_000_000L;
                    overworldCache.evictIdle(simCacheNow, CACHE_TTL_NANOS);
                    netherCache.evictIdle(simCacheNow, CACHE_TTL_NANOS);
                    assertEquals(0, overworldCache.size());
                    assertEquals(0, netherCache.size());

                    long simPoolNow = System.nanoTime() + POOL_TTL_NANOS + 5_000_000_000L;
                    pool.evictIdle(simPoolNow, POOL_TTL_NANOS, 2);
                    assertTrue(pool.size() <= 2);
                    assertTrue(pool.spareFlagsSize() <= 2);

                    long idleSteady = residentMemoryBytes(overworldCache, netherCache, pool);
                    if (idleSteady > maxPostEvictSteadyBytes) {
                        maxPostEvictSteadyBytes = idleSteady;
                    }
                    assertTrue(idleSteady <= STEADY_RESIDENT_LIMIT_BYTES,
                            "Idle steady resident bytes exceeded 30 MiB: " + idleSteady);

                    // 稳态运行期：保持 3 个主世界热区 + 1 个下界热区并复用池热备，断言 cache+pool+spareFlags <= 30 MiB。
                    for (int h = 0; h < 3; h++) {
                        RegionBounds owHot = overworldBounds(1000 + idleRound * 10 + h * 3, 0);
                        RuntimeRegionState st = overworldCache.getOrCreate(owHot, maxEntries, budgetBytes);
                        assertNotNull(st);
                        baselineNoPoolBytes.addAndGet(5L * owHot.volume());
                        totalRuntimeMisses++;
                        synchronized (uniqueArrays) {
                            recordArrays(uniqueArrays, uniqueMaterialFlags, st.data());
                        }
                    }
                    RegionBounds neHot = netherBounds(1000 + idleRound * 10, 0);
                    RuntimeRegionState neSt = netherCache.getOrCreate(neHot, maxEntries, budgetBytes);
                    assertNotNull(neSt);
                    baselineNoPoolBytes.addAndGet(5L * neHot.volume());
                    totalRuntimeMisses++;
                    synchronized (uniqueArrays) {
                        recordArrays(uniqueArrays, uniqueMaterialFlags, neSt.data());
                    }
                    pool.evictIdle(System.nanoTime() + POOL_TTL_NANOS + 5_000_000_000L, POOL_TTL_NANOS, 2);

                    long activeSteady = residentMemoryBytes(overworldCache, netherCache, pool);
                    if (activeSteady > maxActiveSteadyBytes) {
                        maxActiveSteadyBytes = activeSteady;
                    }
                    assertTrue(activeSteady <= STEADY_RESIDENT_LIMIT_BYTES,
                            "Active steady resident bytes exceeded 30 MiB: " + activeSteady);
                }
            } finally {
                worldgenPool.shutdownNow();
            }

            // 5<->4 跨模式复用专项验证：主世界（384 高）与下界（256 高）均不额外新建 materialFlags。
            verifyCrossModeReuseZeroExtraFlags(overworldBounds(5000, 0), overworldBounds(5003, 0), overworldBounds(5006, 0));
            verifyCrossModeReuseZeroExtraFlags(netherBounds(6000, 0), netherBounds(6003, 0), netherBounds(6006, 0));

            // 复用池对象的最终 blockLight/skyLight 计算与全新 RegionLightData 100% 逐字节一致。
            verifyReusedPoolLightMatchesFresh(pool, overworldBounds(7000, 0), overworldBounds(7010, 0));
            verifyReusedPoolLightMatchesFresh(pool, netherBounds(8000, 0), netherBounds(8010, 0));

            long actualAllocatedBytes = sumValues(uniqueArrays);
            long baselineBytes = baselineNoPoolBytes.get();
            double reductionPct = 100.0 * (baselineBytes - actualAllocatedBytes) / (double) baselineBytes;
            System.out.printf(Locale.ROOT,
                    "[Sim1 Pool+Cache] worldgenTasks=%d runtimeMisses=%d runtimeHits=%d uniqueArrays=%d (flags=%d) "
                            + "baseline=%.2fMiB actual=%.2fMiB reduction=%.2f%% "
                            + "peakBurst=%.2fMiB activeSteady=%.2fMiB idleSteady=%.2fMiB%n",
                    totalWorldgenTasks, totalRuntimeMisses, totalRuntimeHits,
                    uniqueArrays.size(), uniqueMaterialFlags.size(),
                    toMiB(baselineBytes), toMiB(actualAllocatedBytes), reductionPct,
                    toMiB(peakBurstResidentBytes), toMiB(maxActiveSteadyBytes), toMiB(maxPostEvictSteadyBytes));

            assertTrue(reductionPct >= 85.0,
                    String.format(Locale.ROOT, "Expected >= 85%% large-array allocation reduction, got %.2f%% (baseline=%d, actual=%d)",
                            reductionPct, baselineBytes, actualAllocatedBytes));
            assertTrue(maxActiveSteadyBytes <= STEADY_RESIDENT_LIMIT_BYTES);
            assertTrue(maxPostEvictSteadyBytes <= STEADY_RESIDENT_LIMIT_BYTES);
        } finally {
            if (savedCacheBytesProp == null) {
                System.clearProperty("lumen.runtime.cacheBytes");
            } else {
                System.setProperty("lumen.runtime.cacheBytes", savedCacheBytesProp);
            }
            LumenConfig.cacheBudgetMB = savedBudgetMB;
            LumenConfig.maxCachedRegions = savedMaxRegions;
        }
    }

    private static void verifyCrossModeReuseZeroExtraFlags(RegionBounds runtimeA, RegionBounds worldgenB, RegionBounds runtimeC) {
        RegionLightDataPool isolatedPool = new RegionLightDataPool(4);
        OwnedRegionCache isolatedCache = new OwnedRegionCache(isolatedPool);
        IdentityHashMap<byte[], Integer> seenFlags = new IdentityHashMap<>();

        RuntimeRegionState firstRuntime = isolatedCache.getOrCreate(runtimeA, 12, 24L * 1024L * 1024L);
        assertNotNull(firstRuntime);
        byte[] originalFlags = firstRuntime.data().materialFlags;
        byte[] originalBlockLight = firstRuntime.data().blockLight;
        assertNotNull(originalFlags);
        seenFlags.put(originalFlags, originalFlags.length);

        isolatedCache.onChunkUnloaded(runtimeA.originChunkX(), runtimeA.originChunkZ());
        assertEquals(1, isolatedPool.size());
        assertEquals(0, isolatedPool.spareFlagsSize());

        RegionLightData worldgen = isolatedPool.acquire(worldgenB, false);
        assertNull(worldgen.materialFlags);
        assertSame(originalBlockLight, worldgen.blockLight);
        assertEquals(0, isolatedPool.size());
        assertEquals(1, isolatedPool.spareFlagsSize());

        isolatedPool.release(worldgen);
        assertEquals(1, isolatedPool.size());
        assertEquals(1, isolatedPool.spareFlagsSize());

        RuntimeRegionState secondRuntime = isolatedCache.getOrCreate(runtimeC, 12, 24L * 1024L * 1024L);
        assertNotNull(secondRuntime);
        assertSame(originalBlockLight, secondRuntime.data().blockLight);
        assertSame(originalFlags, secondRuntime.data().materialFlags);
        assertEquals(0, isolatedPool.size());
        assertEquals(0, isolatedPool.spareFlagsSize());
        seenFlags.put(secondRuntime.data().materialFlags, secondRuntime.data().materialFlags.length);
        assertEquals(1, seenFlags.size(), "5->4->5 cross-mode reuse must not allocate extra materialFlags");
    }

    private static void verifyReusedPoolLightMatchesFresh(RegionLightDataPool pool, RegionBounds dirtyBounds, RegionBounds targetBounds) {
        RegionLightData dirty = pool.acquire(dirtyBounds, true);
        Arrays.fill(dirty.opacity, (byte) 9);
        Arrays.fill(dirty.emission, (byte) 7);
        Arrays.fill(dirty.materialFlags, (byte) 0x55);
        Arrays.fill(dirty.blockLight, (byte) 13);
        Arrays.fill(dirty.skyLight, (byte) 12);
        dirty.markCoreBlockSectionsDirty();
        dirty.markCoreSkySectionsDirty();
        byte[] dirtyBlockLightRef = dirty.blockLight;
        pool.release(dirty);

        RegionLightData reused = pool.acquire(targetBounds, true);
        assertSame(dirtyBlockLightRef, reused.blockLight);
        RegionLightData fresh = new RegionLightData(targetBounds, true);

        LumenBlockLightEngine blockEngine = new LumenBlockLightEngine();
        LumenSkyLightEngine skyEngine = new LumenSkyLightEngine();
        for (RegionLightData data : new RegionLightData[]{reused, fresh}) {
            populateComplexTerrain(data);
            blockEngine.compute(data);
            skyEngine.compute(data);
        }

        assertArrayEquals(fresh.blockLight, reused.blockLight);
        assertArrayEquals(fresh.skyLight, reused.skyLight);
        assertEquals(fresh.dirtyBlockSections, reused.dirtyBlockSections);
        assertEquals(fresh.dirtySkySections, reused.dirtySkySections);
        pool.release(reused);
    }

    private static void populateComplexTerrain(RegionLightData data) {
        data.beginFullPopulate();
        Arrays.fill(data.opacity, (byte) 0);
        Arrays.fill(data.emission, (byte) 0);
        if (data.materialFlags != null) {
            Arrays.fill(data.materialFlags, (byte) 0);
        }
        int width = data.bounds.widthBlocks();
        int depth = data.bounds.depthBlocks();
        int height = data.bounds.heightBlocks();
        int groundY = height / 2;
        int roofY = groundY + 18;
        for (int z = 0; z < depth; z++) {
            for (int x = 0; x < width; x++) {
                // 基岩与地下岩层，留出中间洞穴通道。
                for (int y = 0; y < 8; y++) {
                    data.opacity[data.localIndex(x, y, z)] = 15;
                }
                if (x < 18 || x > 30 || z < 18 || z > 30) {
                    data.opacity[data.localIndex(x, groundY, z)] = 15;
                }
                // 上层悬空屋顶 + 半透明树叶天窗。
                if (x >= 10 && x <= 38 && z >= 10 && z <= 38) {
                    boolean skylightWindow = x >= 22 && x <= 26 && z >= 22 && z <= 26;
                    data.opacity[data.localIndex(x, roofY, z)] = (byte) (skylightWindow ? 2 : 15);
                }
            }
        }
        int[][] lights = {
                {24, groundY - 4, 24, 15},
                {16, groundY + 2, 20, 14},
                {32, 12, 28, 12},
                {20, roofY - 2, 24, 10}
        };
        for (int[] light : lights) {
            int idx = data.localIndex(light[0], light[1], light[2]);
            data.emission[idx] = (byte) light[3];
            data.markEmittingSectionLocal(light[0], light[1], light[2]);
        }
    }

    @Test
    void intBucketQueueMixedWorkloadStabilityAndGradualShrinkSimulation() throws Exception {
        ThreadMXBean threadMXBean = requireAllocatedMemoryBean();
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        Field bucketsField = IntBucketQueue.class.getDeclaredField("buckets");
        bucketsField.setAccessible(true);
        int[][] buckets = (int[][]) bucketsField.get(queue);

        // 预热活跃层到 4096 常规工作集水位并稳定 JIT。
        for (int level = 2; level < 16; level++) {
            for (int i = 0; i < 4096; i++) {
                queue.enqueueUnchecked(level, i);
            }
        }
        while (queue.poll() >= 0) {
            // drain
        }
        queue.clear();
        int[][] baselineRefs = buckets.clone();
        int[] warmCounters = new int[3];
        // 固定跑满充分预热跨过 Tier 4 编译阈值，复用同一小方法避免独立回边 OSR 噪声。
        for (int w = 0; w < 8; w++) {
            measureRegularQueueRounds(threadMXBean, queue, buckets, baselineRefs, 40, warmCounters);
        }

        baselineRefs = buckets.clone();
        int[] counters = new int[3];
        int regularRounds = 240;
        long regularAllocatedBytes = Long.MAX_VALUE;
        for (int window = 0; window < 3; window++) {
            regularAllocatedBytes = measureRegularQueueRounds(threadMXBean, queue, buckets, baselineRefs, regularRounds, counters);
            if (regularAllocatedBytes == 0L) {
                break;
            }
        }
        int regularGrows = counters[0];
        int regularShrinks = counters[1];
        int regularRefChanges = counters[2];

        assertEquals(0, regularGrows, "Regular workload <=4096 must trigger 0 grows");
        assertEquals(0, regularShrinks, "Regular workload <=4096 must trigger 0 shrinks");
        assertEquals(0, regularRefChanges, "Regular workload <=4096 must have 0 bucket array churn");
        assertEquals(0L, regularAllocatedBytes, "Regular workload <=4096 must allocate 0 bytes");

        // 注入 32,768 洞穴波峰（level 15 -> 32768，level 14 -> 65536）。
        for (int i = 0; i < 32_768; i++) {
            queue.enqueueUnchecked(15, i);
        }
        for (int i = 0; i < 40_000; i++) {
            queue.enqueueUnchecked(14, i);
        }
        assertEquals(32_768, buckets[15].length);
        assertEquals(65_536, buckets[14].length);
        while (queue.poll() >= 0) {
            // drain peak
        }
        queue.clear();

        // 63 轮低水位后偶发一次中高水位，验证不会误缩容抖动。
        for (int cycle = 0; cycle < 63; cycle++) {
            enqueueAndDrain(queue, 15, 512);
            enqueueAndDrain(queue, 14, 512);
            queue.clear();
        }
        assertEquals(32_768, buckets[15].length);
        assertEquals(65_536, buckets[14].length);
        enqueueAndDrain(queue, 15, 9_000);
        enqueueAndDrain(queue, 14, 17_000);
        queue.clear();
        assertEquals(32_768, buckets[15].length);
        assertEquals(65_536, buckets[14].length);

        // 持续低水位验证每 64 轮逐级减半回落到 4096，而非一步跌回 256。
        List<Integer> level15Trajectory = new ArrayList<>();
        List<Integer> level14Trajectory = new ArrayList<>();
        level15Trajectory.add(buckets[15].length);
        level14Trajectory.add(buckets[14].length);

        int[] expected15At64 = {16_384, 8_192, 4_096, 4_096, 4_096};
        int[] expected14At64 = {32_768, 16_384, 8_192, 4_096, 4_096};
        for (int step = 0; step < expected15At64.length; step++) {
            int before15 = buckets[15].length;
            int before14 = buckets[14].length;
            for (int cycle = 0; cycle < 63; cycle++) {
                enqueueAndDrain(queue, 15, 256);
                enqueueAndDrain(queue, 14, 256);
                queue.clear();
                assertEquals(before15, buckets[15].length);
                assertEquals(before14, buckets[14].length);
            }
            enqueueAndDrain(queue, 15, 256);
            enqueueAndDrain(queue, 14, 256);
            queue.clear();
            assertEquals(expected15At64[step], buckets[15].length);
            assertEquals(expected14At64[step], buckets[14].length);
            level15Trajectory.add(buckets[15].length);
            level14Trajectory.add(buckets[14].length);
        }

        // 再持续 128 轮全空 clear()，仍应止步于 4096 而非跌回 256。
        for (int cycle = 0; cycle < 128; cycle++) {
            queue.clear();
        }
        assertEquals(4096, buckets[15].length);
        assertEquals(4096, buckets[14].length);

        System.out.printf(Locale.ROOT,
                "[Sim2 IntBucketQueue] regularRounds=%d churn=%d allocatedBytes=%dB "
                        + "level15Shrink=%s level14Shrink=%s floorAfterEmpty=%d%n",
                regularRounds, regularRefChanges, regularAllocatedBytes,
                level15Trajectory, level14Trajectory, buckets[15].length);
    }

    private static long measureRegularQueueRounds(ThreadMXBean bean, IntBucketQueue queue,
                                                  int[][] buckets, int[][] baselineRefs,
                                                  int rounds, int[] counters) {
        long start = bean.getCurrentThreadAllocatedBytes();
        for (int round = 0; round < rounds; round++) {
            runRegularQueueRound(queue, round);
            for (int level = 0; level < buckets.length; level++) {
                if (buckets[level] != baselineRefs[level]) {
                    counters[2]++;
                    if (buckets[level].length > baselineRefs[level].length) {
                        counters[0]++;
                    } else {
                        counters[1]++;
                    }
                    baselineRefs[level] = buckets[level];
                }
            }
        }
        return bean.getCurrentThreadAllocatedBytes() - start;
    }

    private static void runRegularQueueRound(IntBucketQueue queue, int round) {
        int mode = round % 4;
        if (mode == 0) {
            // 空方块光轮次：直接 clear()。
            queue.clear();
            return;
        }
        if (mode == 1 || mode == 2) {
            // 2000-4096 深度天空光传播轮次。
            int depth = 2048 + ((round * 197) & 2047);
            int level = 15 - (round & 3);
            for (int i = 0; i < depth; i++) {
                queue.enqueueUnchecked(level, i);
            }
            for (int i = 0; i < 512; i++) {
                queue.enqueueUnchecked(level - 1, i);
            }
            while (queue.poll() >= 0) {
                // drain
            }
            queue.clear();
            return;
        }
        // 运行时微小修改轮次。
        int small = 8 + (round & 63);
        for (int i = 0; i < small; i++) {
            queue.enqueueUnchecked(14, i);
            queue.enqueueUnchecked(10, i);
        }
        while (queue.poll() >= 0) {
            // drain
        }
        queue.clear();
    }

    private static void enqueueAndDrain(IntBucketQueue queue, int level, int count) {
        for (int i = 0; i < count; i++) {
            queue.enqueueUnchecked(level, i);
        }
        while (queue.poll() >= 0) {
            // drain
        }
    }

    @Test
    void runtimeSectionSnapshotConcurrentBorrowReturnSimulation() throws Throwable {
        ThreadMXBean threadMXBean = requireAllocatedMemoryBean();
        Class<?> snapshotClass = SNAPSHOT_CLASS;
        Class<?> resolverClass = Class.forName("cn.star.lumen.light.engine.RuntimeSectionSnapshot$MaterialResolver");

        // 核验池结构已移除 ConcurrentLinkedQueue，全面切换为无节点分配有界池。
        for (Field field : snapshotClass.getDeclaredFields()) {
            assertNotEquals(ConcurrentLinkedQueue.class, field.getType());
            assertNotEquals(ConcurrentLinkedQueue[].class, field.getType());
        }

        // 预热池容量（4/5/8-bit + 动态 short[4096]），固定跑满 50,000 次迭代跨过 HotSpot Tier 4 C2 编译阈值。
        int[] longLengths = {256, 342, 512};
        int[] intLengths = {16, 32, 256};
        for (int n = 0; n < 32; n++) {
            for (int len : longLengths) RETURN_LONG.invokeExact(new long[len]);
            for (int len : intLengths) RETURN_INT.invokeExact(new int[len]);
            RETURN_SHORT.invokeExact(new short[4096]);
        }
        for (int warm = 0; warm < 20; warm++) {
            measurePoolCycles(threadMXBean, 2_500);
        }

        int singleThreadIterations = 10_000;
        long boundedPoolBytes = measureSteadyPoolCycles(threadMXBean, singleThreadIterations, 3);
        assertEquals(0L, boundedPoolBytes, "Steady-state BoundedArrayPool borrow/return must allocate 0 bytes");

        // 同规模 ConcurrentLinkedQueue 节点分配对照基线。
        ConcurrentLinkedQueue<long[]> legacyClq = new ConcurrentLinkedQueue<>();
        long[] dummy = new long[256];
        for (int i = 0; i < 2000; i++) {
            legacyClq.offer(dummy);
            legacyClq.poll();
        }
        long beforeClq = threadMXBean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < singleThreadIterations * 7; i++) {
            legacyClq.offer(dummy);
            dummy = legacyClq.poll();
        }
        long legacyClqBytes = threadMXBean.getCurrentThreadAllocatedBytes() - beforeClq;
        assertTrue(legacyClqBytes > 1_000_000L, "Expected CLQ baseline > 1MB, got " + legacyClqBytes);

        // 4 线程高并发纯池借还 0 分配验证。
        int poolWorkers = 4;
        ExecutorService zeroAllocExec = Executors.newFixedThreadPool(poolWorkers);
        long concurrentPoolAllocatedTotal = 0L;
        try {
            CyclicBarrier gate = new CyclicBarrier(poolWorkers);
            List<Future<Long>> results = new ArrayList<>(poolWorkers);
            for (int w = 0; w < poolWorkers; w++) {
                results.add(zeroAllocExec.submit(() -> {
                    try {
                        for (int warm = 0; warm < 4; warm++) {
                            measurePoolCycles(threadMXBean, 2_500);
                        }
                        gate.await(10, TimeUnit.SECONDS);
                        return measureSteadyPoolCycles(threadMXBean, 4_000, 3);
                    } catch (Throwable t) {
                        throw new AssertionError(t);
                    }
                }));
            }
            for (Future<Long> future : results) {
                long allocated = future.get(15, TimeUnit.SECONDS);
                concurrentPoolAllocatedTotal += allocated;
                assertEquals(0L, allocated, "Concurrent worker pool borrow/return must allocate 0 bytes");
            }
        } finally {
            zeroAllocExec.shutdownNow();
        }

        // 8 线程高并发端到端 capture + populate + release（4/5/8-bit 调色板 + 动态材质）。
        Method captureMethod = snapshotClass.getDeclaredMethod("capture", PalettedContainer.class, resolverClass);
        Method populateMethod = snapshotClass.getDeclaredMethod("populate", RegionLightData.class, int.class, int.class, int.class);
        Method releaseMethod = snapshotClass.getDeclaredMethod("release");
        captureMethod.setAccessible(true);
        populateMethod.setAccessible(true);
        releaseMethod.setAccessible(true);

        Field rawCopyField = snapshotClass.getDeclaredField("rawCopy");
        Field paletteMatsField = snapshotClass.getDeclaredField("paletteMaterials");
        Field resolvedMatsField = snapshotClass.getDeclaredField("resolvedMaterials");
        rawCopyField.setAccessible(true);
        paletteMatsField.setAccessible(true);
        resolvedMatsField.setAccessible(true);

        int threads = 8;
        int roundsPerThread = 240;
        ConcurrentHashMap<IdentityKey, Integer> inFlightArrays = new ConcurrentHashMap<>();
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        AtomicLong verifiedCells = new AtomicLong();
        try {
            CyclicBarrier startGate = new CyclicBarrier(threads);
            List<Future<?>> futures = new ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                final int workerId = t;
                futures.add(exec.submit(() -> {
                    // 预构建 4-bit (8 态), 5-bit (24 态), 8-bit (160 态), 动态材质 4 种区块段模板。
                    SectionFixture[] fixtures = {
                            buildStaticFixture(8, workerId, resolverClass),
                            buildStaticFixture(24, workerId + 31, resolverClass),
                            buildStaticFixture(160, workerId + 67, resolverClass),
                            buildDynamicFixture(workerId + 101, resolverClass)
                    };
                    RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16, 0, 16, 0, 1, 16, 256, 4096);
                    RegionLightData localData = new RegionLightData(bounds, true);

                    startGate.await(10, TimeUnit.SECONDS);
                    for (int r = 0; r < roundsPerThread; r++) {
                        SectionFixture fixture = fixtures[(r + workerId) & 3];
                        Object snapshot = captureMethod.invoke(null, fixture.container, fixture.resolver);
                        Object rawCopy = rawCopyField.get(snapshot);
                        Object paletteMats = paletteMatsField.get(snapshot);
                        Object resolvedMats = resolvedMatsField.get(snapshot);

                        if (fixture.expectedLongLength > 0) {
                            assertNotNull(rawCopy);
                            assertEquals(fixture.expectedLongLength, ((long[]) rawCopy).length);
                        }
                        if (fixture.dynamic) {
                            assertNotNull(resolvedMats);
                            assertEquals(4096, ((short[]) resolvedMats).length);
                        }

                        // 所有在途数组按引用身份登记，严防并发错串或重复归还引发双持有。
                        List<IdentityKey> claimed = new ArrayList<>(3);
                        claimExclusive(inFlightArrays, rawCopy, workerId, claimed);
                        claimExclusive(inFlightArrays, paletteMats, workerId, claimed);
                        claimExclusive(inFlightArrays, resolvedMats, workerId, claimed);

                        try {
                            localData.beginFullPopulate();
                            populateMethod.invoke(snapshot, localData, 0, 0, 0);
                            for (int y = 0; y < 16; y++) {
                                for (int z = 0; z < 16; z++) {
                                    for (int x = 0; x < 16; x++) {
                                        int cell = (y << 8) | (z << 4) | x;
                                        int expected = fixture.expectedMaterials[cell];
                                        int actual = localData.packedMaterial(localData.localIndex(x, y, z));
                                        assertEquals(expected, actual,
                                                "Mismatch at worker=" + workerId + " round=" + r + " cell=" + cell);
                                    }
                                }
                            }
                            assertEquals(fixture.hasEmission, localData.emittingSections.get(0));
                            verifiedCells.addAndGet(4096L);
                        } finally {
                            for (IdentityKey key : claimed) {
                                assertEquals(workerId, inFlightArrays.remove(key),
                                        "In-flight array ownership corrupted");
                            }
                            releaseMethod.invoke(snapshot);
                            if ((r % 3) == 0) {
                                // 验证重复 release() 幂等，不会将同一数组二次入池。
                                releaseMethod.invoke(snapshot);
                            }
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            exec.shutdownNow();
        }
        assertTrue(inFlightArrays.isEmpty());

        System.out.printf(Locale.ROOT,
                "[Sim3 RuntimeSectionSnapshot] singlePoolAlloc=%dB (legacyCLQ=%dB) concurrentPoolAlloc=%dB "
                        + "e2eThreads=%d e2eSnapshots=%d verifiedCells=%d overlaps=0%n",
                boundedPoolBytes, legacyClqBytes, concurrentPoolAllocatedTotal,
                threads, threads * roundsPerThread, verifiedCells.get());
    }

    private static long measureSteadyPoolCycles(ThreadMXBean bean, int iterations, int maxWindows) throws Throwable {
        long allocated = Long.MAX_VALUE;
        for (int window = 0; window < maxWindows; window++) {
            allocated = measurePoolCycles(bean, iterations);
            if (allocated == 0L) {
                return 0L;
            }
        }
        return allocated;
    }

    private static long measurePoolCycles(ThreadMXBean bean, int iterations) throws Throwable {
        long start = bean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < iterations; i++) {
            cyclePoolsOnce();
        }
        return bean.getCurrentThreadAllocatedBytes() - start;
    }

    private static void cyclePoolsOnce() throws Throwable {
        long[] l4 = (long[]) BORROW_LONG.invokeExact(256);
        long[] l5 = (long[]) BORROW_LONG.invokeExact(342);
        long[] l8 = (long[]) BORROW_LONG.invokeExact(512);
        int[] i4 = (int[]) BORROW_INT.invokeExact(16);
        int[] i5 = (int[]) BORROW_INT.invokeExact(32);
        int[] i8 = (int[]) BORROW_INT.invokeExact(256);
        short[] s = (short[]) BORROW_SHORT.invokeExact();
        RETURN_LONG.invokeExact(l4);
        RETURN_LONG.invokeExact(l5);
        RETURN_LONG.invokeExact(l8);
        RETURN_INT.invokeExact(i4);
        RETURN_INT.invokeExact(i5);
        RETURN_INT.invokeExact(i8);
        RETURN_SHORT.invokeExact(s);
    }

    private static void claimExclusive(ConcurrentHashMap<IdentityKey, Integer> inFlight,
                                       Object array, int workerId, List<IdentityKey> claimed) {
        if (array == null) {
            return;
        }
        IdentityKey key = new IdentityKey(array);
        Integer prev = inFlight.putIfAbsent(key, workerId);
        assertNull(prev, "Duplicate array handoff detected between worker " + prev + " and " + workerId);
        claimed.add(key);
    }

    private static SectionFixture buildStaticFixture(int distinctStates, int seed, Class<?> resolverClass) {
        Object[] states = new Object[distinctStates];
        IdentityHashMap<Object, Integer> matByState = new IdentityHashMap<>(distinctStates);
        IdMapper<Object> registry = new IdMapper<>();
        for (int i = 0; i < distinctStates; i++) {
            states[i] = new Object();
            registry.add(states[i]);
            int opacity = (i + seed) & 15;
            int emission = (i % 11 == 0) ? ((i + seed) % 15) : 0;
            int flags = ((i * 5 + seed) & 31);
            matByState.put(states[i], LightMaterial.pack(opacity, emission, flags));
        }
        PalettedContainer<Object> container = new PalettedContainer<>(registry, states[0], PalettedContainer.Strategy.SECTION_STATES);
        int[] expected = new int[4096];
        boolean hasEmission = false;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int cell = (y << 8) | (z << 4) | x;
                    int pick = (x + z * 3 + y * 7 + seed) % distinctStates;
                    Object st = states[pick];
                    container.set(x, y, z, st);
                    int mat = matByState.get(st);
                    expected[cell] = mat;
                    if (LightMaterial.emission(mat) != 0) {
                        hasEmission = true;
                    }
                }
            }
        }
        Object resolver = Proxy.newProxyInstance(
                resolverClass.getClassLoader(),
                new Class<?>[]{resolverClass},
                (proxy, method, args) -> {
                    if ("staticMaterial".equals(method.getName())) {
                        return matByState.get(args[0]);
                    }
                    throw new AssertionError("Unexpected dynamicMaterial call for static fixture");
                }
        );
        int expectedLongLen = distinctStates <= 16 ? 256 : (distinctStates <= 32 ? 342 : 512);
        return new SectionFixture(container, resolver, expected, hasEmission, expectedLongLen, false);
    }

    private static SectionFixture buildDynamicFixture(int seed, Class<?> resolverClass) {
        Object air = new Object();
        Object stone = new Object();
        Object dynamic = new Object();
        IdMapper<Object> registry = new IdMapper<>();
        registry.add(air);
        registry.add(stone);
        registry.add(dynamic);
        PalettedContainer<Object> container = new PalettedContainer<>(registry, air, PalettedContainer.Strategy.SECTION_STATES);
        int airMat = LightMaterial.pack(0, 0, LightMaterial.FLAG_AIR | LightMaterial.FLAG_SKYLIGHT_DOWN);
        int stoneMat = LightMaterial.pack(15, 0, LightMaterial.FLAG_OCCLUDES);
        int[] expected = new int[4096];
        boolean hasEmission = false;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int cell = (y << 8) | (z << 4) | x;
                    if (((x + y + z + seed) & 7) == 0) {
                        container.set(x, y, z, dynamic);
                        int dynMat = dynamicMaterialFor(cell, seed);
                        expected[cell] = dynMat;
                        if (LightMaterial.emission(dynMat) != 0) {
                            hasEmission = true;
                        }
                    } else if (((x ^ z) & 3) == 0) {
                        container.set(x, y, z, stone);
                        expected[cell] = stoneMat;
                    } else {
                        expected[cell] = airMat;
                    }
                }
            }
        }
        Object resolver = Proxy.newProxyInstance(
                resolverClass.getClassLoader(),
                new Class<?>[]{resolverClass},
                (proxy, method, args) -> {
                    if ("staticMaterial".equals(method.getName())) {
                        Object st = args[0];
                        if (st == dynamic) return -1;
                        return st == stone ? stoneMat : airMat;
                    }
                    if ("dynamicMaterial".equals(method.getName())) {
                        return dynamicMaterialFor((Integer) args[1], seed);
                    }
                    throw new AssertionError("Unexpected method " + method.getName());
                }
        );
        return new SectionFixture(container, resolver, expected, hasEmission, 0, true);
    }

    private static int dynamicMaterialFor(int cell, int seed) {
        int opacity = (cell + seed) & 15;
        int emission = ((cell & 15) == 0) ? 11 : 0;
        int flags = LightMaterial.FLAG_OCCLUDES | ((cell & 1) == 0 ? LightMaterial.FLAG_GLASS : 0);
        return LightMaterial.pack(opacity, emission, flags);
    }

    @Test
    void tenThousandSectionLifecycleAndStorageTrimSimulation() throws Exception {
        boolean savedToggle = LumenConfig.incrementalSectionSwap;
        try {
            LumenConfig.incrementalSectionSwap = true;

            StorageHarness vanillaBlock = StorageHarness.createBlock(false);
            StorageHarness incBlock = StorageHarness.createBlock(true);
            StorageHarness vanillaSky = StorageHarness.createSky(false);
            StorageHarness incSky = StorageHarness.createSky(true);

            // 1,000 个完整主世界区块（24,000 Sky + 24,000 Block = 48,000 段）：
            // 前 900 个（30x30 旧集群，含 (0,0) null-key）与后 100 个（10x10 保留集群）不接壤，避免原版 3x3x3 邻接缓冲跨区滞留。
            // 另加 2,200 个单层探索边缘区块（1,980 卸载 + 220 保留，同样不接壤），使 visibleTopSections 达到 3,200+ 列以触发缩容。
            int fullChunkCount = 1_000;
            int[] fullChunkX = new int[fullChunkCount];
            int[] fullChunkZ = new int[fullChunkCount];
            int idx = 0;
            for (int cz = -15; cz < 15; cz++) {
                for (int cx = -15; cx < 15; cx++) {
                    fullChunkX[idx] = cx;
                    fullChunkZ[idx] = cz;
                    idx++;
                }
            }
            for (int cz = 50; cz < 60; cz++) {
                for (int cx = 50; cx < 60; cx++) {
                    fullChunkX[idx] = cx;
                    fullChunkZ[idx] = cz;
                    idx++;
                }
            }
            assertEquals(fullChunkCount, idx);
            boolean hasOrigin = false;
            for (int i = 0; i < 900; i++) {
                if (fullChunkX[i] == 0 && fullChunkZ[i] == 0) {
                    hasOrigin = true;
                    break;
                }
            }
            assertTrue(hasOrigin, "Unloaded chunk cluster must contain (0,0) to test key==0L boundary");

            int borderChunkCount = 2_200;
            int[] borderChunkX = new int[borderChunkCount];
            int[] borderChunkZ = new int[borderChunkCount];
            for (int i = 0; i < 1_980; i++) {
                borderChunkX[i] = 100 + (i % 45);
                borderChunkZ[i] = i / 45;
            }
            for (int i = 0; i < 220; i++) {
                borderChunkX[1_980 + i] = 200 + (i % 22);
                borderChunkZ[1_980 + i] = i / 22;
            }

            // 构造 16x16x384 模板光照（地下全 0 + 地表混合 + 高空全 15），经 LumenPublishEngine + NibblePacker 真实打包。
            RegionLightData template = buildOverworldChunkTemplate();
            RegionLightDataPool singlePool = new RegionLightDataPool(1);
            singlePool.release(template);
            LumenPublishEngine publishEngine = new LumenPublishEngine();

            int totalPublishedBlockSections = 0;
            int totalPublishedSkySections = 0;
            int uniformZeroSections = 0;
            int uniformFifteenSections = 0;
            int mixedSections = 0;

            for (int i = 0; i < fullChunkCount; i++) {
                int cx = fullChunkX[i];
                int cz = fullChunkZ[i];
                RegionBounds chunkBounds = new RegionBounds(cx, cz, 1, 0, 16, 16,
                        -64, 320, -4, 24, 384, 256, 256 * 384);
                RegionLightData chunkData = singlePool.acquire(chunkBounds, false);
                // 仅重置坐标并复用模板光照字节，再置脏发布。
                chunkData.markCoreBlockSectionsDirty();
                chunkData.markCoreSkySectionsDirty();
                for (int sy = 0; sy < 24; sy++) {
                    if (sy < 8 || sy >= 12) {
                        chunkData.markDefinitelyZeroBlockSection(sy);
                    }
                }
                LumenRelightResult published = publishEngine.publishChunk(new ChunkPos(cx, cz), chunkData);
                singlePool.release(chunkData);

                long colNode = SectionPos.getZeroNode(cx, cz);
                vanillaSky.setLightEnabled(colNode, true);
                incSky.setLightEnabled(colNode, true);

                for (LumenSectionData sec : published.sections()) {
                    long secLong = sec.sectionPos().asLong();
                    DataLayer packed = sec.dataLayer();
                    if (packed.isDefinitelyHomogenous()) {
                        if (packed.isEmpty()) {
                            uniformZeroSections++;
                            assertSame(SharedUniformDataLayer.of(0), packed);
                        } else if (packed.isDefinitelyFilledWith(15)) {
                            uniformFifteenSections++;
                            assertSame(SharedUniformDataLayer.of(15), packed);
                        }
                    } else {
                        mixedSections++;
                    }
                    if (sec.layer() == LightLayer.BLOCK) {
                        vanillaBlock.queueAndActivate(secLong, packed.copy());
                        incBlock.queueAndActivate(secLong, packed);
                        totalPublishedBlockSections++;
                    } else {
                        vanillaSky.queueAndActivate(secLong, packed.copy());
                        incSky.queueAndActivate(secLong, packed);
                        totalPublishedSkySections++;
                    }
                }
            }

            // 加载 2,200 个单层探索边缘 Sky 列，使 topSections 容量扩展到 8192。
            for (int i = 0; i < borderChunkCount; i++) {
                long colNode = SectionPos.getZeroNode(borderChunkX[i], borderChunkZ[i]);
                long secLong = SectionPos.asLong(borderChunkX[i], 4, borderChunkZ[i]);
                vanillaSky.setLightEnabled(colNode, true);
                incSky.setLightEnabled(colNode, true);
                vanillaSky.queueAndActivate(secLong, new DataLayer(15));
                incSky.queueAndActivate(secLong, SharedUniformDataLayer.of(15));
                totalPublishedSkySections++;
            }

            vanillaBlock.commit();
            incBlock.commit();
            vanillaSky.commit();
            incSky.commit();

            // 断言所有均一 0/15 section 共享同一 SharedUniformDataLayer 单例且零 2KB 展开。
            Field dataLayerBytesField = findField(DataLayer.class, "data");
            assertNull(dataLayerBytesField.get(SharedUniformDataLayer.of(0)), "SharedUniformDataLayer(0) must have null byte[]");
            assertNull(dataLayerBytesField.get(SharedUniformDataLayer.of(15)), "SharedUniformDataLayer(15) must have null byte[]");
            assertThrows(UnsupportedOperationException.class, () -> SharedUniformDataLayer.of(15).set(0, 0, 0, 1));
            assertThrows(UnsupportedOperationException.class, () -> SharedUniformDataLayer.of(0).fill(5));
            byte[] cloned15 = SharedUniformDataLayer.of(15).getData();
            cloned15[0] = 0;
            assertEquals(15, SharedUniformDataLayer.of(15).get(0, 0, 0));

            for (int i = 0; i < fullChunkCount; i++) {
                int cx = fullChunkX[i];
                int cz = fullChunkZ[i];
                for (int sy = -4; sy < 20; sy++) {
                    long secLong = SectionPos.asLong(cx, sy, cz);
                    DataLayer visBlock = incBlock.readVisibleLayer(secLong);
                    DataLayer visSky = incSky.readVisibleLayer(secLong);
                    assertNotNull(visBlock);
                    assertNotNull(visSky);
                    if (sy < 4 || sy >= 8) {
                        assertSame(SharedUniformDataLayer.of(0), visBlock);
                        assertTrue(visBlock.isDefinitelyHomogenous());
                    }
                    if (sy < 4) {
                        assertSame(SharedUniformDataLayer.of(0), visSky);
                        assertTrue(visSky.isDefinitelyHomogenous());
                    } else if (sy >= 8) {
                        assertSame(SharedUniformDataLayer.of(15), visSky);
                        assertTrue(visSky.isDefinitelyHomogenous());
                    }
                }
            }

            // 卸载前记录哈希表大小与底层数组容量。
            int blockSizeBefore = incBlock.visibleLayerMap().size();
            int blockCapBefore = hashTableCapacity(incBlock.visibleLayerMap());
            int skySizeBefore = incSky.visibleLayerMap().size();
            int skyCapBefore = hashTableCapacity(incSky.visibleLayerMap());
            int skyTopSizeBefore = incSky.visibleTopMap().size();
            int skyTopCapBefore = hashTableCapacity(incSky.visibleTopMap());
            assertTrue(blockCapBefore > 4096);
            assertTrue(skyCapBefore > 4096);
            assertTrue(skyTopCapBefore > 4096);

            // 启动并发乐观读线程，在局部 COW 修改与 90% 区块卸载期间持续高频读取。
            int readerCount = 4;
            ExecutorService readerPool = Executors.newFixedThreadPool(readerCount);
            AtomicBoolean stopReaders = new AtomicBoolean(false);
            AtomicLong optimisticReads = new AtomicLong();
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<?>> readerFutures = new ArrayList<>(readerCount);

            long[] hotBlockSamples = new long[256];
            long[] hotSkySamples = new long[256];
            long[] hotSections = new long[256];
            for (int i = 0; i < 256; i++) {
                int cIdx = (i * 7) % fullChunkCount;
                int cx = fullChunkX[cIdx];
                int cz = fullChunkZ[cIdx];
                int sy = -4 + (i % 24);
                hotSections[i] = SectionPos.asLong(cx, sy, cz);
                hotBlockSamples[i] = BlockPos.asLong((cx << 4) + 5, (sy << 4) + 6, (cz << 4) + 7);
                hotSkySamples[i] = BlockPos.asLong((cx << 4) + 4, (sy << 4) + 8, (cz << 4) + 4);
            }

            try {
                for (int r = 0; r < readerCount; r++) {
                    final boolean readSky = (r & 1) == 0;
                    final int seed = r + 19;
                    readerFutures.add(readerPool.submit(() -> {
                        Random rng = new Random(seed);
                        startGate.await();
                        long localCount = 0L;
                        while (!stopReaders.get()) {
                            int slot = rng.nextInt(hotSections.length);
                            if (readSky) {
                                int v = incSky.readVisibleSkyLight(hotSkySamples[slot]);
                                assertTrue(v >= 0 && v <= 15, "Invalid concurrent sky light: " + v);
                                DataLayer layer = incSky.readVisibleLayer(hotSections[slot]);
                                if (layer != null) {
                                    int lv = layer.get(4, 8, 4);
                                    assertTrue(lv >= 0 && lv <= 15);
                                }
                            } else {
                                int v = incBlock.readVisibleBlockLight(hotBlockSamples[slot]);
                                assertTrue(v >= 0 && v <= 15, "Invalid concurrent block light: " + v);
                            }
                            localCount++;
                        }
                        optimisticReads.addAndGet(localCount);
                        return null;
                    }));
                }

                startGate.countDown();

                // 局部 COW 修改保留区（后 10% 区块，索引 900..999）中的全 0、全 15、混合层，验证 COW 隔离与读写一致。
                List<Long> cowBlockPositions = new ArrayList<>();
                List<Long> cowSkyPositions = new ArrayList<>();
                for (int i = 900; i < 930; i++) {
                    int cx = fullChunkX[i];
                    int cz = fullChunkZ[i];
                    long zeroBlockPos = BlockPos.asLong((cx << 4) + 3, (0 << 4) + 3, (cz << 4) + 3);
                    long mixedBlockPos = BlockPos.asLong((cx << 4) + 5, (5 << 4) + 6, (cz << 4) + 7);
                    long uniform15SkyPos = BlockPos.asLong((cx << 4) + 4, (12 << 4) + 4, (cz << 4) + 4);
                    long mixedSkyPos = BlockPos.asLong((cx << 4) + 4, (6 << 4) + 8, (cz << 4) + 4);

                    vanillaBlock.setStoredLevelWithCowGuard(zeroBlockPos, 11);
                    incBlock.setStoredLevelWithCowGuard(zeroBlockPos, 11);
                    // swap 前可见层仍应为 SharedUniformDataLayer(0) 且读值为 0。
                    assertSame(SharedUniformDataLayer.of(0), incBlock.readVisibleLayer(SectionPos.blockToSection(zeroBlockPos)));
                    assertEquals(0, incBlock.readVisibleBlockLight(zeroBlockPos));

                    vanillaBlock.setStoredLevelWithCowGuard(mixedBlockPos, 13);
                    incBlock.setStoredLevelWithCowGuard(mixedBlockPos, 13);

                    vanillaSky.setStoredLevelWithCowGuard(uniform15SkyPos, 7);
                    incSky.setStoredLevelWithCowGuard(uniform15SkyPos, 7);
                    assertSame(SharedUniformDataLayer.of(15), incSky.readVisibleLayer(SectionPos.blockToSection(uniform15SkyPos)));
                    assertEquals(15, incSky.readVisibleSkyLight(uniform15SkyPos));

                    vanillaSky.setStoredLevelWithCowGuard(mixedSkyPos, 9);
                    incSky.setStoredLevelWithCowGuard(mixedSkyPos, 9);

                    cowBlockPositions.add(zeroBlockPos);
                    cowBlockPositions.add(mixedBlockPos);
                    cowSkyPositions.add(uniform15SkyPos);
                    cowSkyPositions.add(mixedSkyPos);

                    if ((i % 5) == 4) {
                        vanillaBlock.commit();
                        incBlock.commit();
                        vanillaSky.commit();
                        incSky.commit();
                    }
                }
                vanillaBlock.commit();
                incBlock.commit();
                vanillaSky.commit();
                incSky.commit();

                assertEquals(0, SharedUniformDataLayer.of(0).get(3, 3, 3));
                assertEquals(15, SharedUniformDataLayer.of(15).get(4, 4, 4));
                for (long pos : cowBlockPositions) {
                    assertEquals(vanillaBlock.readVanillaBlockLight(pos), incBlock.readVisibleBlockLight(pos));
                }
                for (long pos : cowSkyPositions) {
                    assertEquals(vanillaSky.readVanillaSkyLight(pos), incSky.readVisibleSkyLight(pos));
                }

                // 卸载前 90% 区块（900 个完整区块含 (0,0) + 1,980 个边缘区块），分批提交触发 maybeTrim()。
                int unloadFullCount = 900;
                int unloadBorderCount = 1_980;
                for (int batch = 0; batch < 9; batch++) {
                    int fStart = batch * 100;
                    int fEnd = fStart + 100;
                    for (int i = fStart; i < fEnd; i++) {
                        int cx = fullChunkX[i];
                        int cz = fullChunkZ[i];
                        for (int sy = -4; sy < 20; sy++) {
                            long secLong = SectionPos.asLong(cx, sy, cz);
                            vanillaBlock.unloadSection(secLong);
                            incBlock.unloadSection(secLong);
                            vanillaSky.unloadSection(secLong);
                            incSky.unloadSection(secLong);
                        }
                        long colNode = SectionPos.getZeroNode(cx, cz);
                        vanillaSky.setLightEnabled(colNode, false);
                        incSky.setLightEnabled(colNode, false);
                    }
                    int bStart = batch * 220;
                    int bEnd = bStart + 220;
                    for (int i = bStart; i < bEnd; i++) {
                        long secLong = SectionPos.asLong(borderChunkX[i], 4, borderChunkZ[i]);
                        vanillaSky.unloadSection(secLong);
                        incSky.unloadSection(secLong);
                        long colNode = SectionPos.getZeroNode(borderChunkX[i], borderChunkZ[i]);
                        vanillaSky.setLightEnabled(colNode, false);
                        incSky.setLightEnabled(colNode, false);
                    }
                    vanillaBlock.commit();
                    incBlock.commit();
                    vanillaSky.commit();
                    incSky.commit();
                }

                stopReaders.set(true);
                for (Future<?> future : readerFutures) {
                    future.get(15, TimeUnit.SECONDS);
                }

                // 卸载后零残留 key 断言（包含所有卸载 section 与 sky column）。
                OptimisticLong2ObjectOpenHashMap<DataLayer> visBlockMap = incBlock.visibleLayerMap();
                OptimisticLong2ObjectOpenHashMap<DataLayer> visSkyMap = incSky.visibleLayerMap();
                OptimisticLong2IntOpenHashMap visSkyTop = incSky.visibleTopMap();

                int leakedBlockKeys = 0;
                int leakedSkyKeys = 0;
                int leakedTopKeys = 0;
                for (int i = 0; i < unloadFullCount; i++) {
                    int cx = fullChunkX[i];
                    int cz = fullChunkZ[i];
                    for (int sy = -4; sy < 20; sy++) {
                        long secLong = SectionPos.asLong(cx, sy, cz);
                        if (visBlockMap.containsKey(secLong) || incBlock.readVisibleLayer(secLong) != null) {
                            leakedBlockKeys++;
                        }
                        if (visSkyMap.containsKey(secLong) || incSky.readVisibleLayer(secLong) != null) {
                            leakedSkyKeys++;
                        }
                    }
                    long colNode = SectionPos.getZeroNode(cx, cz);
                    if (visSkyTop.containsKey(colNode)) {
                        leakedTopKeys++;
                    }
                }
                for (int i = 0; i < unloadBorderCount; i++) {
                    long secLong = SectionPos.asLong(borderChunkX[i], 4, borderChunkZ[i]);
                    if (visSkyMap.containsKey(secLong) || incSky.readVisibleLayer(secLong) != null) {
                        leakedSkyKeys++;
                    }
                    long colNode = SectionPos.getZeroNode(borderChunkX[i], borderChunkZ[i]);
                    if (visSkyTop.containsKey(colNode)) {
                        leakedTopKeys++;
                    }
                }
                assertEquals(0, leakedBlockKeys, "visibleLayers (block) must have 0 leaked keys after unload");
                assertEquals(0, leakedSkyKeys, "visibleLayers (sky) must have 0 leaked keys after unload");
                assertEquals(0, leakedTopKeys, "visibleTopSections must have 0 leaked keys after unload");
                assertEquals(vanillaBlock.rawVisibleLayerMap().keySet(), visBlockMap.keySet());
                assertEquals(vanillaSky.rawVisibleLayerMap().keySet(), visSkyMap.keySet());
                assertEquals(vanillaSky.rawVisibleTopMap().keySet(), visSkyTop.keySet());

                // 哈希表底层数组容量自动缩容断言。
                int blockSizeAfter = visBlockMap.size();
                int blockCapAfter = hashTableCapacity(visBlockMap);
                int skySizeAfter = visSkyMap.size();
                int skyCapAfter = hashTableCapacity(visSkyMap);
                int skyTopSizeAfter = visSkyTop.size();
                int skyTopCapAfter = hashTableCapacity(visSkyTop);

                assertTrue(blockCapAfter < blockCapBefore,
                        "Block visibleLayers should trim: before=" + blockCapBefore + " after=" + blockCapAfter);
                assertTrue(skyCapAfter < skyCapBefore,
                        "Sky visibleLayers should trim: before=" + skyCapBefore + " after=" + skyCapAfter);
                assertTrue(skyTopCapAfter < skyTopCapBefore,
                        "Sky visibleTopSections should trim: before=" + skyTopCapBefore + " after=" + skyTopCapAfter);

                // 光照读值与原版 100% 一致（保留区全量代表层 + COW 修改点 + 卸载区抽样含 (0,0)）。
                for (int i = unloadFullCount; i < fullChunkCount; i++) {
                    int cx = fullChunkX[i];
                    int cz = fullChunkZ[i];
                    for (int sy : new int[]{-4, 0, 4, 5, 6, 8, 12, 19}) {
                        long blockPos = BlockPos.asLong((cx << 4) + 5, (sy << 4) + 6, (cz << 4) + 7);
                        assertEquals(vanillaBlock.readVanillaBlockLight(blockPos), incBlock.readVisibleBlockLight(blockPos));
                        assertEquals(vanillaSky.readVanillaSkyLight(blockPos), incSky.readVisibleSkyLight(blockPos));
                    }
                }
                for (long pos : cowBlockPositions) {
                    assertEquals(vanillaBlock.readVanillaBlockLight(pos), incBlock.readVisibleBlockLight(pos));
                }
                for (long pos : cowSkyPositions) {
                    assertEquals(vanillaSky.readVanillaSkyLight(pos), incSky.readVisibleSkyLight(pos));
                }
                for (int i = 0; i < 120; i++) {
                    int cx = fullChunkX[i * 7];
                    int cz = fullChunkZ[i * 7];
                    long pos = BlockPos.asLong((cx << 4) + 4, 80, (cz << 4) + 4);
                    assertEquals(vanillaBlock.readVanillaBlockLight(pos), incBlock.readVisibleBlockLight(pos));
                    assertEquals(vanillaSky.readVanillaSkyLight(pos), incSky.readVisibleSkyLight(pos));
                }
                long originPos = BlockPos.asLong(4, 80, 4);
                assertEquals(vanillaBlock.readVanillaBlockLight(originPos), incBlock.readVisibleBlockLight(originPos));
                assertEquals(vanillaSky.readVanillaSkyLight(originPos), incSky.readVisibleSkyLight(originPos));

                long savedUniformBytes = (long) (uniformZeroSections + uniformFifteenSections) * DataLayer.SIZE;
                System.out.printf(Locale.ROOT,
                        "[Sim4 StorageLifecycle] publishedBlock=%d publishedSky=%d uniform0=%d uniform15=%d mixed=%d "
                                + "savedUniformArrays=%.2fMiB concurrentReads=%d "
                                + "blockTable=%d(cap %d->%d) skyTable=%d(cap %d->%d) topTable=%d(cap %d->%d) leaks=0%n",
                        totalPublishedBlockSections, totalPublishedSkySections,
                        uniformZeroSections, uniformFifteenSections, mixedSections,
                        toMiB(savedUniformBytes), optimisticReads.get(),
                        blockSizeAfter, blockCapBefore, blockCapAfter,
                        skySizeAfter, skyCapBefore, skyCapAfter,
                        skyTopSizeAfter, skyTopCapBefore, skyTopCapAfter);
            } finally {
                stopReaders.set(true);
                readerPool.shutdownNow();
            }
        } finally {
            LumenConfig.incrementalSectionSwap = savedToggle;
        }
    }

    private static RegionLightData buildOverworldChunkTemplate() {
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16,
                -64, 320, -4, 24, 384, 256, 256 * 384);
        RegionLightData data = new RegionLightData(bounds, false);
        data.beginFullPopulate();
        // Y=-64..63 (localY 0..127, sections -4..3) 地下全遮光 -> Sky 全 0; Y=64..127 (sections 4..7) 混合; Y=128..319 (sections 8..19) 全空 -> Sky 全 15。
        int solidEndY = 128;
        for (int y = 0; y < solidEndY; y++) {
            int yBase = y * bounds.area();
            Arrays.fill(data.opacity, yBase, yBase + bounds.area(), (byte) 15);
        }
        // 在 section 4..7 (localY 128..191) 构造局部遮光柱与洞穴，以及两个火把光源。
        for (int y = 128; y < 176; y++) {
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    data.opacity[data.localIndex(x, y, z)] = 15;
                }
            }
        }
        data.emission[data.localIndex(10, 148, 10)] = 14;
        data.markEmittingSectionLocal(10, 148, 10);
        data.emission[data.localIndex(12, 166, 12)] = 15;
        data.markEmittingSectionLocal(12, 166, 12);

        new LumenBlockLightEngine().compute(data);
        new LumenSkyLightEngine().compute(data);
        return data;
    }

    private static final class StorageHarness {
        private static final LightChunkGetter NULL_GETTER = new LightChunkGetter() {
            @Override
            public LightChunk getChunkForLighting(int x, int z) {
                return null;
            }

            @Override
            public BlockGetter getLevel() {
                return null;
            }
        };

        private static final Constructor<BlockLightSectionStorage> BLOCK_CTOR =
                findCtor(BlockLightSectionStorage.class, LightChunkGetter.class);
        private static final Constructor<SkyLightSectionStorage> SKY_CTOR =
                findCtor(SkyLightSectionStorage.class, LightChunkGetter.class);

        private static final Field UPDATING_FIELD = findField(LayerLightSectionStorage.class, "updatingSectionData");
        private static final Field VISIBLE_FIELD = findField(LayerLightSectionStorage.class, "visibleSectionData");
        private static final Field CHANGED_FIELD = findField(LayerLightSectionStorage.class, "changedSections");
        private static final Field MAP_FIELD = findField(DataLayerStorageMap.class, "map");
        private static final Class<?> SKY_MAP_CLASS = findClass("net.minecraft.world.level.lighting.SkyLightSectionStorage$SkyDataLayerStorageMap");
        private static final Field SKY_TOP_FIELD = findField(SKY_MAP_CLASS, "topSections");
        private static final Field SKY_LOWEST_Y_FIELD = findField(SKY_MAP_CLASS, "currentLowestY");

        private static final Method QUEUE_SECTION_DATA = findMethod(LayerLightSectionStorage.class, "queueSectionData", long.class, DataLayer.class);
        private static final Method UPDATE_SECTION_STATUS = findMethod(LayerLightSectionStorage.class, "updateSectionStatus", long.class, boolean.class);
        private static final Method MARK_INCONSISTENCIES = findMethod(LayerLightSectionStorage.class, "markNewInconsistencies", LightEngine.class);
        private static final Method SWAP_SECTION_MAP = findMethod(LayerLightSectionStorage.class, "swapSectionMap");
        private static final Method SET_STORED_LEVEL = findMethod(LayerLightSectionStorage.class, "setStoredLevel", long.class, int.class);
        private static final Method BLOCK_GET_LIGHT = findMethod(BlockLightSectionStorage.class, "getLightValue", long.class);
        private static final Method SKY_GET_LIGHT = findMethod(SkyLightSectionStorage.class, "getLightValue", long.class, boolean.class);
        private static final Method SKY_SET_ENABLED = findMethod(SkyLightSectionStorage.class, "setLightEnabled", long.class, boolean.class);
        private static final Method MAP_GET_LAYER = findMethod(DataLayerStorageMap.class, "getLayer", long.class);
        private static final Method MAP_COPY_LAYER = findMethod(DataLayerStorageMap.class, "copyDataLayer", long.class);

        private final LayerLightSectionStorage<?> storage;
        private final boolean sky;
        private final IncrementalSectionStorageSync sync;

        private StorageHarness(LayerLightSectionStorage<?> storage, boolean sky, boolean incremental) {
            this.storage = storage;
            this.sky = sky;
            this.sync = incremental ? attachSync(storage, sky) : null;
        }

        static StorageHarness createBlock(boolean incremental) throws Exception {
            return new StorageHarness(BLOCK_CTOR.newInstance(NULL_GETTER), false, incremental);
        }

        static StorageHarness createSky(boolean incremental) throws Exception {
            return new StorageHarness(SKY_CTOR.newInstance(NULL_GETTER), true, incremental);
        }

        void setLightEnabled(long colNode, boolean enabled) throws Exception {
            SKY_SET_ENABLED.invoke(storage, colNode, enabled);
        }

        void queueAndActivate(long sectionPos, DataLayer layer) throws Exception {
            QUEUE_SECTION_DATA.invoke(storage, sectionPos, layer);
            UPDATE_SECTION_STATUS.invoke(storage, sectionPos, false);
        }

        void unloadSection(long sectionPos) throws Exception {
            QUEUE_SECTION_DATA.invoke(storage, sectionPos, null);
            UPDATE_SECTION_STATUS.invoke(storage, sectionPos, true);
        }

        // 测试环境无 Mixin 注入，等价复现 LayerLightSectionStorageMixin.setStoredLevel HEAD 的 COW 守护。
        void setStoredLevelWithCowGuard(long blockPos, int level) throws Exception {
            long sec = SectionPos.blockToSection(blockPos);
            DataLayerStorageMap<?> updating = updatingMap();
            Object current = MAP_GET_LAYER.invoke(updating, sec);
            if (current instanceof SharedUniformDataLayer) {
                MAP_COPY_LAYER.invoke(updating, sec);
                changedSections().add(sec);
            }
            SET_STORED_LEVEL.invoke(storage, blockPos, level);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        void commit() throws Exception {
            MARK_INCONSISTENCIES.invoke(storage, (Object) null);
            if (sync == null) {
                SWAP_SECTION_MAP.invoke(storage);
                return;
            }
            DataLayerStorageMap updating = updatingMap();
            DataLayerStorageMap visible = visibleMap();
            LongSet changed = changedSections();
            DataLayerStorageMap next = sync.swapSectionMap(updating, visible, changed);
            if (next != visible) {
                VISIBLE_FIELD.set(storage, next);
            }
            if (!changed.isEmpty()) {
                SWAP_SECTION_MAP.invoke(storage);
            }
        }

        DataLayer readVisibleLayer(long sectionPos) throws Exception {
            return sync.getVisibleLayer(visibleMap(), sectionPos);
        }

        int readVisibleBlockLight(long blockPos) throws Exception {
            DataLayer layer = sync.getVisibleLayer(visibleMap(), SectionPos.blockToSection(blockPos));
            if (layer == IncrementalSectionStorageSync.FALLBACK_TO_VANILLA) {
                return readVanillaBlockLight(blockPos);
            }
            return layer == null ? 0 : layer.get(
                    SectionPos.sectionRelative(BlockPos.getX(blockPos)),
                    SectionPos.sectionRelative(BlockPos.getY(blockPos)),
                    SectionPos.sectionRelative(BlockPos.getZ(blockPos))
            );
        }

        int readVisibleSkyLight(long blockPos) throws Exception {
            int value = sync.getVisibleSkyLightValue(visibleMap(), blockPos);
            return value >= 0 ? value : readVanillaSkyLight(blockPos);
        }

        int readVanillaBlockLight(long blockPos) throws Exception {
            return (Integer) BLOCK_GET_LIGHT.invoke(storage, blockPos);
        }

        int readVanillaSkyLight(long blockPos) throws Exception {
            return (Integer) SKY_GET_LIGHT.invoke(storage, blockPos, false);
        }

        @SuppressWarnings("unchecked")
        OptimisticLong2ObjectOpenHashMap<DataLayer> visibleLayerMap() throws Exception {
            return (OptimisticLong2ObjectOpenHashMap<DataLayer>) MAP_FIELD.get(visibleMap());
        }

        @SuppressWarnings("unchecked")
        Long2ObjectOpenHashMap<DataLayer> rawVisibleLayerMap() throws Exception {
            return (Long2ObjectOpenHashMap<DataLayer>) MAP_FIELD.get(visibleMap());
        }

        OptimisticLong2IntOpenHashMap visibleTopMap() throws Exception {
            return (OptimisticLong2IntOpenHashMap) SKY_TOP_FIELD.get(visibleMap());
        }

        Long2IntOpenHashMap rawVisibleTopMap() throws Exception {
            return (Long2IntOpenHashMap) SKY_TOP_FIELD.get(visibleMap());
        }

        private DataLayerStorageMap<?> updatingMap() throws Exception {
            return (DataLayerStorageMap<?>) UPDATING_FIELD.get(storage);
        }

        private DataLayerStorageMap<?> visibleMap() throws Exception {
            return (DataLayerStorageMap<?>) VISIBLE_FIELD.get(storage);
        }

        private LongSet changedSections() throws Exception {
            return (LongSet) CHANGED_FIELD.get(storage);
        }

        private static IncrementalSectionStorageSync attachSync(LayerLightSectionStorage<?> storage, boolean isSky) {
            try {
                final IncrementalSectionStorageSync[] holder = new IncrementalSectionStorageSync[1];
                DataLayerStorageMap<?> updating = (DataLayerStorageMap<?>) UPDATING_FIELD.get(storage);
                DataLayerStorageMap<?> visible = (DataLayerStorageMap<?>) VISIBLE_FIELD.get(storage);
                if (isSky) {
                    Long2IntOpenHashMap origTop = (Long2IntOpenHashMap) SKY_TOP_FIELD.get(updating);
                    int lowestY = SKY_LOWEST_Y_FIELD.getInt(updating);
                    Long2IntOpenHashMap trackedTop = new Long2IntOpenHashMap(origTop) {
                        @Override
                        public int put(long k, int v) {
                            if (holder[0] != null) holder[0].markDirtySkyColumn(k);
                            return super.put(k, v);
                        }

                        @Override
                        public int remove(long k) {
                            if (holder[0] != null) holder[0].markDirtySkyColumn(k);
                            return super.remove(k);
                        }
                    };
                    trackedTop.defaultReturnValue(lowestY);
                    SKY_TOP_FIELD.set(updating, trackedTop);
                }

                IncrementalSectionStorageSync.MapAccess access = new IncrementalSectionStorageSync.MapAccess() {
                    @Override
                    public boolean supportsIncremental(DataLayerStorageMap<?> u, DataLayerStorageMap<?> v) {
                        return true;
                    }

                    @Override
                    public boolean isSky(DataLayerStorageMap<?> map) {
                        return isSky;
                    }

                    @Override
                    public void attachDirtyTracker(DataLayerStorageMap<?> u, LongOpenHashSet dirtySections) {
                        Long2ObjectOpenHashMap<DataLayer> original = getLayerMap(u);
                        Long2ObjectOpenHashMap<DataLayer> tracked = new Long2ObjectOpenHashMap<>(original) {
                            @Override
                            public DataLayer put(long k, DataLayer v) {
                                dirtySections.add(k);
                                return super.put(k, v);
                            }

                            @Override
                            public DataLayer remove(long k) {
                                dirtySections.add(k);
                                return super.remove(k);
                            }
                        };
                        setField(MAP_FIELD, u, tracked);
                    }

                    @Override
                    public void convertToOptimistic(DataLayerStorageMap<?> v) {
                        Long2ObjectOpenHashMap<DataLayer> currentMap = getLayerMap(v);
                        if (!(currentMap instanceof OptimisticLong2ObjectOpenHashMap<?>)) {
                            setField(MAP_FIELD, v, new OptimisticLong2ObjectOpenHashMap<>(currentMap));
                        }
                        if (isSky) {
                            Long2IntOpenHashMap top = getTopSections(v);
                            if (top != null && !(top instanceof OptimisticLong2IntOpenHashMap)) {
                                setField(SKY_TOP_FIELD, v, new OptimisticLong2IntOpenHashMap(top));
                            }
                        }
                    }

                    @Override
                    @SuppressWarnings("unchecked")
                    public Long2ObjectOpenHashMap<DataLayer> getLayerMap(DataLayerStorageMap<?> map) {
                        return (Long2ObjectOpenHashMap<DataLayer>) getField(MAP_FIELD, map);
                    }

                    @Override
                    public Long2IntOpenHashMap getTopSections(DataLayerStorageMap<?> map) {
                        return isSky ? (Long2IntOpenHashMap) getField(SKY_TOP_FIELD, map) : null;
                    }

                    @Override
                    public int getCurrentLowestY(DataLayerStorageMap<?> map) {
                        return isSky ? (Integer) getField(SKY_LOWEST_Y_FIELD, map) : Integer.MAX_VALUE;
                    }

                    @Override
                    public void setCurrentLowestY(DataLayerStorageMap<?> map, int lowestY) {
                        if (isSky) {
                            setField(SKY_LOWEST_Y_FIELD, map, lowestY);
                        }
                    }
                };

                holder[0] = IncrementalSectionStorageSync.forTesting(access, updating, visible);
                return holder[0];
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }

    private static RegionBounds overworldBounds(int chunkX, int chunkZ) {
        return new RegionBounds(chunkX, chunkZ, 1, 1, 48, 48,
                -64, 320, -4, 24, 384, 48 * 48, (int) OVERWORLD_VOLUME);
    }

    private static RegionBounds netherBounds(int chunkX, int chunkZ) {
        return new RegionBounds(chunkX, chunkZ, 1, 1, 48, 48,
                0, 256, 0, 16, 256, 48 * 48, (int) NETHER_VOLUME);
    }

    private static void recordArrays(IdentityHashMap<byte[], Integer> allArrays,
                                     IdentityHashMap<byte[], Integer> flagsArrays,
                                     RegionLightData data) {
        allArrays.put(data.opacity, data.opacity.length);
        allArrays.put(data.emission, data.emission.length);
        allArrays.put(data.blockLight, data.blockLight.length);
        allArrays.put(data.skyLight, data.skyLight.length);
        if (data.materialFlags != null) {
            allArrays.put(data.materialFlags, data.materialFlags.length);
            flagsArrays.put(data.materialFlags, data.materialFlags.length);
        }
    }

    private static long sumValues(IdentityHashMap<byte[], Integer> map) {
        long sum = 0L;
        for (int len : map.values()) {
            sum += len;
        }
        return sum;
    }

    private static long residentMemoryBytes(OwnedRegionCache overworldCache,
                                            OwnedRegionCache netherCache,
                                            RegionLightDataPool pool) throws Exception {
        long total = overworldCache.arrayBytes() + netherCache.arrayBytes();
        Field entriesField = RegionLightDataPool.class.getDeclaredField("entries");
        Field spareField = RegionLightDataPool.class.getDeclaredField("spareMaterialFlags");
        entriesField.setAccessible(true);
        spareField.setAccessible(true);
        synchronized (pool) {
            ArrayDeque<?> entries = (ArrayDeque<?>) entriesField.get(pool);
            for (Object entry : entries) {
                Field dataField = entry.getClass().getDeclaredField("data");
                dataField.setAccessible(true);
                RegionLightData data = (RegionLightData) dataField.get(entry);
                total += data.arrayBytes();
            }
            ArrayDeque<?> spares = (ArrayDeque<?>) spareField.get(pool);
            for (Object spare : spares) {
                Field flagsField = spare.getClass().getDeclaredField("flags");
                flagsField.setAccessible(true);
                byte[] flags = (byte[]) flagsField.get(spare);
                total += flags.length;
            }
        }
        return total;
    }

    private static int hashTableCapacity(Object fastUtilMap) throws Exception {
        Field keyField = findField(fastUtilMap.getClass(), "key");
        long[] keys = (long[]) keyField.get(fastUtilMap);
        return keys.length - 1;
    }

    private static ThreadMXBean requireAllocatedMemoryBean() {
        ThreadMXBean bean = assertInstanceOf(ThreadMXBean.class, ManagementFactory.getThreadMXBean());
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        return bean;
    }

    private static MethodHandle unreflectStaticHandle(Class<?> owner, String name, Class<?>... params) {
        try {
            Method method = owner.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return MethodHandles.lookup().unreflect(method);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Class<?> findClass(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    private static <T> Constructor<T> findCtor(Class<T> owner, Class<?>... params) {
        try {
            Constructor<T> ctor = owner.getDeclaredConstructor(params);
            ctor.setAccessible(true);
            return ctor;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Field findField(Class<?> owner, String name) {
        for (Class<?> cur = owner; cur != null; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new AssertionError("Field not found: " + owner.getName() + "." + name);
    }

    private static Method findMethod(Class<?> owner, String name, Class<?>... params) {
        for (Class<?> cur = owner; cur != null; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new AssertionError("Method not found: " + owner.getName() + "." + name);
    }

    private static Object getField(Field field, Object target) {
        try {
            return field.get(target);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    private static void setField(Field field, Object target, Object value) {
        try {
            field.set(target, value);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    private static double toMiB(long bytes) {
        return bytes / (1024.0 * 1024.0);
    }

    private record SectionFixture(
            PalettedContainer<Object> container,
            Object resolver,
            int[] expectedMaterials,
            boolean hasEmission,
            int expectedLongLength,
            boolean dynamic
    ) {
    }

    private static final class IdentityKey {
        private final Object ref;

        private IdentityKey(Object ref) {
            this.ref = ref;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(ref);
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof IdentityKey other && this.ref == other.ref;
        }
    }
}
