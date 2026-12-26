package cn.star.lumen.light.util;

import java.util.NoSuchElementException;

public final class IntBucketQueue {
    private static final int MIN_CAPACITY = 4;
    private static final int MAX_CAPACITY = 1 << 30;
    private static final int SHRINK_TRIGGER_CAPACITY = 8192;
    private static final int SHRINK_FLOOR_CAPACITY = 4096;
    private static final int SHRINK_STREAK_LIMIT = 64;
    private static final int[] EMPTY_BUCKET = new int[0];

    private final int[][] buckets;
    private final int[] heads;
    private final int[] tails;
    private final int[] masks;
    private final int[] shrinkStreaks;
    private final int[] roundPeaks;
    private final int[] windowPeaks;
    private final int baseCapacity;
    private final int activeStart;
    private final int shrinkFloorCapacity;
    private final int shrinkTriggerCapacity;

    private int nonEmptyMask;
    private int touchedMask;
    private int oversizedMask;

    public IntBucketQueue(int levels, int initialCapacity) {
        this(levels, initialCapacity, 0);
    }

    public IntBucketQueue(int levels, int initialCapacity, int minActiveLevel) {
        if (levels <= 0 || levels > Integer.SIZE) {
            throw new IllegalArgumentException("levels must be in range 1..32");
        }
        int activeStart = Math.max(0, Math.min(minActiveLevel, levels));
        int capacity = tableSizeFor(initialCapacity);
        this.baseCapacity = capacity;
        this.activeStart = activeStart;
        this.shrinkFloorCapacity = Math.max(capacity, SHRINK_FLOOR_CAPACITY);
        this.shrinkTriggerCapacity = Math.max(this.shrinkFloorCapacity << 1, SHRINK_TRIGGER_CAPACITY);
        this.buckets = new int[levels][];
        this.heads = new int[levels];
        this.tails = new int[levels];
        this.masks = new int[levels];
        this.shrinkStreaks = new int[levels];
        this.roundPeaks = new int[levels];
        this.windowPeaks = new int[levels];

        for (int i = 0; i < activeStart; i++) {
            buckets[i] = EMPTY_BUCKET;
            masks[i] = 0;
        }
        for (int i = activeStart; i < levels; i++) {
            buckets[i] = new int[capacity];
            masks[i] = capacity - 1;
        }
    }

    public void clear() {
        int mask = touchedMask | oversizedMask;
        while (mask != 0) {
            int level = Integer.numberOfTrailingZeros(mask);
            int bit = 1 << level;
            if ((oversizedMask & bit) != 0) {
                maybeShrinkBucket(level, roundPeaks[level]);
                roundPeaks[level] = 0;
            }
            heads[level] = 0;
            tails[level] = 0;
            mask &= mask - 1;
        }

        nonEmptyMask = 0;
        touchedMask = 0;
    }

    private void maybeShrinkBucket(int level, int usedPeak) {
        int currentLength = buckets[level].length;
        if (usedPeak <= (currentLength >>> 2)) {
            if (usedPeak > windowPeaks[level]) {
                windowPeaks[level] = usedPeak;
            }
            if (++shrinkStreaks[level] >= SHRINK_STREAK_LIMIT) {
                int bit = 1 << level;
                if (level < activeStart && windowPeaks[level] == 0 && currentLength <= shrinkTriggerCapacity) {
                    buckets[level] = EMPTY_BUCKET;
                    masks[level] = 0;
                    oversizedMask &= ~bit;
                } else {
                    int floor = (level < activeStart && windowPeaks[level] == 0) ? baseCapacity : shrinkFloorCapacity;
                    int needed = windowPeaks[level] <= 0
                            ? floor
                            : Math.max(floor, tableSizeFor(windowPeaks[level] << 1));
                    int halved = Math.max(floor, currentLength >>> 1);
                    int target = Math.max(needed, halved);
                    if (target < currentLength) {
                        buckets[level] = new int[target];
                        masks[level] = target - 1;
                        if (target < shrinkTriggerCapacity) {
                            oversizedMask &= ~bit;
                        }
                    }
                }
                shrinkStreaks[level] = 0;
                windowPeaks[level] = 0;
            }
        } else {
            shrinkStreaks[level] = 0;
            windowPeaks[level] = 0;
        }
    }

    public boolean isEmpty() {
        return nonEmptyMask == 0;
    }

    public void enqueue(int level, int value) {
        if (level < 0 || level >= buckets.length) {
            return;
        }
        enqueueUnchecked(level, value);
    }

    public void enqueueUnchecked(int level, int value) {
        int[] bucket = buckets[level];
        int head = heads[level];
        int tail = tails[level];
        int size = tail - head;

        if (size == bucket.length) {
            grow(level);
            bucket = buckets[level];
            tail = tails[level];
        }

        int m = masks[level];
        bucket[tail & m] = value;
        tails[level] = tail + 1;

        int bit = 1 << level;
        nonEmptyMask |= bit;
        touchedMask |= bit;
        if ((oversizedMask & bit) != 0) {
            int used = size + 1;
            if (used > roundPeaks[level]) {
                roundPeaks[level] = used;
            }
        }
    }

    public int dequeueLevel() {
        int mask = nonEmptyMask;
        return mask == 0 ? -1 : 31 - Integer.numberOfLeadingZeros(mask);
    }

    public int dequeue() {
        if (nonEmptyMask == 0) {
            throw new NoSuchElementException("IntBucketQueue is empty");
        }

        return pollUnchecked();
    }

    public int poll() {
        return nonEmptyMask == 0 ? -1 : pollUnchecked();
    }

    private int pollUnchecked() {
        int mask = nonEmptyMask;
        int level = 31 - Integer.numberOfLeadingZeros(mask);

        int[] heads = this.heads;
        int[] tails = this.tails;
        int head = heads[level];
        int tail = tails[level];
        int[] bucket = buckets[level];
        int m = masks[level];

        int value = bucket[head & m];
        head++;
        heads[level] = head;

        if (head == tail) {
            nonEmptyMask = mask & ~(1 << level);
        }

        return value;
    }

    private void grow(int level) {
        int[] old = buckets[level];
        int oldLength = old.length;
        if (oldLength == 0) {
            int[] next = new int[baseCapacity];
            buckets[level] = next;
            masks[level] = next.length - 1;
            heads[level] = 0;
            tails[level] = 0;
            return;
        }
        if (oldLength == MAX_CAPACITY) {
            throw new IllegalStateException("IntBucketQueue bucket capacity overflow");
        }

        int head = heads[level];
        int tail = tails[level];
        int size = tail - head;

        int[] next = new int[oldLength << 1];

        int start = head & masks[level];
        int first = Math.min(size, oldLength - start);
        System.arraycopy(old, start, next, 0, first);
        if (first < size) {
            System.arraycopy(old, 0, next, first, size - first);
        }

        buckets[level] = next;
        masks[level] = next.length - 1;
        heads[level] = 0;
        tails[level] = size;
        if (next.length >= shrinkTriggerCapacity) {
            oversizedMask |= 1 << level;
            shrinkStreaks[level] = 0;
            windowPeaks[level] = 0;
        }
    }

    private static int tableSizeFor(int capacity) {
        int value = Math.max(MIN_CAPACITY, capacity);
        if (value >= MAX_CAPACITY) {
            return MAX_CAPACITY;
        }

        return 1 << (Integer.SIZE - Integer.numberOfLeadingZeros(value - 1));
    }
}
