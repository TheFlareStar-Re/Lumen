package cn.star.lumen.light.runtime;

import com.sun.management.ThreadMXBean;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PendingLightNotificationsTest {
    private record LegacyNotification(LightLayer layer, long sectionPos) {
    }

    @Test
    void deduplicatesAndPreservesPerLayerInsertionOrderIdenticallyToLegacySet() {
        PendingLightNotifications pending = new PendingLightNotifications();
        Set<LegacyNotification> legacySet = new HashSet<>();
        ArrayDeque<LegacyNotification> legacyQueue = new ArrayDeque<>();

        for (int cx = 0; cx < 3; cx++) {
            for (int cz = 0; cz < 3; cz++) {
                for (int sy = -2; sy <= 6; sy++) {
                    SectionPos pos = SectionPos.of(cx, sy, cz);
                    LightLayer layer = (sy & 1) == 0 ? LightLayer.SKY : LightLayer.BLOCK;
                    pending.queueAffected(layer, pos);
                    for (int ox = -1; ox <= 1; ox++) {
                        for (int oy = -1; oy <= 1; oy++) {
                            for (int oz = -1; oz <= 1; oz++) {
                                LegacyNotification n = new LegacyNotification(layer,
                                        SectionPos.of(pos.x() + ox, pos.y() + oy, pos.z() + oz).asLong());
                                if (legacySet.add(n)) {
                                    legacyQueue.addLast(n);
                                }
                            }
                        }
                    }
                }
            }
        }

        List<LegacyNotification> drained = new ArrayList<>();
        LightChunkGetter getter = new LightChunkGetter() {
            @Override
            public LightChunk getChunkForLighting(int x, int z) {
                return null;
            }

            @Override
            public BlockGetter getLevel() {
                return null;
            }

            @Override
            public void onLightUpdate(LightLayer layer, SectionPos sectionPos) {
                drained.add(new LegacyNotification(layer, sectionPos.asLong()));
            }
        };

        pending.drain(getter);

        assertTrue(pending.isEmpty());
        assertEquals(legacySet.size(), drained.size());
        assertEquals(legacySet, new HashSet<>(drained));

        // 校验 Block 通知先于 Sky 通知且各自严格保持首次插入顺序。
        List<Long> expectedBlock = new ArrayList<>();
        List<Long> expectedSky = new ArrayList<>();
        for (LegacyNotification n : legacyQueue) {
            if (n.layer() == LightLayer.BLOCK) {
                expectedBlock.add(n.sectionPos());
            } else {
                expectedSky.add(n.sectionPos());
            }
        }
        List<Long> actualBlock = new ArrayList<>();
        List<Long> actualSky = new ArrayList<>();
        boolean sawSky = false;
        for (LegacyNotification n : drained) {
            if (n.layer() == LightLayer.SKY) {
                sawSky = true;
                actualSky.add(n.sectionPos());
            } else {
                assertFalse(sawSky, "Block notification emitted after Sky notification");
                actualBlock.add(n.sectionPos());
            }
        }
        assertEquals(expectedBlock, actualBlock);
        assertEquals(expectedSky, actualSky);
    }

    @Test
    void clearsSafelyOnExceptionAndTrimsOversizedBuffers() {
        PendingLightNotifications pending = new PendingLightNotifications();
        for (int i = 0; i < 200; i++) {
            pending.queueAffected(LightLayer.SKY, SectionPos.of(i * 4, 0, i * 4));
        }
        assertTrue(pending.size() > 4096);

        LightChunkGetter failing = new LightChunkGetter() {
            @Override
            public LightChunk getChunkForLighting(int x, int z) {
                return null;
            }

            @Override
            public BlockGetter getLevel() {
                return null;
            }

            @Override
            public void onLightUpdate(LightLayer layer, SectionPos sectionPos) {
                throw new IllegalStateException("boom");
            }
        };

        assertThrows(IllegalStateException.class, () -> pending.drain(failing));
        assertTrue(pending.isEmpty());
        assertEquals(0, pending.size());
    }

    @Test
    void queueSectionDeduplicatesSameSectionWithoutExpandingToNeighbors() {
        PendingLightNotifications pending = new PendingLightNotifications();
        SectionPos center = SectionPos.of(4, 3, -2);
        SectionPos sameChunkUpper = SectionPos.of(4, 4, -2);
        SectionPos crossChunkNeighbor = SectionPos.of(5, 3, -2);

        // 模拟短窗口同一区块同一 section 连续多次变更，以及跨区块边界真实变更
        for (int i = 0; i < 5; i++) {
            pending.queueSection(LightLayer.BLOCK, center);
            pending.queueSection(LightLayer.SKY, center);
        }
        pending.queueSection(LightLayer.BLOCK, sameChunkUpper);
        pending.queueSection(LightLayer.BLOCK, crossChunkNeighbor);

        assertEquals(4, pending.size());
        List<LegacyNotification> drained = new ArrayList<>();
        LightChunkGetter getter = new LightChunkGetter() {
            @Override
            public LightChunk getChunkForLighting(int x, int z) {
                return null;
            }

            @Override
            public BlockGetter getLevel() {
                return null;
            }

            @Override
            public void onLightUpdate(LightLayer layer, SectionPos sectionPos) {
                drained.add(new LegacyNotification(layer, sectionPos.asLong()));
            }
        };

        pending.drain(getter);

        assertTrue(pending.isEmpty());
        assertEquals(List.of(
                new LegacyNotification(LightLayer.BLOCK, center.asLong()),
                new LegacyNotification(LightLayer.BLOCK, sameChunkUpper.asLong()),
                new LegacyNotification(LightLayer.BLOCK, crossChunkNeighbor.asLong()),
                new LegacyNotification(LightLayer.SKY, center.asLong())
        ), drained);
    }

    @Test
    void allocationBenchmarkDemonstratesNearZeroOverheadPerSection() {
        ThreadMXBean bean = assertInstanceOf(ThreadMXBean.class, ManagementFactory.getThreadMXBean());
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);

        PendingLightNotifications reusable = new PendingLightNotifications();
        HashSet<LegacyNotification> legacySet = new HashSet<>(1000);
        ArrayDeque<LegacyNotification> legacyQueue = new ArrayDeque<>(1000);
        long[] sink = new long[1];

        LightChunkGetter getter = new LightChunkGetter() {
            @Override
            public LightChunk getChunkForLighting(int x, int z) {
                return null;
            }

            @Override
            public BlockGetter getLevel() {
                return null;
            }

            @Override
            public void onLightUpdate(LightLayer layer, SectionPos sectionPos) {
                sink[0] ^= sectionPos.asLong() + layer.ordinal();
            }
        };

        int warmup = 80;
        int iterations = 300;
        for (int i = 0; i < warmup; i++) {
            runLegacyNotifications(legacySet, legacyQueue, getter);
            runNewNotifications(reusable, getter);
        }

        long tid = Thread.currentThread().getId();
        long start = bean.getThreadAllocatedBytes(tid);
        for (int i = 0; i < iterations; i++) {
            runLegacyNotifications(legacySet, legacyQueue, getter);
        }
        long legacyBytes = bean.getThreadAllocatedBytes(tid) - start;

        start = bean.getThreadAllocatedBytes(tid);
        for (int i = 0; i < iterations; i++) {
            runNewNotifications(reusable, getter);
        }
        long newBytes = bean.getThreadAllocatedBytes(tid) - start;

        assertNotEquals(Long.MIN_VALUE, sink[0]);
        double reduction = 100.0 * (legacyBytes - newBytes) / Math.max(1L, legacyBytes);
        System.out.printf("PendingLightNotifications Benchmark (%d batches): legacy=%d bytes, new=%d bytes (reduction=%.2f%%)%n",
                iterations, legacyBytes, newBytes, reduction);
        assertTrue(newBytes * 10L < legacyBytes,
                "Expected >90% allocation reduction, legacy=" + legacyBytes + ", new=" + newBytes);
    }

    private static void runLegacyNotifications(HashSet<LegacyNotification> set,
                                               ArrayDeque<LegacyNotification> queue,
                                               LightChunkGetter getter) {
        for (int cx = 0; cx < 2; cx++) {
            for (int cz = 0; cz < 2; cz++) {
                for (int sy = -4; sy < 20; sy++) {
                    SectionPos pos = SectionPos.of(cx, sy, cz);
                    for (int ox = -1; ox <= 1; ox++) {
                        for (int oy = -1; oy <= 1; oy++) {
                            for (int oz = -1; oz <= 1; oz++) {
                                SectionPos neighbor = SectionPos.of(pos.x() + ox, pos.y() + oy, pos.z() + oz);
                                LegacyNotification n = new LegacyNotification(LightLayer.SKY, neighbor.asLong());
                                if (set.add(n)) {
                                    queue.addLast(n);
                                }
                            }
                        }
                    }
                }
            }
        }
        while (!queue.isEmpty()) {
            LegacyNotification n = queue.removeFirst();
            getter.onLightUpdate(n.layer(), SectionPos.of(n.sectionPos()));
        }
        set.clear();
    }

    private static void runNewNotifications(PendingLightNotifications pending, LightChunkGetter getter) {
        for (int cx = 0; cx < 2; cx++) {
            for (int cz = 0; cz < 2; cz++) {
                for (int sy = -4; sy < 20; sy++) {
                    pending.queueAffected(LightLayer.SKY, SectionPos.of(cx, sy, cz));
                }
            }
        }
        pending.drain(getter);
    }
}
