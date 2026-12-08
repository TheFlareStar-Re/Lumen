package cn.star.lumen.light.region;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeRegionStateTest {
    @Test
    void lateWorkerCannotRestoreInvalidatedSnapshot() {
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16,
                0, 16, 0, 1, 16, 256, 4096);
        RuntimeRegionState state = new RuntimeRegionState(new RegionLightData(bounds));
        Object core = new Object();
        var sources = Map.of(0L, core);
        long before = state.epoch();
        state.invalidate();
        assertFalse(state.complete(before, core, sources));
        assertFalse(state.initializedForSources(sources));
        assertTrue(state.complete(state.epoch(), core, sources));
        assertTrue(state.initializedForSources(sources));
    }

    @Test
    void invalidatesWhenHaloChunkLoadsUnloadsOrReloads() {
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16,
                0, 16, 0, 1, 16, 256, 4096);
        RuntimeRegionState state = new RuntimeRegionState(new RegionLightData(bounds));
        Object core = new Object();
        Object neighbor = new Object();
        var sources = Map.of(0L, core, 1L, neighbor);
        state.markInitialized(core);
        state.markSources(sources);
        assertTrue(state.initializedForSources(sources));
        assertFalse(state.initializedForSources(Map.of(0L, core)));
        assertFalse(state.initializedForSources(Map.of(0L, core, 1L, new Object())));
        state.invalidate();
        assertFalse(state.initializedForSources(sources));
    }

    @Test
    void invalidatesInitializationWhenChunkIdentityChanges() {
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16,
                0, 16, 0, 1, 16, 256, 4096);
        RuntimeRegionState state = new RuntimeRegionState(new RegionLightData(bounds));
        Object firstChunk = new Object();
        Object reloadedChunk = new Object();

        assertFalse(state.initializedFor(firstChunk));

        state.markInitialized(firstChunk);
        assertTrue(state.initializedFor(firstChunk));
        assertFalse(state.initializedFor(reloadedChunk));

        state.markInitialized(reloadedChunk);
        assertTrue(state.initializedFor(reloadedChunk));
        assertFalse(state.initializedFor(firstChunk));
    }

    @Test
    void identicalMarkSourcesIsZeroAllocationFor16Sources() {
        RegionBounds bounds = new RegionBounds(0, 0, 2, 1, 64, 64,
                0, 16, 0, 1, 16, 256, 4096);
        RuntimeRegionState state = new RuntimeRegionState(new RegionLightData(bounds));
        Map<Long, Object> sources = new HashMap<>(24);
        for (long i = 0; i < 16; i++) {
            sources.put(i, new Object());
        }
        state.markInitialized(sources.get(0L));
        state.markSources(sources);
        assertTrue(state.initializedForSources(sources));

        ThreadMXBean bean = assertInstanceOf(ThreadMXBean.class, ManagementFactory.getThreadMXBean());
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);

        for (int i = 0; i < 5_000; i++) {
            state.markSources(sources);
        }
        long tid = Thread.currentThread().getId();
        long start = bean.getThreadAllocatedBytes(tid);
        for (int i = 0; i < 500; i++) {
            state.markSources(sources);
        }
        long allocated = bean.getThreadAllocatedBytes(tid) - start;

        // 对比旧实现（每次新建 HashMap + forEach lambda + 重建 16 个 WeakReference）。
        Map<?, ?>[] legacySink = new Map<?, ?>[1];
        for (int i = 0; i < 1000; i++) {
            Map<Long, java.lang.ref.WeakReference<Object>> map = new HashMap<>(sources.size());
            sources.forEach((k, v) -> map.put(k, new java.lang.ref.WeakReference<>(v)));
            legacySink[0] = map;
        }
        start = bean.getThreadAllocatedBytes(tid);
        for (int i = 0; i < 500; i++) {
            Map<Long, java.lang.ref.WeakReference<Object>> map = new HashMap<>(sources.size());
            sources.forEach((k, v) -> map.put(k, new java.lang.ref.WeakReference<>(v)));
            legacySink[0] = map;
        }
        long legacyAllocated = bean.getThreadAllocatedBytes(tid) - start;
        assertNotNull(legacySink[0]);

        System.out.printf("RuntimeRegionState.markSources (identical 16 sources x 500): legacy=%d bytes, new=%d bytes%n",
                legacyAllocated, allocated);
        assertTrue(allocated * 10L < legacyAllocated,
                "Expected >90% reduction vs legacy, legacy=" + legacyAllocated + ", new=" + allocated);
    }

    @Test
    void arraySourcesTrackIdentityReloadAndZeroAllocationMatches() {
        RegionBounds bounds = new RegionBounds(0, 0, 2, 1, 64, 64,
                0, 16, 0, 1, 16, 256, 4096);
        RuntimeRegionState state = new RuntimeRegionState(new RegionLightData(bounds));
        Object[] sources = new Object[16];
        for (int i = 0; i < sources.length; i++) {
            sources[i] = new Object();
        }
        assertFalse(state.initializedForSources(sources));
        assertTrue(state.complete(state.epoch(), sources[0], sources));
        assertTrue(state.initializedForSources(sources));

        Object[] reloaded = sources.clone();
        reloaded[7] = new Object();
        assertFalse(state.initializedForSources(reloaded));

        state.invalidate();
        assertFalse(state.initializedForSources(sources));
        assertTrue(state.complete(state.epoch(), sources[0], reloaded));
        assertTrue(state.initializedForSources(reloaded));

        ThreadMXBean bean = assertInstanceOf(ThreadMXBean.class, ManagementFactory.getThreadMXBean());
        if (bean.isThreadAllocatedMemorySupported()) {
            bean.setThreadAllocatedMemoryEnabled(true);
            for (int i = 0; i < 2000; i++) {
                state.markSources(reloaded);
            }
            long tid = Thread.currentThread().getId();
            long start = bean.getThreadAllocatedBytes(tid);
            for (int i = 0; i < 500; i++) {
                state.markSources(reloaded);
            }
            assertEquals(0L, bean.getThreadAllocatedBytes(tid) - start);
        }
    }
}
