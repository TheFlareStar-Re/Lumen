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
        return borrowOrNull(bounds, true);
    }

    public synchronized RegionLightData borrowOrNull(RegionBounds bounds, boolean requireMaterialFlags) {
        int requiredVolume = bounds.volume();
        PooledEntry fallback = null;
        for (PooledEntry entry : entries) {
            if (entry.data.bounds.volume() == requiredVolume) {
                if ((entry.data.materialFlags != null) == requireMaterialFlags) {
                    entries.remove(entry);
                    return new RegionLightData(bounds, entry.data, requireMaterialFlags);
                }
                if (fallback == null) {
                    fallback = entry;
                }
            }
        }
        if (fallback != null) {
            entries.remove(fallback);
            return new RegionLightData(bounds, fallback.data, requireMaterialFlags);
        }
        return null;
    }

    public RegionLightData acquire(RegionBounds bounds) {
        return acquire(bounds, true);
    }

    public RegionLightData acquire(RegionBounds bounds, boolean requireMaterialFlags) {
        RegionLightData borrowed = borrowOrNull(bounds, requireMaterialFlags);
        return borrowed != null ? borrowed : new RegionLightData(bounds, requireMaterialFlags);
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
        return evictIdle(nowNanos, maxIdleNanos, 0);
    }

    public synchronized int evictIdle(long nowNanos, long maxIdleNanos, int minRetained) {
        if (maxIdleNanos <= 0L || entries.size() <= Math.max(0, minRetained)) {
            return 0;
        }
        int keep = Math.max(0, minRetained);
        int evicted = 0;
        Iterator<PooledEntry> iterator = entries.iterator();
        while (iterator.hasNext() && entries.size() > keep) {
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
