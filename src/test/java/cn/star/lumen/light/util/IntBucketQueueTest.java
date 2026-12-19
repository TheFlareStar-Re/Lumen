package cn.star.lumen.light.util;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

class IntBucketQueueTest {
    @Test
    void skipsInactiveLowerBucketsAndOrdersHigherLevelsFirst() throws Exception {
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        Field bucketsField = IntBucketQueue.class.getDeclaredField("buckets");
        bucketsField.setAccessible(true);
        int[][] buckets = (int[][]) bucketsField.get(queue);
        assertEquals(0, buckets[0].length);
        assertEquals(0, buckets[1].length);
        assertEquals(256, buckets[2].length);

        queue.enqueueUnchecked(3, 100);
        queue.enqueueUnchecked(15, 200);
        queue.enqueueUnchecked(15, 201);
        assertEquals(200, queue.poll());
        assertEquals(201, queue.poll());
        assertEquals(100, queue.poll());
        assertEquals(-1, queue.poll());
    }

    @Test
    void shrinksOversizedBucketsAfterSustainedLowUsage() throws Exception {
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        for (int i = 0; i < 70_000; i++) {
            queue.enqueueUnchecked(15, i);
        }

        Field bucketsField = IntBucketQueue.class.getDeclaredField("buckets");
        bucketsField.setAccessible(true);
        int[][] buckets = (int[][]) bucketsField.get(queue);
        assertTrue(buckets[15].length >= 65536);

        for (int cycle = 0; cycle < 8; cycle++) {
            queue.clear();
            queue.enqueueUnchecked(15, cycle);
        }
        queue.clear();
        assertEquals(256, buckets[15].length);
    }

    @Test
    void shrinksMediumAndUntouchedOversizedBucketsToBaseCapacity() throws Exception {
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        for (int i = 0; i < 8_000; i++) {
            queue.enqueueUnchecked(14, i);
        }
        for (int i = 0; i < 70_000; i++) {
            queue.enqueueUnchecked(15, i);
        }

        Field bucketsField = IntBucketQueue.class.getDeclaredField("buckets");
        bucketsField.setAccessible(true);
        int[][] buckets = (int[][]) bucketsField.get(queue);
        assertTrue(buckets[14].length >= 8_192);
        assertTrue(buckets[15].length >= 65_536);

        // 后续 8 轮不再 touch level 14 / 15，仍须自动回缩到 baseCapacity。
        for (int cycle = 0; cycle < 8; cycle++) {
            queue.clear();
            queue.enqueueUnchecked(3, cycle);
        }
        queue.clear();
        assertEquals(256, buckets[14].length);
        assertEquals(256, buckets[15].length);
    }

    @Test
    void shrinksBasedOnLivePeakDepthRatherThanCumulativeEnqueues() throws Exception {
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        for (int i = 0; i < 70_000; i++) {
            queue.enqueueUnchecked(15, i);
        }

        Field bucketsField = IntBucketQueue.class.getDeclaredField("buckets");
        bucketsField.setAccessible(true);
        int[][] buckets = (int[][]) bucketsField.get(queue);
        assertTrue(buckets[15].length >= 65_536);

        for (int cycle = 0; cycle < 8; cycle++) {
            queue.clear();
            for (int i = 0; i < 5_000; i++) {
                queue.enqueueUnchecked(15, i);
                assertEquals(i, queue.poll());
            }
        }
        queue.clear();
        assertEquals(256, buckets[15].length);
    }
}
