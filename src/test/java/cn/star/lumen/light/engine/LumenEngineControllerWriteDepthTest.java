package cn.star.lumen.light.engine;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LumenEngineControllerWriteDepthTest {
    @Test
    void worldgenWriteDepthSupportsNestingRepeatsAndUnderflowGuard() {
        LumenEngineController controller = new LumenEngineController();
        BlockPos pos = new BlockPos(0, 64, 0);
        try {
            assertTrue(controller.shouldHandleBlockChange(pos));

            // 多次额外 end 调用不得导致深度下溢为负数。
            controller.endWorldgenWrite();
            controller.endWorldgenWrite();
            assertTrue(controller.shouldHandleBlockChange(pos));

            // 嵌套 1 -> 2 -> 1 -> 0 后重复开启仍正常工作。
            controller.beginWorldgenWrite();
            assertFalse(controller.shouldHandleBlockChange(pos));
            controller.beginWorldgenWrite();
            assertFalse(controller.shouldHandleBlockChange(pos));
            controller.endWorldgenWrite();
            assertFalse(controller.shouldHandleBlockChange(pos));
            controller.endWorldgenWrite();
            assertTrue(controller.shouldHandleBlockChange(pos));

            for (int i = 0; i < 100; i++) {
                controller.beginWorldgenWrite();
                assertFalse(controller.shouldHandleBlockChange(pos));
                controller.endWorldgenWrite();
                assertTrue(controller.shouldHandleBlockChange(pos));
            }
        } finally {
            controller.shutdown();
        }
    }

    @Test
    void runtimeBulkScopeResetsCleanlyAcrossRepeatedAndNestedCycles() {
        LumenEngineController controller = new LumenEngineController();
        try {
            assertFalse(controller.endRuntimeBulkWrite());

            controller.beginRuntimeBulkWrite();
            controller.beginRuntimeBulkWrite();
            assertTrue(controller.endRuntimeBulkWrite());
            assertFalse(controller.endRuntimeBulkWrite());

            // 归零后重复调用 end 不得下溢，也不影响下一轮开启。
            assertFalse(controller.endRuntimeBulkWrite());
            controller.beginRuntimeBulkWrite();
            assertFalse(controller.endRuntimeBulkWrite());
        } finally {
            controller.shutdown();
        }
    }
}
