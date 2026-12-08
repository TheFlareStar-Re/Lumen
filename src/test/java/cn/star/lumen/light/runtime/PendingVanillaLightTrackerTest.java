package cn.star.lumen.light.runtime;

import cn.star.lumen.light.region.RegionBounds;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PendingVanillaLightTrackerTest {
    @Test
    void tracksPerChunkCountsAndIsolatesBounds() {
        PendingVanillaLightTracker tracker = new PendingVanillaLightTracker();
        RegionBounds target = new RegionBounds(0, 0, 1, 1, 48, 48,
                0, 16, 0, 1, 16, 2304, 36864);

        assertFalse(tracker.hasPendingInBounds(target));
        long initialEpoch = tracker.writeEpoch();

        // 边界外区块（如远处新加载区块的 initializeLight）不得阻塞目标 3x3 region
        long outsideChunk = ChunkPos.asLong(2, 0);
        tracker.onTaskQueued(outsideChunk);
        assertFalse(tracker.hasPendingInBounds(target));
        assertNotEquals(initialEpoch, tracker.writeEpoch());

        // 目标 3x3 halo 内区块重复入队 2 次，必须两次都释放后才恢复为 false
        long haloChunk = ChunkPos.asLong(-1, 1);
        tracker.onTaskQueued(haloChunk);
        tracker.onTaskQueued(haloChunk);
        assertTrue(tracker.hasPendingInBounds(target));

        LongArrayFIFOQueue fifo = new LongArrayFIFOQueue(4);
        fifo.enqueue(outsideChunk);
        fifo.enqueue(haloChunk);
        tracker.onTasksCompleted(fifo, 2);
        assertTrue(tracker.hasPendingInBounds(target));

        fifo.enqueue(haloChunk);
        tracker.onTasksCompleted(fifo, 1);
        assertFalse(tracker.hasPendingInBounds(target));

        tracker.onTaskQueued(ChunkPos.asLong(0, 0));
        assertTrue(tracker.hasPendingInBounds(target));
        assertTrue(tracker.hasPendingChunk(ChunkPos.asLong(0, 0)));
        assertFalse(tracker.hasPendingChunk(ChunkPos.asLong(1, 0)));
        tracker.clear();
        assertFalse(tracker.hasPendingInBounds(target));
        assertFalse(tracker.hasPendingChunk(ChunkPos.asLong(0, 0)));
    }
}
