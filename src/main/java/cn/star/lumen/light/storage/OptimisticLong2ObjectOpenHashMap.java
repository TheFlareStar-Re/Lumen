package cn.star.lumen.light.storage;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.concurrent.locks.StampedLock;

/**
 * Long2ObjectOpenHashMap variant supporting bounded optimistic reads under a StampedLock.
 * Guards against torn array/mask/n reads during concurrent rehash or shiftKeys.
 */
public final class OptimisticLong2ObjectOpenHashMap<V> extends Long2ObjectOpenHashMap<V> {
    public static final Object RETRY = new Object();

    public OptimisticLong2ObjectOpenHashMap(Long2ObjectMap<V> source) {
        super(source);
    }

    public Object getOptimistic(long key, StampedLock lock, long stamp) {
        long[] keys = this.key;
        V[] values = this.value;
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
