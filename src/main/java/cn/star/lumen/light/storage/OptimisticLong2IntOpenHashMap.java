package cn.star.lumen.light.storage;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import java.util.concurrent.locks.StampedLock;

/**
 * Long2IntOpenHashMap variant supporting bounded optimistic reads under a StampedLock.
 */
public final class OptimisticLong2IntOpenHashMap extends Long2IntOpenHashMap {
    public static final long RETRY = Long.MIN_VALUE;

    public OptimisticLong2IntOpenHashMap(Long2IntMap source) {
        super(source);
        // fastutil 的拷贝构造不会保留 defaultReturnValue，必须显式同步。
        this.defaultReturnValue(source.defaultReturnValue());
    }

    public long getOptimistic(long key, StampedLock lock, long stamp) {
        long[] keys = this.key;
        int[] values = this.value;
        if (keys == null || values == null || keys.length != values.length) {
            return RETRY;
        }
        int tableSize = keys.length - 1;
        if (tableSize <= 0 || (tableSize & (tableSize - 1)) != 0) {
            return RETRY;
        }
        if (key == 0L) {
            return this.containsNullKey ? values[tableSize] : this.defRetValue;
        }
        int mask = tableSize - 1;
        int pos = (int) HashCommon.mix(key) & mask;
        long current = keys[pos];
        if (current == 0L) {
            return this.defRetValue;
        }
        if (current == key) {
            return values[pos];
        }
        for (int probes = 1; probes < tableSize; probes++) {
            pos = (pos + 1) & mask;
            current = keys[pos];
            if (current == 0L) {
                return this.defRetValue;
            }
            if (current == key) {
                return values[pos];
            }
            if ((probes & 15) == 0 && !lock.validate(stamp)) {
                return RETRY;
            }
        }
        return RETRY;
    }

    public boolean maybeTrim() {
        if (this.n > 4096 && this.size < (this.n >>> 3)) {
            return this.trim(Math.max(1024, this.size << 1));
        }
        return false;
    }
}
