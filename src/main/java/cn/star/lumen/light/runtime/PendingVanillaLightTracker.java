package cn.star.lumen.light.runtime;

import cn.star.lumen.light.region.RegionBounds;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import net.minecraft.world.level.ChunkPos;

public final class PendingVanillaLightTracker {
    private final Object lock = new Object();
    private final Long2IntOpenHashMap pendingByChunk = new Long2IntOpenHashMap(64);
    private volatile int totalPending;
    private volatile long writeEpoch;

    public long onTaskQueued(long chunkKey) {
        synchronized (this.lock) {
            this.pendingByChunk.addTo(chunkKey, 1);
            this.totalPending++;
            this.writeEpoch++;
            return chunkKey;
        }
    }

    public void onTaskCompleted(long chunkKey) {
        synchronized (this.lock) {
            decrementLocked(chunkKey);
        }
    }

    public void onTasksCompleted(LongArrayFIFOQueue chunkKeys, int count) {
        if (count <= 0) {
            return;
        }
        synchronized (this.lock) {
            int remaining = Math.min(count, chunkKeys.size());
            for (int i = 0; i < remaining; i++) {
                decrementLocked(chunkKeys.dequeueLong());
            }
        }
    }

    public long writeEpoch() {
        return this.writeEpoch;
    }

    public boolean hasPendingChunk(long chunkKey) {
        if (this.totalPending == 0) {
            return false;
        }
        synchronized (this.lock) {
            return this.totalPending > 0 && this.pendingByChunk.get(chunkKey) > 0;
        }
    }

    public boolean hasPendingInBounds(RegionBounds bounds) {
        if (this.totalPending == 0) {
            return false;
        }
        int minChunkX = bounds.minBlockX() >> 4;
        int maxChunkX = (bounds.maxBlockXExclusive() - 1) >> 4;
        int minChunkZ = bounds.minBlockZ() >> 4;
        int maxChunkZ = (bounds.maxBlockZExclusive() - 1) >> 4;
        synchronized (this.lock) {
            if (this.totalPending == 0) {
                return false;
            }
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
                    if (this.pendingByChunk.get(ChunkPos.asLong(chunkX, chunkZ)) > 0) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    public void clear() {
        synchronized (this.lock) {
            this.pendingByChunk.clear();
            this.totalPending = 0;
            this.writeEpoch++;
        }
    }

    private void decrementLocked(long chunkKey) {
        int current = this.pendingByChunk.get(chunkKey);
        if (current <= 1) {
            if (current > 0) {
                this.pendingByChunk.remove(chunkKey);
            }
        } else {
            this.pendingByChunk.put(chunkKey, current - 1);
        }
        if (this.pendingByChunk.isEmpty()) {
            this.totalPending = 0;
        } else if (this.totalPending > 0) {
            this.totalPending--;
        }
    }
}
