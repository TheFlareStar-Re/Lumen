package cn.star.lumen.light.runtime;

import cn.star.lumen.config.LumenConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PublishCoalesceControllerTest {
    @Test
    void coalescesSmallBatchesFlushesEarlyAtThresholdAndDrainsOnClose() {
        PublishCoalesceController controller = new PublishCoalesceController();
        long coalesceNanos = 5_000_000L;
        int threshold = 32;

        long firstToken = controller.onTasksQueued(1, coalesceNanos, threshold);
        assertTrue(firstToken > 0L);
        assertEquals(PublishCoalesceController.ACTION_NONE, controller.onTasksQueued(2, coalesceNanos, threshold));
        assertEquals(PublishCoalesceController.ACTION_NONE, controller.onTasksQueued(31, coalesceNanos, threshold));

        // 达到早触发阈值后立即派发，并使旧的延迟定时器令牌失效。
        assertEquals(PublishCoalesceController.ACTION_IMMEDIATE, controller.onTasksQueued(32, coalesceNanos, threshold));
        assertFalse(controller.tryFireDelayed(firstToken));
        assertEquals(PublishCoalesceController.ACTION_NONE, controller.onTasksQueued(40, coalesceNanos, threshold));

        assertEquals(PublishCoalesceController.ACTION_NONE, controller.onDrainFinished(0, coalesceNanos, threshold));

        long secondToken = controller.onTasksQueued(3, coalesceNanos, threshold);
        assertTrue(secondToken > firstToken);
        assertTrue(controller.tryFireDelayed(secondToken));
        assertFalse(controller.tryFireDelayed(secondToken));

        long thirdToken = controller.onDrainFinished(5, coalesceNanos, threshold);
        assertTrue(thirdToken > secondToken);
        assertEquals(PublishCoalesceController.ACTION_IMMEDIATE, controller.onClose(5));
        assertFalse(controller.tryFireDelayed(thirdToken));
        assertEquals(PublishCoalesceController.ACTION_NONE, controller.onDrainFinished(0, coalesceNanos, threshold));

        assertEquals(PublishCoalesceController.ACTION_IMMEDIATE, controller.onTasksQueued(1, coalesceNanos, threshold));
    }

    @Test
    void zeroCoalesceWindowDispatchesImmediately() {
        PublishCoalesceController controller = new PublishCoalesceController();
        assertEquals(PublishCoalesceController.ACTION_IMMEDIATE, controller.onTasksQueued(1, 0L, 32));
        assertEquals(PublishCoalesceController.ACTION_IMMEDIATE, controller.onDrainFinished(4, 0L, 32));
        assertEquals(PublishCoalesceController.ACTION_NONE, controller.onDrainFinished(0, 0L, 32));
    }

    @Test
    void lumenConfigSupportsPublishAndIncrementalSwapSystemOverrides() {
        long savedCoalesce = LumenConfig.publishCoalesceNanos;
        int savedThreshold = LumenConfig.publishFlushThreshold;
        boolean savedIncremental = LumenConfig.incrementalSectionSwap;
        try {
            assertEquals(5_000_000L, savedCoalesce);
            assertEquals(32, savedThreshold);
            assertTrue(savedIncremental);

            System.setProperty("lumen.publish.coalesceNanos", "7500000");
            System.setProperty("lumen.publish.flushThreshold", "48");
            System.setProperty("lumen.incrementalSectionSwap", "false");
            LumenConfig.applySystemOverrides();

            assertEquals(7_500_000L, LumenConfig.publishCoalesceNanos);
            assertEquals(48, LumenConfig.publishFlushThreshold);
            assertFalse(LumenConfig.incrementalSectionSwap);
        } finally {
            System.clearProperty("lumen.publish.coalesceNanos");
            System.clearProperty("lumen.publish.flushThreshold");
            System.clearProperty("lumen.incrementalSectionSwap");
            LumenConfig.publishCoalesceNanos = savedCoalesce;
            LumenConfig.publishFlushThreshold = savedThreshold;
            LumenConfig.incrementalSectionSwap = savedIncremental;
        }
    }
}
