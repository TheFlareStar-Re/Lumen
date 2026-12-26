package net.minecraft.world.level.lighting;

import cn.star.lumen.config.LumenConfig;
import cn.star.lumen.light.storage.IncrementalSectionStorageSync;
import cn.star.lumen.light.storage.OptimisticLong2IntOpenHashMap;
import cn.star.lumen.light.storage.OptimisticLong2ObjectOpenHashMap;
import cn.star.lumen.light.storage.SharedUniformDataLayer;
import com.sun.management.ThreadMXBean;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class IncrementalSectionStorageSyncTest {
    private static final LightChunkGetter NULL_CHUNK_GETTER = new LightChunkGetter() {
        @Override
        public LightChunk getChunkForLighting(int x, int z) {
            return null;
        }

        @Override
        public BlockGetter getLevel() {
            return null;
        }
    };

    private static final Field MAP_FIELD = field(DataLayerStorageMap.class, "map");
    private static final Field SKY_TOP_FIELD = field(SkyLightSectionStorage.SkyDataLayerStorageMap.class, "topSections");
    private static final Field SKY_LOWEST_Y_FIELD = field(SkyLightSectionStorage.SkyDataLayerStorageMap.class, "currentLowestY");
    private static final Field VISIBLE_FIELD = field(LayerLightSectionStorage.class, "visibleSectionData");

    @Test
    void blockIncrementalSyncMatchesVanillaAcrossAddWriteOverwriteCowAndUnload() {
        BlockLightSectionStorage vanilla = new BlockLightSectionStorage(NULL_CHUNK_GETTER);
        BlockLightSectionStorage incremental = new BlockLightSectionStorage(NULL_CHUNK_GETTER);
        IncrementalSectionStorageSync sync = attachSync(incremental);

        long[] sections = {
                SectionPos.asLong(0, 0, 0),
                SectionPos.asLong(1, 2, -1),
                SectionPos.asLong(-3, 0, 4),
                SectionPos.asLong(2, -2, 2)
        };
        long[] sampleBlocks = {
                BlockPos.asLong(8, 8, 8),
                BlockPos.asLong(20, 36, -12),
                BlockPos.asLong(-40, 4, 70),
                BlockPos.asLong(35, -24, 38)
        };

        for (int i = 0; i < sections.length; i++) {
            DataLayer layer = new DataLayer(i + 2);
            vanilla.queueSectionData(sections[i], layer.copy());
            vanilla.updateSectionStatus(sections[i], false);
            incremental.queueSectionData(sections[i], layer.copy());
            incremental.updateSectionStatus(sections[i], false);
        }
        commitBoth(vanilla, incremental, sync);
        assertBlockEqual(vanilla, incremental, sync, sections, sampleBlocks);

        // 验证 COW 隔离：写线程在 swap 前修改 updating，visible 读值保持旧快照直到 swap。
        vanilla.setStoredLevel(sampleBlocks[0], 13);
        incremental.setStoredLevel(sampleBlocks[0], 13);
        assertEquals(2, readBlockLight(incremental, sync, sampleBlocks[0]));
        assertNotSame(
                incremental.updatingSectionData.getLayer(sections[0]),
                sync.getVisibleLayer(incremental.visibleSectionData, sections[0])
        );

        commitBoth(vanilla, incremental, sync);
        assertBlockEqual(vanilla, incremental, sync, sections, sampleBlocks);

        // 覆盖已有 section 并修改一个不存在的邻居层触发删除路径。
        DataLayer overwrite = new DataLayer(9);
        overwrite.set(1, 1, 1, 14);
        vanilla.queueSectionData(sections[1], overwrite.copy());
        incremental.queueSectionData(sections[1], overwrite.copy());
        long extraBlock = BlockPos.asLong(17, 33, -15);
        commitBoth(vanilla, incremental, sync);
        assertBlockEqual(vanilla, incremental, sync, sections, new long[]{sampleBlocks[0], sampleBlocks[1], extraBlock, sampleBlocks[2], sampleBlocks[3]});

        // 卸载/移除 section（含 key 0L），确认 visible 表中不留脏 entry。
        vanilla.queueSectionData(sections[0], null);
        vanilla.updateSectionStatus(sections[0], true);
        incremental.queueSectionData(sections[0], null);
        incremental.updateSectionStatus(sections[0], true);
        commitBoth(vanilla, incremental, sync);
        assertBlockEqual(vanilla, incremental, sync, sections, sampleBlocks);
        assertFalse(incremental.visibleSectionData.map.containsKey(sections[0]));
        assertNull(sync.getVisibleLayer(incremental.visibleSectionData, sections[0]));
    }

    @Test
    void skyIncrementalSyncMatchesVanillaAcrossLowestYTopSectionsAndToggleRebuild() {
        boolean savedToggle = LumenConfig.incrementalSectionSwap;
        try {
            LumenConfig.incrementalSectionSwap = true;
            SkyLightSectionStorage vanilla = new SkyLightSectionStorage(NULL_CHUNK_GETTER);
            SkyLightSectionStorage incremental = new SkyLightSectionStorage(NULL_CHUNK_GETTER);
            IncrementalSectionStorageSync sync = attachSync(incremental);

            vanilla.setLightEnabled(SectionPos.getZeroNode(0, 0), true);
            incremental.setLightEnabled(SectionPos.getZeroNode(0, 0), true);

            long col0Low = SectionPos.asLong(0, 0, 0);
            long col0Mid = SectionPos.asLong(0, 2, 0);
            long col0Top = SectionPos.asLong(0, 4, 0);
            long col1 = SectionPos.asLong(2, -1, -3);

            DataLayer topLayer = new DataLayer(15);
            topLayer.set(4, 0, 4, 11);
            vanilla.queueSectionData(col0Top, topLayer.copy());
            vanilla.updateSectionStatus(col0Top, false);
            vanilla.updateSectionStatus(col0Low, false);
            incremental.queueSectionData(col0Top, topLayer.copy());
            incremental.updateSectionStatus(col0Top, false);
            incremental.updateSectionStatus(col0Low, false);

            // 空中间层需按 BlockPos.getFlatIndex 向上探查到 col0Top 的 y=0 切片，因此此处应返回 11。
            long[] testBlocks = {
                    BlockPos.asLong(4, 20, 4),
                    BlockPos.asLong(4, 64, 4),
                    BlockPos.asLong(4, 80, 4),
                    BlockPos.asLong(4, 8, 4),
                    BlockPos.asLong(36, -10, -44)
            };
            commitBoth(vanilla, incremental, sync);
            assertSkyEqual(vanilla, incremental, sync, testBlocks);

            // 插入更低 Y 的 section 触发 currentLowestY 下探。
            vanilla.queueSectionData(col1, new DataLayer(7));
            vanilla.updateSectionStatus(col1, false);
            incremental.queueSectionData(col1, new DataLayer(7));
            incremental.updateSectionStatus(col1, false);
            commitBoth(vanilla, incremental, sync);
            assertSkyEqual(vanilla, incremental, sync, testBlocks);
            assertEquals(vanilla.visibleSectionData.currentLowestY, incremental.visibleSectionData.currentLowestY);

            // COW 修改并验证提交前隔离。
            vanilla.setStoredLevel(BlockPos.asLong(4, 64, 4), 5);
            incremental.setStoredLevel(BlockPos.asLong(4, 64, 4), 5);
            assertEquals(11, sync.getVisibleSkyLightValue(incremental.visibleSectionData, BlockPos.asLong(4, 20, 4)));
            commitBoth(vanilla, incremental, sync);
            assertSkyEqual(vanilla, incremental, sync, testBlocks);

            // 移除最高层与空列。
            vanilla.queueSectionData(col0Top, null);
            vanilla.updateSectionStatus(col0Top, true);
            vanilla.queueSectionData(col1, null);
            vanilla.updateSectionStatus(col1, true);
            incremental.queueSectionData(col0Top, null);
            incremental.updateSectionStatus(col0Top, true);
            incremental.queueSectionData(col1, null);
            incremental.updateSectionStatus(col1, true);
            commitBoth(vanilla, incremental, sync);
            assertSkyEqual(vanilla, incremental, sync, testBlocks);
            assertFalse(incremental.visibleSectionData.topSections.containsKey(SectionPos.getZeroNode(col1)));

            // 动态切换 incrementalSectionSwap：关闭回退原版后再重新开启重建快照。
            LumenConfig.incrementalSectionSwap = false;
            vanilla.queueSectionData(col0Mid, new DataLayer(9));
            vanilla.updateSectionStatus(col0Mid, false);
            incremental.queueSectionData(col0Mid, new DataLayer(9));
            incremental.updateSectionStatus(col0Mid, false);
            commitBoth(vanilla, incremental, sync);
            assertSkyEqual(vanilla, incremental, sync, testBlocks);

            LumenConfig.incrementalSectionSwap = true;
            vanilla.setStoredLevel(BlockPos.asLong(4, 35, 4), 3);
            incremental.setStoredLevel(BlockPos.asLong(4, 35, 4), 3);
            commitBoth(vanilla, incremental, sync);
            assertSkyEqual(vanilla, incremental, sync, testBlocks);
        } finally {
            LumenConfig.incrementalSectionSwap = savedToggle;
        }
    }

    @Test
    void concurrentReadersAndWriterSurviveRehashShiftKeysAndZeroKeyChurn() throws Exception {
        runConcurrentStress(false);
        runConcurrentStress(true);
    }

    @Test
    void largeTableSwapAllocationIsOrdersOfMagnitudeLowerThanVanillaClone() {
        final int tableEntries = 22_000;
        final int iterations = 300;
        ThreadMXBean bean = assertInstanceOf(ThreadMXBean.class, ManagementFactory.getThreadMXBean());
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);

        BlockLightSectionStorage vanillaBlock = new BlockLightSectionStorage(NULL_CHUNK_GETTER);
        BlockLightSectionStorage incBlock = new BlockLightSectionStorage(NULL_CHUNK_GETTER);
        IncrementalSectionStorageSync blockSync = attachSync(incBlock);
        populateLargeTable(vanillaBlock, incBlock, blockSync, tableEntries);

        SkyLightSectionStorage vanillaSky = new SkyLightSectionStorage(NULL_CHUNK_GETTER);
        SkyLightSectionStorage incSky = new SkyLightSectionStorage(NULL_CHUNK_GETTER);
        IncrementalSectionStorageSync skySync = attachSync(incSky);
        populateLargeTable(vanillaSky, incSky, skySync, tableEntries);

        // 预热 JIT，避免编译分配噪声影响回归基线。
        runSingleSectionChurn(vanillaBlock, null, 20);
        runSingleSectionChurn(incBlock, blockSync, 20);
        runSingleSectionChurn(vanillaSky, null, 20);
        runSingleSectionChurn(incSky, skySync, 20);

        long tid = Thread.currentThread().threadId();
        long t0 = bean.getThreadAllocatedBytes(tid);
        runSingleSectionChurn(vanillaBlock, null, iterations);
        long vanillaBlockBytes = bean.getThreadAllocatedBytes(tid) - t0;

        t0 = bean.getThreadAllocatedBytes(tid);
        runSingleSectionChurn(incBlock, blockSync, iterations);
        long incBlockBytes = bean.getThreadAllocatedBytes(tid) - t0;

        t0 = bean.getThreadAllocatedBytes(tid);
        runSingleSectionChurn(vanillaSky, null, iterations);
        long vanillaSkyBytes = bean.getThreadAllocatedBytes(tid) - t0;

        t0 = bean.getThreadAllocatedBytes(tid);
        runSingleSectionChurn(incSky, skySync, iterations);
        long incSkyBytes = bean.getThreadAllocatedBytes(tid) - t0;

        assertTrue(vanillaBlockBytes > 100L * 1024 * 1024, "Expected vanilla block swap > 100 MiB, got " + vanillaBlockBytes);
        assertTrue(vanillaSkyBytes > 100L * 1024 * 1024, "Expected vanilla sky swap > 100 MiB, got " + vanillaSkyBytes);
        assertTrue(incBlockBytes < 2L * 1024 * 1024, "Expected incremental block swap < 2 MiB, got " + incBlockBytes);
        assertTrue(incSkyBytes < 2L * 1024 * 1024, "Expected incremental sky swap < 2 MiB, got " + incSkyBytes);
        assertTrue(incBlockBytes * 50L < vanillaBlockBytes,
                "Incremental block bytes=" + incBlockBytes + ", vanilla=" + vanillaBlockBytes);
        assertTrue(incSkyBytes * 50L < vanillaSkyBytes,
                "Incremental sky bytes=" + incSkyBytes + ", vanilla=" + vanillaSkyBytes);
    }

    @Test
    void unloadingNinetyPercentRemovesKeysAndTrimsVisibleMaps() {
        final int totalColumns = 6_000;
        final int keepColumns = 600;
        SkyLightSectionStorage storage = new SkyLightSectionStorage(NULL_CHUNK_GETTER);
        IncrementalSectionStorageSync sync = attachSync(storage);

        long[] sections = new long[totalColumns];
        long[] columns = new long[totalColumns];
        for (int i = 0; i < totalColumns; i++) {
            int cx = i % 100;
            int cz = i / 100;
            // 保留区与待卸载区隔开 >= 2 个区块，避免原版 3×3×3 邻接缓冲层在接壤处残留。
            if (i >= keepColumns) {
                cz += 10;
            }
            long sec = SectionPos.asLong(cx, 0, cz);
            sections[i] = sec;
            columns[i] = SectionPos.getZeroNode(sec);
            storage.queueSectionData(sec, new DataLayer(7));
            storage.updateSectionStatus(sec, false);
        }
        storage.markNewInconsistencies(null);
        syncSwap(storage, sync);

        Long2ObjectOpenHashMap<DataLayer> visibleLayers = storage.visibleSectionData.map;
        Long2IntOpenHashMap visibleTop = storage.visibleSectionData.topSections;
        assertEquals(storage.updatingSectionData.map.size(), visibleLayers.size());
        assertEquals(storage.updatingSectionData.topSections.size(), visibleTop.size());
        assertSame(SharedUniformDataLayer.of(7), sync.getVisibleLayer(storage.visibleSectionData, sections[0]));

        Field objNField = field(Long2ObjectOpenHashMap.class, "n");
        Field intNField = field(Long2IntOpenHashMap.class, "n");
        int initialLayerCapacity = (int) getField(objNField, visibleLayers);
        int initialTopCapacity = (int) getField(intNField, visibleTop);
        assertTrue(initialLayerCapacity > 4096, "Expected initial layer capacity > 4096, got " + initialLayerCapacity);
        assertTrue(initialTopCapacity > 4096, "Expected initial top capacity > 4096, got " + initialTopCapacity);

        for (int i = keepColumns; i < totalColumns; i++) {
            storage.queueSectionData(sections[i], null);
            storage.updateSectionStatus(sections[i], true);
        }
        storage.markNewInconsistencies(null);
        syncSwap(storage, sync);

        assertEquals(storage.updatingSectionData.map.size(), visibleLayers.size());
        assertEquals(storage.updatingSectionData.topSections.size(), visibleTop.size());
        for (int i = keepColumns; i < totalColumns; i++) {
            assertFalse(visibleLayers.containsKey(sections[i]));
            assertFalse(visibleTop.containsKey(columns[i]));
        }

        int trimmedLayerCapacity = (int) getField(objNField, visibleLayers);
        int trimmedTopCapacity = (int) getField(intNField, visibleTop);
        assertTrue(trimmedLayerCapacity < initialLayerCapacity,
                "Expected visibleLayers to trim from " + initialLayerCapacity + ", got " + trimmedLayerCapacity);
        assertTrue(trimmedTopCapacity < initialTopCapacity,
                "Expected visibleTopSections to trim from " + initialTopCapacity + ", got " + trimmedTopCapacity);
        assertTrue(trimmedLayerCapacity <= 8192, "Expected trimmed layer capacity <= 8192, got " + trimmedLayerCapacity);
        assertTrue(trimmedTopCapacity <= 4096, "Expected trimmed top capacity <= 4096, got " + trimmedTopCapacity);
    }

    private static void populateLargeTable(LayerLightSectionStorage<?> vanilla, LayerLightSectionStorage<?> inc,
                                           IncrementalSectionStorageSync sync, int count) {
        int side = 128;
        int inserted = 0;
        for (int z = 0; z < side && inserted < count; z++) {
            for (int x = 0; x < side && inserted < count; x++) {
                for (int y = 0; y < 2 && inserted < count; y++) {
                    long pos = SectionPos.asLong(x, y, z);
                    vanilla.queueSectionData(pos, new DataLayer(7));
                    vanilla.updateSectionStatus(pos, false);
                    inc.queueSectionData(pos, new DataLayer(7));
                    inc.updateSectionStatus(pos, false);
                    inserted++;
                }
            }
        }
        commitBoth(vanilla, inc, sync);
    }

    private static void runSingleSectionChurn(LayerLightSectionStorage<?> storage,
                                              IncrementalSectionStorageSync sync, int iterations) {
        long targetBlock = BlockPos.asLong(8, 8, 8);
        for (int i = 0; i < iterations; i++) {
            storage.setStoredLevel(targetBlock, (i & 14) + 1);
            if (sync != null) {
                syncSwap(storage, sync);
            } else {
                storage.swapSectionMap();
            }
        }
    }

    private static void runConcurrentStress(boolean sky) throws Exception {
        LayerLightSectionStorage<?> storage = sky
                ? new SkyLightSectionStorage(NULL_CHUNK_GETTER)
                : new BlockLightSectionStorage(NULL_CHUNK_GETTER);
        IncrementalSectionStorageSync sync = attachSync(storage);

        int keyCount = 256;
        long[] sectionKeys = new long[keyCount];
        long[] blockKeys = new long[keyCount];
        sectionKeys[0] = SectionPos.asLong(0, 0, 0);
        blockKeys[0] = BlockPos.asLong(2, 2, 2);
        for (int i = 1; i < keyCount; i++) {
            int cx = (i % 16) - 8;
            int cz = (i / 16) - 8;
            int cy = (i % 5) - 2;
            sectionKeys[i] = SectionPos.asLong(cx, cy, cz);
            blockKeys[i] = BlockPos.asLong((cx << 4) + 2, (cy << 4) + 2, (cz << 4) + 2);
        }

        int readerCount = 6;
        ExecutorService pool = Executors.newFixedThreadPool(readerCount);
        AtomicBoolean stop = new AtomicBoolean(false);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int r = 0; r < readerCount; r++) {
                final int seed = r + 17;
                futures.add(pool.submit(() -> {
                    Random rng = new Random(seed);
                    startGate.await();
                    while (!stop.get()) {
                        int idx = rng.nextInt(keyCount);
                        if (sky) {
                            int val = sync.getVisibleSkyLightValue(storage.visibleSectionData, blockKeys[idx]);
                            assertTrue(val == 0 || val == 15 || (val >= 1 && val <= 14), "Invalid sky light: " + val);
                        } else {
                            DataLayer layer = sync.getVisibleLayer(storage.visibleSectionData, sectionKeys[idx]);
                            if (layer != null) {
                                int val = layer.get(2, 2, 2);
                                assertTrue(val >= 0 && val <= 15, "Invalid block light: " + val);
                            }
                        }
                    }
                    return null;
                }));
            }

            startGate.countDown();
            Random writerRng = new Random(42);
            for (int step = 0; step < 1500; step++) {
                int batch = 1 + writerRng.nextInt(4);
                for (int b = 0; b < batch; b++) {
                    int idx = (step + b) % keyCount;
                    long sec = sectionKeys[idx];
                    if ((step & 7) == 0 || idx == 0 && (step & 3) == 0) {
                        if (storage.storingLightForSection(sec)) {
                            storage.queueSectionData(sec, null);
                            storage.updateSectionStatus(sec, true);
                        } else {
                            storage.queueSectionData(sec, new DataLayer(11));
                            storage.updateSectionStatus(sec, false);
                        }
                    } else {
                        if (!storage.storingLightForSection(sec)) {
                            storage.queueSectionData(sec, new DataLayer(5));
                            storage.updateSectionStatus(sec, false);
                            storage.markNewInconsistencies(null);
                        }
                        storage.setStoredLevel(blockKeys[idx], 1 + ((step + idx) % 14));
                    }
                }
                storage.markNewInconsistencies(null);
                syncSwap(storage, sync);
            }
            stop.set(true);
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            stop.set(true);
            pool.shutdownNow();
        }
    }

    private static void commitBoth(LayerLightSectionStorage<?> vanilla, LayerLightSectionStorage<?> inc,
                                   IncrementalSectionStorageSync sync) {
        vanilla.markNewInconsistencies(null);
        vanilla.swapSectionMap();
        inc.markNewInconsistencies(null);
        syncSwap(inc, sync);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void syncSwap(LayerLightSectionStorage storage, IncrementalSectionStorageSync sync) {
        DataLayerStorageMap next = sync.swapSectionMap(storage.updatingSectionData, storage.visibleSectionData, storage.changedSections);
        if (next != storage.visibleSectionData) {
            setField(VISIBLE_FIELD, storage, next);
        }
        if (!storage.changedSections.isEmpty()) {
            storage.swapSectionMap();
        }
    }

    private static void assertBlockEqual(BlockLightSectionStorage vanilla, BlockLightSectionStorage inc,
                                         IncrementalSectionStorageSync sync, long[] sections, long[] blocks) {
        for (long sec : sections) {
            DataLayer expected = vanilla.getDataLayer(sec, false);
            DataLayer actual = sync.getVisibleLayer(inc.visibleSectionData, sec);
            if (expected == null) {
                assertNull(actual);
            } else {
                assertNotNull(actual);
                assertArrayEquals(expected.copy().getData(), actual.copy().getData());
            }
        }
        for (long block : blocks) {
            assertEquals(vanilla.getLightValue(block), readBlockLight(inc, sync, block));
        }
    }

    private static int readBlockLight(BlockLightSectionStorage storage, IncrementalSectionStorageSync sync, long blockPos) {
        DataLayer layer = sync.getVisibleLayer(storage.visibleSectionData, SectionPos.blockToSection(blockPos));
        if (layer == IncrementalSectionStorageSync.FALLBACK_TO_VANILLA) {
            return storage.getLightValue(blockPos);
        }
        return layer == null ? 0 : layer.get(
                SectionPos.sectionRelative(BlockPos.getX(blockPos)),
                SectionPos.sectionRelative(BlockPos.getY(blockPos)),
                SectionPos.sectionRelative(BlockPos.getZ(blockPos))
        );
    }

    private static void assertSkyEqual(SkyLightSectionStorage vanilla, SkyLightSectionStorage inc,
                                       IncrementalSectionStorageSync sync, long[] blocks) {
        for (long block : blocks) {
            int expected = vanilla.getLightValue(block, false);
            int actual = sync.getVisibleSkyLightValue(inc.visibleSectionData, block);
            if (actual < 0) {
                actual = inc.getLightValue(block, false);
            }
            assertEquals(expected, actual, "Mismatch at block " + BlockPos.of(block));
        }
    }

    private static IncrementalSectionStorageSync attachSync(LayerLightSectionStorage<?> storage) {
        final IncrementalSectionStorageSync[] holder = new IncrementalSectionStorageSync[1];
        boolean isSky = storage instanceof SkyLightSectionStorage;
        if (isSky) {
            SkyLightSectionStorage.SkyDataLayerStorageMap updating = (SkyLightSectionStorage.SkyDataLayerStorageMap) storage.updatingSectionData;
            Long2IntOpenHashMap trackedTop = new Long2IntOpenHashMap(updating.topSections) {
                @Override
                public int put(long k, int v) {
                    if (holder[0] != null) {
                        holder[0].markDirtySkyColumn(k);
                    }
                    return super.put(k, v);
                }

                @Override
                public int remove(long k) {
                    if (holder[0] != null) {
                        holder[0].markDirtySkyColumn(k);
                    }
                    return super.remove(k);
                }
            };
            trackedTop.defaultReturnValue(updating.currentLowestY);
            setField(SKY_TOP_FIELD, updating, trackedTop);
        }

        IncrementalSectionStorageSync.MapAccess access = new IncrementalSectionStorageSync.MapAccess() {
            @Override
            public boolean supportsIncremental(DataLayerStorageMap<?> updating, DataLayerStorageMap<?> visible) {
                return true;
            }

            @Override
            public boolean isSky(DataLayerStorageMap<?> map) {
                return map instanceof SkyLightSectionStorage.SkyDataLayerStorageMap;
            }

            @Override
            public void attachDirtyTracker(DataLayerStorageMap<?> updating, LongOpenHashSet dirtySections) {
                Long2ObjectOpenHashMap<DataLayer> original = getLayerMap(updating);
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
                setField(MAP_FIELD, updating, tracked);
            }

            @Override
            public void convertToOptimistic(DataLayerStorageMap<?> visible) {
                Long2ObjectOpenHashMap<DataLayer> currentMap = getLayerMap(visible);
                if (!(currentMap instanceof OptimisticLong2ObjectOpenHashMap<?>)) {
                    setField(MAP_FIELD, visible, new OptimisticLong2ObjectOpenHashMap<>(currentMap));
                }
                if (visible instanceof SkyLightSectionStorage.SkyDataLayerStorageMap skyVisible) {
                    Long2IntOpenHashMap top = skyVisible.topSections;
                    if (!(top instanceof OptimisticLong2IntOpenHashMap)) {
                        setField(SKY_TOP_FIELD, skyVisible, new OptimisticLong2IntOpenHashMap(top));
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
                return map instanceof SkyLightSectionStorage.SkyDataLayerStorageMap sky ? sky.topSections : null;
            }

            @Override
            public int getCurrentLowestY(DataLayerStorageMap<?> map) {
                return map instanceof SkyLightSectionStorage.SkyDataLayerStorageMap sky ? sky.currentLowestY : Integer.MAX_VALUE;
            }

            @Override
            public void setCurrentLowestY(DataLayerStorageMap<?> map, int lowestY) {
                if (map instanceof SkyLightSectionStorage.SkyDataLayerStorageMap sky) {
                    setField(SKY_LOWEST_Y_FIELD, sky, lowestY);
                }
            }
        };

        holder[0] = IncrementalSectionStorageSync.forTesting(access, storage.updatingSectionData, storage.visibleSectionData);
        return holder[0];
    }

    private static Field field(Class<?> owner, String name) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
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
}
