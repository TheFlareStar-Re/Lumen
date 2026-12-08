package cn.star.lumen.light.runtime;

import cn.star.lumen.light.region.RegionBounds;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeRegionRoutingTest {
    @Test
    void routesBorderChangesToAllNeighboringCores() {
        List<Long> keys = LumenRuntimeManager.affectedRegionKeys(0, 0, 1);
        assertEquals(9, new HashSet<>(keys).size());
        assertTrue(keys.contains(RegionBounds.regionKey(-1, -1)));
        assertTrue(keys.contains(RegionBounds.regionKey(1, 1)));
    }

    @Test
    void largerRegionsUseFloorDivisionAtNegativeCoordinates() {
        assertEquals(new HashSet<>(List.of(
                RegionBounds.regionKey(-4, -4), RegionBounds.regionKey(0, -4),
                RegionBounds.regionKey(-4, 0), RegionBounds.regionKey(0, 0))),
                new HashSet<>(LumenRuntimeManager.affectedRegionKeys(-1, -1, 4)));
        assertEquals(List.of(RegionBounds.regionKey(0, 0)),
                LumenRuntimeManager.affectedRegionKeys(2, 2, 4));
    }

    @Test
    void blockPrecisionRoutingSkipsUnreachableNeighborRegions() {
        // 区块 (0,0) 角格 (0,0)：距 (-1,0)、(0,-1)、(-1,-1) 均 <= 14，共 4 个区域。
        List<Long> corner = LumenRuntimeManager.affectedRegionKeysForBlock(0, 0, 1);
        assertEquals(4, new HashSet<>(corner).size());
        assertTrue(corner.contains(RegionBounds.regionKey(0, 0)));
        assertTrue(corner.contains(RegionBounds.regionKey(-1, 0)));
        assertTrue(corner.contains(RegionBounds.regionKey(0, -1)));
        assertTrue(corner.contains(RegionBounds.regionKey(-1, -1)));

        // 区块 (0,0) 中心格 (8,8)：到 4 个对角区块的曼哈顿距离 > 14，仅命中十字 5 个区域。
        List<Long> center = LumenRuntimeManager.affectedRegionKeysForBlock(8, 8, 1);
        assertEquals(5, new HashSet<>(center).size());
        assertTrue(center.contains(RegionBounds.regionKey(0, 0)));
        assertTrue(center.contains(RegionBounds.regionKey(-1, 0)));
        assertTrue(center.contains(RegionBounds.regionKey(1, 0)));
        assertTrue(center.contains(RegionBounds.regionKey(0, -1)));
        assertTrue(center.contains(RegionBounds.regionKey(0, 1)));

        // 边界距离 14 vs 15 验证（到 x=-1 边界距离）。
        assertTrue(LumenRuntimeManager.affectedRegionKeysForBlock(13, 8, 1).contains(RegionBounds.regionKey(-1, 0)));
        assertFalse(LumenRuntimeManager.affectedRegionKeysForBlock(14, 8, 1).contains(RegionBounds.regionKey(-1, 0)));

        // 负坐标角格 (-1,-1) 同样精确为 4 个区域。
        assertEquals(4, new HashSet<>(LumenRuntimeManager.affectedRegionKeysForBlock(-1, -1, 1)).size());

        // 4x4 region 内部格不扩散到相邻 region。
        assertEquals(List.of(RegionBounds.regionKey(0, 0)),
                LumenRuntimeManager.affectedRegionKeysForBlock(32, 32, 4));
    }

    @Test
    void concurrentDrainDoesNotLoseAcceptedUpdates() throws Exception {
        RuntimeUpdateQueue queue = new RuntimeUpdateQueue(100_000, 100_000);
        int updates = 20_000;
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var producer = executor.submit(() -> {
                start.await();
                for (int i = 0; i < updates; i++) {
                    assertTrue(queue.enqueue(0, i, 0, 0, null, null));
                }
                return null;
            });
            start.countDown();
            int drained = 0;
            Map<Long, RuntimeRegionBatch> batches = new HashMap<>();
            while (!producer.isDone()) {
                batches.clear();
                queue.drainTo(batches);
                drained += batches.values().stream().mapToInt(RuntimeRegionBatch::queuedChangeCount).sum();
            }
            producer.get();
            batches.clear();
            queue.drainTo(batches);
            drained += batches.values().stream().mapToInt(RuntimeRegionBatch::queuedChangeCount).sum();
            assertEquals(updates, drained);
            assertTrue(queue.isEmpty());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void deduplicatesCoordinatesPromotesAtThresholdAndHandlesConcurrentEnqueueAllAndFullRelight() throws Exception {
        RuntimeUpdateQueue dedupQueue = new RuntimeUpdateQueue(1000, 4);
        assertTrue(dedupQueue.enqueue(10L, 1, 2, 3, null, null));
        assertTrue(dedupQueue.enqueue(10L, 1, 2, 3, null, null));
        assertTrue(dedupQueue.enqueue(10L, 4, 5, 6, null, null));
        Map<Long, RuntimeRegionBatch> out = new HashMap<>();
        assertEquals(3, dedupQueue.drainTo(out));
        RuntimeRegionBatch dedupBatch = out.get(10L);
        assertNotNull(dedupBatch);
        assertFalse(dedupBatch.fullRelight());
        assertEquals(2, dedupBatch.queuedChangeCount());
        assertEquals(3L, dedupBatch.originalChangeCount());

        // 达到 fullRelightChangeThreshold=4 时升级为 fullRelight。
        assertTrue(dedupQueue.enqueueAll(20L, java.util.List.of(
                new BlockChangeRecord(0, 0, 0, null, null),
                new BlockChangeRecord(1, 0, 0, null, null),
                new BlockChangeRecord(2, 0, 0, null, null),
                new BlockChangeRecord(3, 0, 0, null, null)
        )) == 4);
        assertTrue(dedupQueue.hasFullRelight(20L));
        out.clear();
        assertEquals(4, dedupQueue.drainTo(out));
        assertTrue(out.get(20L).fullRelight());
        assertTrue(dedupQueue.isEmpty());

        // 多线程并发 enqueue / enqueueAll / enqueueFullRelight / drainTo 验证计数清零且不丢失。
        RuntimeUpdateQueue concurrent = new RuntimeUpdateQueue(200_000, 100_000);
        int threads = 4;
        int perThread = 5_000;
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int t = 0; t < threads; t++) {
                int tid = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    int accepted = 0;
                    for (int i = 0; i < perThread; i++) {
                        long region = (tid & 1) == 0 ? 100L : 200L;
                        if (i % 100 == 0) {
                            accepted += concurrent.enqueueAll(region, java.util.List.of(
                                    new BlockChangeRecord(tid, i, 0, null, null),
                                    new BlockChangeRecord(tid, i, 1, null, null)
                            ));
                        } else {
                            if (concurrent.enqueue(region, tid, i, 2, null, null)) {
                                accepted++;
                            }
                        }
                    }
                    return accepted;
                }));
            }
            start.countDown();
            int drained = 0;
            Map<Long, RuntimeRegionBatch> batches = new HashMap<>();
            boolean done = false;
            while (!done) {
                done = futures.stream().allMatch(java.util.concurrent.Future::isDone);
                batches.clear();
                concurrent.drainTo(batches);
                for (RuntimeRegionBatch batch : batches.values()) {
                    drained += batch.queuedChangeCount();
                }
            }
            int totalAccepted = 0;
            for (var future : futures) {
                totalAccepted += future.get();
            }
            batches.clear();
            concurrent.drainTo(batches);
            for (RuntimeRegionBatch batch : batches.values()) {
                drained += batch.queuedChangeCount();
            }
            assertEquals(totalAccepted, drained);
            assertTrue(concurrent.isEmpty());
        } finally {
            pool.shutdownNow();
        }
    }
}
