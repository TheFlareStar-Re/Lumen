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
    void doesNotShrinkWorkingSetAtOrBelowFloorCapacity() throws Exception {
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        for (int i = 0; i < 4_000; i++) {
            queue.enqueueUnchecked(15, i);
        }

        int[][] buckets = buckets(queue);
        assertEquals(4_096, buckets[15].length);
        int[] original = buckets[15];

        for (int cycle = 0; cycle < 128; cycle++) {
            queue.clear();
            queue.enqueueUnchecked(15, cycle);
        }
        queue.clear();
        assertSame(original, buckets[15]);
        assertEquals(4_096, buckets[15].length);
    }

    @Test
    void alternatingPeaksAndShortLowUsageRoundsDoNotReallocate() throws Exception {
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        for (int i = 0; i < 40_000; i++) {
            queue.enqueueUnchecked(15, i);
        }

        int[][] buckets = buckets(queue);
        assertEquals(65_536, buckets[15].length);
        int[] original = buckets[15];

        for (int wave = 0; wave < 4; wave++) {
            for (int cycle = 0; cycle < 63; cycle++) {
                queue.clear();
                queue.enqueueUnchecked(15, cycle);
                assertSame(original, buckets[15]);
            }
            queue.clear();
            for (int i = 0; i < 20_000; i++) {
                queue.enqueueUnchecked(15, i);
            }
            assertSame(original, buckets[15]);
        }
    }

    @Test
    void shrinksGraduallyByHalvingAndStopsAtFloorCapacity() throws Exception {
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        for (int i = 0; i < 40_000; i++) {
            queue.enqueueUnchecked(15, i);
        }

        int[][] buckets = buckets(queue);
        assertEquals(65_536, buckets[15].length);
        queue.clear();

        for (int expected : new int[]{32_768, 16_384, 8_192, 4_096}) {
            for (int cycle = 0; cycle < 63; cycle++) {
                queue.clear();
                queue.enqueueUnchecked(15, cycle);
            }
            queue.clear();
            assertEquals(expected, buckets[15].length);
        }

        int[] floorArray = buckets[15];
        for (int cycle = 0; cycle < 128; cycle++) {
            queue.clear();
            queue.enqueueUnchecked(15, cycle);
        }
        queue.clear();
        assertSame(floorArray, buckets[15]);
        assertEquals(4_096, buckets[15].length);
    }

    @Test
    void shrinksMediumAndUntouchedOversizedBucketsToFloorCapacity() throws Exception {
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        for (int i = 0; i < 8_000; i++) {
            queue.enqueueUnchecked(14, i);
        }
        for (int i = 0; i < 40_000; i++) {
            queue.enqueueUnchecked(15, i);
        }

        int[][] buckets = buckets(queue);
        assertEquals(8_192, buckets[14].length);
        assertEquals(65_536, buckets[15].length);

        for (int cycle = 0; cycle < 64; cycle++) {
            queue.clear();
            queue.enqueueUnchecked(3, cycle);
        }
        queue.clear();
        assertEquals(4_096, buckets[14].length);
        assertEquals(32_768, buckets[15].length);
    }

    @Test
    void shrinksBasedOnLivePeakDepthRatherThanCumulativeEnqueues() throws Exception {
        IntBucketQueue queue = new IntBucketQueue(16, 256, 2);
        for (int i = 0; i < 40_000; i++) {
            queue.enqueueUnchecked(15, i);
        }

        int[][] buckets = buckets(queue);
        assertEquals(65_536, buckets[15].length);

        for (int cycle = 0; cycle < 64; cycle++) {
            queue.clear();
            for (int i = 0; i < 5_000; i++) {
                queue.enqueueUnchecked(15, i);
                assertEquals(i, queue.poll());
            }
        }
        queue.clear();
        assertEquals(32_768, buckets[15].length);
    }

    private static int[][] buckets(IntBucketQueue queue) throws Exception {
        Field bucketsField = IntBucketQueue.class.getDeclaredField("buckets");
        bucketsField.setAccessible(true);
        return (int[][]) bucketsField.get(queue);
    }
}
