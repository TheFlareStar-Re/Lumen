package cn.star.lumen.light.region;

import java.util.ArrayDeque;
import java.util.Iterator;

public final class RegionLightDataPool {
    private final int maxEntries;
    private final ArrayDeque<PooledEntry> entries = new ArrayDeque<>();
    private final ArrayDeque<PooledFlags> spareMaterialFlags = new ArrayDeque<>();

    public RegionLightDataPool(int maxEntries) {
        this.maxEntries = Math.max(0, maxEntries);
    }

    public synchronized RegionLightData borrowOrNull(RegionBounds bounds) {
        return borrowOrNull(bounds, true);
    }

    public synchronized RegionLightData borrowOrNull(RegionBounds bounds, boolean requireMaterialFlags) {
        int requiredVolume = bounds.volume();
        PooledEntry fallback = null;
        // LIFO 复用最近释放的热条目，避免低频请求轮询刷新整池时间戳导致冷条目永不过期。
        Iterator<PooledEntry> iterator = entries.descendingIterator();
        while (iterator.hasNext()) {
            PooledEntry entry = iterator.next();
            if (entry.data.bounds.volume() == requiredVolume) {
                if ((entry.data.materialFlags != null) == requireMaterialFlags) {
                    iterator.remove();
                    return new RegionLightData(bounds, entry.data, requireMaterialFlags);
                }
                if (fallback == null) {
                    fallback = entry;
                }
            }
        }
        if (fallback != null) {
            entries.removeLastOccurrence(fallback);
            if (!requireMaterialFlags && fallback.data.materialFlags != null) {
                // 5 数组退化为 4 数组时暂存 materialFlags，避免跨模式复用丢弃大数组。
                if (maxEntries > 0) {
                    while (spareMaterialFlags.size() >= maxEntries) {
                        spareMaterialFlags.pollFirst();
                    }
                    spareMaterialFlags.addLast(new PooledFlags(fallback.data.materialFlags, System.nanoTime()));
                }
                return new RegionLightData(bounds, fallback.data, false);
            }
            if (requireMaterialFlags && fallback.data.materialFlags == null) {
                byte[] spare = pollSpareFlags(requiredVolume);
                return new RegionLightData(bounds, fallback.data, true, spare);
            }
            return new RegionLightData(bounds, fallback.data, requireMaterialFlags);
        }
        return null;
    }

    private byte[] pollSpareFlags(int requiredVolume) {
        Iterator<PooledFlags> iterator = spareMaterialFlags.descendingIterator();
        while (iterator.hasNext()) {
            PooledFlags entry = iterator.next();
            if (entry.flags.length == requiredVolume) {
                iterator.remove();
                return entry.flags;
            }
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
        if (maxIdleNanos <= 0L) {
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
        Iterator<PooledFlags> flagsIterator = spareMaterialFlags.iterator();
        while (flagsIterator.hasNext() && spareMaterialFlags.size() > keep) {
            PooledFlags entry = flagsIterator.next();
            if (nowNanos - entry.releasedNanos >= maxIdleNanos) {
                flagsIterator.remove();
            }
        }
        return evicted;
    }

    public synchronized void clear() {
        entries.clear();
        spareMaterialFlags.clear();
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized int spareFlagsSize() {
        return spareMaterialFlags.size();
    }

    private record PooledEntry(RegionLightData data, long releasedNanos) {
    }

    private record PooledFlags(byte[] flags, long releasedNanos) {
    }
}
