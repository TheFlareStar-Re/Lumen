package cn.star.lumen.light.region;

import java.util.ArrayDeque;
import java.util.Iterator;

public final class RegionLightDataPool {
    private final int maxEntries;
    private final ArrayDeque<PooledEntry> entries = new ArrayDeque<>();

    public RegionLightDataPool(int maxEntries) {
        this.maxEntries = Math.max(0, maxEntries);
    }

    public synchronized RegionLightData borrowOrNull(RegionBounds bounds) {
        int requiredVolume = bounds.volume();
        Iterator<PooledEntry> iterator = entries.iterator();
        while (iterator.hasNext()) {
            PooledEntry entry = iterator.next();
            if (entry.data.bounds.volume() == requiredVolume) {
                iterator.remove();
                return new RegionLightData(bounds, entry.data);
            }
        }
        return null;
    }

    public RegionLightData acquire(RegionBounds bounds) {
        RegionLightData borrowed = borrowOrNull(bounds);
        return borrowed != null ? borrowed : new RegionLightData(bounds);
    }

    public synchronized void release(RegionLightData data) {
        if (data == null || maxEntries <= 0) {
            return;
        }
        while (entries.size() >= maxEntries) {
            entries.pollFirst();
        }
        entries.addLast(new PooledEntry(data, System.nanoTime()));
    }

    public synchronized int evictIdle(long nowNanos, long maxIdleNanos) {
        if (maxIdleNanos <= 0L) {
            return 0;
        }
        int evicted = 0;
        Iterator<PooledEntry> iterator = entries.iterator();
        while (iterator.hasNext()) {
            PooledEntry entry = iterator.next();
            if (nowNanos - entry.releasedNanos >= maxIdleNanos) {
                iterator.remove();
                evicted++;
            }
        }
        return evicted;
    }

    public synchronized void clear() {
        entries.clear();
    }

    public synchronized int size() {
        return entries.size();
    }

    private record PooledEntry(RegionLightData data, long releasedNanos) {
    }
}
