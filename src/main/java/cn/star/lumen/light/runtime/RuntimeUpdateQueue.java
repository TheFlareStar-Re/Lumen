package cn.star.lumen.light.runtime;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class RuntimeUpdateQueue {
    private static final int INITIAL_REGION_CAPACITY = 16;

    private final Object mapLock = new Object();
    private final Long2ObjectOpenHashMap<PendingRegion> pendingByRegion = new Long2ObjectOpenHashMap<>(64);
    private volatile boolean mapEmpty = true;
    private final AtomicInteger pendingCount = new AtomicInteger();
    private final int maxPendingRecords;
    private final int fullRelightChangeThreshold;

    public RuntimeUpdateQueue(int maxPendingRecords, int fullRelightChangeThreshold) {
        this.maxPendingRecords = Math.max(1, maxPendingRecords);
        this.fullRelightChangeThreshold = Math.max(1, fullRelightChangeThreshold);
    }

    public boolean enqueue(long regionKey, int x, int y, int z, BlockState oldState, BlockState newState) {
        if (!reserveOne()) {
            return false;
        }
        while (true) {
            PendingRegion pending = acquirePending(regionKey);
            synchronized (pending) {
                if (pending.drained) {
                    continue;
                }
                pending.enqueueLocked(x, y, z, oldState, newState, fullRelightChangeThreshold);
                return true;
            }
        }
    }

    public int enqueueAll(long regionKey, Collection<BlockChangeRecord> records) {
        if (records == null || records.isEmpty()) {
            return 0;
        }
        int valid = 0;
        for (BlockChangeRecord record : records) {
            if (record != null) {
                valid++;
            }
        }
        if (valid == 0) {
            return 0;
        }
        int allowed = reserveUpTo(valid);
        if (allowed <= 0) {
            return 0;
        }
        while (true) {
            PendingRegion pending = acquirePending(regionKey);
            synchronized (pending) {
                if (pending.drained) {
                    continue;
                }
                int written = 0;
                for (BlockChangeRecord record : records) {
                    if (record == null) {
                        continue;
                    }
                    pending.enqueueLocked(record.x(), record.y(), record.z(),
                            record.oldState(), record.newState(), fullRelightChangeThreshold);
                    if (++written >= allowed) {
                        break;
                    }
                }
                return allowed;
            }
        }
    }

    public void enqueueFullRelight(long regionKey, long originalChangeCount) {
        while (true) {
            PendingRegion pending = acquirePending(regionKey);
            synchronized (pending) {
                if (pending.drained) {
                    continue;
                }
                int added = pending.enqueueFullRelightLocked(originalChangeCount);
                if (added != 0) {
                    pendingCount.addAndGet(added);
                }
                return;
            }
        }
    }

    public boolean hasFullRelight(long regionKey) {
        PendingRegion pending;
        synchronized (mapLock) {
            pending = pendingByRegion.get(regionKey);
        }
        return pending != null && pending.hasFullRelight();
    }

    public int drainTo(Map<Long, RuntimeRegionBatch> drained) {
        if (mapEmpty) {
            return 0;
        }
        long[] keys;
        PendingRegion[] regions;
        int regionCount;
        synchronized (mapLock) {
            regionCount = pendingByRegion.size();
            if (regionCount == 0) {
                mapEmpty = true;
                return 0;
            }
            keys = new long[regionCount];
            regions = new PendingRegion[regionCount];
            int idx = 0;
            for (Long2ObjectMap.Entry<PendingRegion> entry : pendingByRegion.long2ObjectEntrySet()) {
                keys[idx] = entry.getLongKey();
                regions[idx] = entry.getValue();
                idx++;
            }
            pendingByRegion.clear();
            mapEmpty = true;
        }

        int count = 0;
        for (int i = 0; i < regionCount; i++) {
            PendingRegion pending = regions[i];
            DrainedRegion drainedRegion;
            synchronized (pending) {
                drainedRegion = pending.drainLocked();
            }
            RuntimeRegionBatch batch = drainedRegion.batch();
            if (batch.isEmpty()) {
                continue;
            }
            count += drainedRegion.reservations();
            drained.merge(keys[i], batch, RuntimeUpdateQueue::mergeBatches);
        }
        if (count != 0) {
            pendingCount.addAndGet(-count);
        }
        return count;
    }

    public boolean isEmpty() {
        return pendingCount.get() <= 0 || mapEmpty;
    }

    public boolean hasCapacity() {
        return pendingCount.get() < maxPendingRecords;
    }

    public void clear() {
        PendingRegion[] removed;
        synchronized (mapLock) {
            int size = pendingByRegion.size();
            if (size == 0) {
                mapEmpty = true;
                pendingCount.set(0);
                return;
            }
            removed = pendingByRegion.values().toArray(new PendingRegion[0]);
            pendingByRegion.clear();
            mapEmpty = true;
            pendingCount.set(0);
        }
        for (PendingRegion pending : removed) {
            synchronized (pending) {
                pending.drainLocked();
            }
        }
    }

    // 仅持有 mapLock，不在此锁内获取 PendingRegion 锁，保证锁顺序单一无死锁。
    private PendingRegion acquirePending(long regionKey) {
        synchronized (mapLock) {
            PendingRegion pending = pendingByRegion.get(regionKey);
            if (pending == null) {
                pending = new PendingRegion();
                pendingByRegion.put(regionKey, pending);
                mapEmpty = false;
            }
            return pending;
        }
    }

    private boolean reserveOne() {
        while (true) {
            int current = pendingCount.get();
            if (current >= maxPendingRecords) {
                return false;
            }
            if (pendingCount.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private int reserveUpTo(int wanted) {
        while (true) {
            int current = pendingCount.get();
            int available = maxPendingRecords - current;
            if (available <= 0) {
                return 0;
            }
            int grant = Math.min(wanted, available);
            if (pendingCount.compareAndSet(current, current + grant)) {
                return grant;
            }
        }
    }

    private static RuntimeRegionBatch mergeBatches(RuntimeRegionBatch first, RuntimeRegionBatch second) {
        if (first.fullRelight() || second.fullRelight()) {
            return RuntimeRegionBatch.fullRelight(first.originalChangeCount() + second.originalChangeCount());
        }
        ArrayList<BlockChangeRecord> merged = new ArrayList<>(first.queuedChangeCount() + second.queuedChangeCount());
        merged.addAll(first.changes());
        merged.addAll(second.changes());
        return new RuntimeRegionBatch(merged, false, first.originalChangeCount() + second.originalChangeCount());
    }

    private record DrainedRegion(RuntimeRegionBatch batch, int reservations) {
    }

    private static final class PendingRegion {
        private final Long2IntOpenHashMap keyToIndex = new Long2IntOpenHashMap(INITIAL_REGION_CAPACITY);
        private int[] xs = new int[INITIAL_REGION_CAPACITY];
        private int[] ys = new int[INITIAL_REGION_CAPACITY];
        private int[] zs = new int[INITIAL_REGION_CAPACITY];
        private BlockState[] oldStates = new BlockState[INITIAL_REGION_CAPACITY];
        private BlockState[] newStates = new BlockState[INITIAL_REGION_CAPACITY];
        private int size;
        private boolean drained;
        private volatile boolean fullRelight;
        private long originalChangeCount;
        private int reservations;

        private PendingRegion() {
            keyToIndex.defaultReturnValue(-1);
        }

        private void enqueueLocked(int x, int y, int z, BlockState oldState, BlockState newState, int threshold) {
            originalChangeCount++;
            reservations++;
            if (fullRelight) {
                return;
            }
            long key = blockKey(x, y, z);
            int idx = keyToIndex.get(key);
            if (idx >= 0) {
                oldStates[idx] = oldState;
                newStates[idx] = newState;
                return;
            }
            if (size >= threshold) {
                promoteToFullRelight();
                return;
            }
            if (size == xs.length) {
                growArrays();
            }
            int slot = size++;
            xs[slot] = x;
            ys[slot] = y;
            zs[slot] = z;
            oldStates[slot] = oldState;
            newStates[slot] = newState;
            keyToIndex.put(key, slot);
            if (size >= threshold) {
                promoteToFullRelight();
            }
        }

        private int enqueueFullRelightLocked(long changes) {
            long count = Math.max(1L, changes);
            originalChangeCount += count;
            boolean wasFullRelight = fullRelight;
            int previousReservations = reservations;
            promoteToFullRelight();
            int queued = wasFullRelight || previousReservations > 0 ? 0 : 1;
            reservations += queued;
            return queued;
        }

        private void promoteToFullRelight() {
            fullRelight = true;
            clearStoredChanges();
        }

        private void clearStoredChanges() {
            if (size > 0) {
                Arrays.fill(oldStates, 0, size, null);
                Arrays.fill(newStates, 0, size, null);
                size = 0;
            }
            if (!keyToIndex.isEmpty()) {
                keyToIndex.clear();
            }
        }

        private void growArrays() {
            int nextCap = xs.length << 1;
            xs = Arrays.copyOf(xs, nextCap);
            ys = Arrays.copyOf(ys, nextCap);
            zs = Arrays.copyOf(zs, nextCap);
            oldStates = Arrays.copyOf(oldStates, nextCap);
            newStates = Arrays.copyOf(newStates, nextCap);
        }

        private boolean hasFullRelight() {
            return fullRelight;
        }

        private DrainedRegion drainLocked() {
            drained = true;
            int drainedReservations = reservations;
            reservations = 0;
            if (fullRelight) {
                RuntimeRegionBatch batch = RuntimeRegionBatch.fullRelight(originalChangeCount);
                fullRelight = false;
                originalChangeCount = 0L;
                clearStoredChanges();
                return new DrainedRegion(batch, drainedReservations);
            }
            if (size == 0) {
                originalChangeCount = 0L;
                return new DrainedRegion(RuntimeRegionBatch.incremental(java.util.List.of()), drainedReservations);
            }
            ArrayList<BlockChangeRecord> list = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                list.add(new BlockChangeRecord(xs[i], ys[i], zs[i], oldStates[i], newStates[i]));
            }
            clearStoredChanges();
            long drainedOriginalChangeCount = originalChangeCount;
            originalChangeCount = 0L;
            return new DrainedRegion(new RuntimeRegionBatch(list, false, drainedOriginalChangeCount), drainedReservations);
        }

        private static long blockKey(int x, int y, int z) {
            return (((long) x & 0x3ffffffL) << 38) | (((long) z & 0x3ffffffL) << 12) | (y & 0xfffL);
        }
    }
}
