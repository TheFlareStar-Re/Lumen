package cn.star.lumen.light.region;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.lang.ref.WeakReference;
import java.util.Map;

public final class RuntimeRegionState {
    private final RegionLightData data;
    private volatile boolean initialized;
    private volatile boolean unloaded;
    // 缓存只校验来源身份，不能延长已卸载区块的生命周期。
    private volatile WeakReference<Object> sourceIdentity;
    private final Long2ObjectOpenHashMap<WeakReference<Object>> sources = new Long2ObjectOpenHashMap<>(16);
    private WeakReference<Object>[] sourceArray;
    private long epoch;
    private volatile long lastAccessNanos;
    private final java.util.concurrent.atomic.AtomicInteger references = new java.util.concurrent.atomic.AtomicInteger();

    public void retain() {
        references.incrementAndGet();
    }

    public void release() {
        if (references.decrementAndGet() < 0) {
            throw new IllegalStateException("Unbalanced runtime region release");
        }
    }

    public boolean inUse() {
        return references.get() != 0;
    }

    public RuntimeRegionState(RegionLightData data) {
        this.data = data;
        touch();
    }

    public RegionLightData data() {
        return data;
    }

    public boolean initialized() {
        return initialized;
    }

    public boolean initializedFor(Object sourceIdentity) {
        WeakReference<Object> identity = this.sourceIdentity;
        return initialized && sourceIdentity != null && identity != null && identity.refersTo(sourceIdentity);
    }

    public synchronized void markInitialized(Object sourceIdentity) {
        this.sourceIdentity = new WeakReference<>(sourceIdentity);
        initialized = true;
        touch();
    }

    public synchronized boolean initializedForSources(Map<Long, ?> sources) {
        if (!initialized || this.sources.size() != sources.size()) {
            return false;
        }
        for (Map.Entry<Long, ?> entry : sources.entrySet()) {
            WeakReference<Object> reference = this.sources.get(entry.getKey().longValue());
            if (entry.getValue() == null || reference == null || !reference.refersTo(entry.getValue())) {
                return false;
            }
        }
        return true;
    }

    public synchronized void markSources(Map<Long, ?> sources) {
        if (this.sources.size() == sources.size()) {
            boolean identical = true;
            for (Map.Entry<Long, ?> entry : sources.entrySet()) {
                WeakReference<Object> existing = this.sources.get(entry.getKey().longValue());
                Object value = entry.getValue();
                if (existing == null || value == null || !existing.refersTo(value)) {
                    identical = false;
                    break;
                }
            }
            if (identical) {
                return;
            }
        }
        this.sources.clear();
        for (Map.Entry<Long, ?> entry : sources.entrySet()) {
            this.sources.put(entry.getKey().longValue(), new WeakReference<>(entry.getValue()));
        }
    }

    public synchronized boolean initializedForSources(Object[] sources) {
        if (!initialized || sources == null || this.sourceArray == null || this.sourceArray.length != sources.length) {
            return false;
        }
        for (int i = 0; i < sources.length; i++) {
            Object value = sources[i];
            WeakReference<Object> reference = this.sourceArray[i];
            if (value == null || reference == null || !reference.refersTo(value)) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    public synchronized void markSources(Object[] sources) {
        if (sources == null) {
            this.sourceArray = null;
            return;
        }
        WeakReference<Object>[] existing = this.sourceArray;
        if (existing != null && existing.length == sources.length) {
            boolean identical = true;
            for (int i = 0; i < sources.length; i++) {
                Object value = sources[i];
                WeakReference<Object> ref = existing[i];
                if (value == null || ref == null || !ref.refersTo(value)) {
                    identical = false;
                    break;
                }
            }
            if (identical) {
                return;
            }
        }
        WeakReference<Object>[] next = new WeakReference[sources.length];
        for (int i = 0; i < sources.length; i++) {
            next[i] = new WeakReference<>(sources[i]);
        }
        this.sourceArray = next;
    }

    public synchronized long epoch() {
        return epoch;
    }

    public synchronized boolean complete(long expectedEpoch, Object identity, Map<Long, ?> sources) {
        if (unloaded || epoch != expectedEpoch) {
            return false;
        }
        markInitialized(identity);
        markSources(sources);
        return true;
    }

    public synchronized boolean complete(long expectedEpoch, Object identity, Object[] sources) {
        if (unloaded || epoch != expectedEpoch) {
            return false;
        }
        markInitialized(identity);
        markSources(sources);
        return true;
    }

    public synchronized void invalidate() {
        epoch++;
        initialized = false;
        sources.clear();
        sourceArray = null;
        sourceIdentity = null;
    }

    public synchronized void unload() {
        unloaded = true;
        invalidate();
    }

    public boolean unloaded() {
        return unloaded;
    }

    public void touch() {
        lastAccessNanos = System.nanoTime();
    }

    public long lastAccessNanos() {
        return lastAccessNanos;
    }
}
