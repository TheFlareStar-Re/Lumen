package cn.star.lumen.light.runtime;

import cn.star.lumen.config.LumenConfig;
import cn.star.lumen.light.engine.LumenRelighter;
import cn.star.lumen.light.engine.PublishedSectionLookup;
import cn.star.lumen.light.region.OwnedRegionCache;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionOwnerTable;
import cn.star.lumen.light.region.RuntimeRegionState;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

public final class LumenRuntimeManager implements AutoCloseable {
    private static final int MAX_RUNTIME_REGION_SUBMITS_PER_TICK = Integer.getInteger("lumen.runtime.maxSubmitsPerTick", 0);
    private static final int MAX_RUNTIME_PENDING_RECORDS = Integer.getInteger("lumen.runtime.maxPendingRecords", 131_072);
    private static final int FULL_RELIGHT_CHANGE_THRESHOLD = Integer.getInteger("lumen.runtime.fullRelightChangeThreshold", 2048);
    private static final long PREPARE_BUDGET_NANOS = Math.max(1L, Long.getLong("lumen.runtime.prepareBudgetNanos", 2_000_000L));
    private static final int MAX_IN_FLIGHT_REGIONS = Math.max(1, runtimeWorkerCount() * 2);
    private static final long IDLE_EVICT_INTERVAL_NANOS = 1_000_000_000L;
    private static final int MAX_LIGHT_PROPAGATION_DISTANCE = 14;
    private static final int RUNTIME_REGION_CHUNKS = Math.max(1, Math.min(Integer.getInteger("lumen.runtimeRegionChunks", 1), 16));

    private final RuntimeUpdateQueue updateQueue = new RuntimeUpdateQueue(MAX_RUNTIME_PENDING_RECORDS, FULL_RELIGHT_CHANGE_THRESHOLD);
    private final RegionOwnerTable ownerTable = new RegionOwnerTable();
    private final OwnedRegionCache regionCache;
    private final LumenScheduler scheduler;
    private final boolean ownsScheduler;

    private final ConcurrentLinkedQueue<RuntimeCommit> commitQueue = new ConcurrentLinkedQueue<>();
    private final Set<Long> scheduledRegions = ConcurrentHashMap.newKeySet();
    private final AtomicLong ownerIds = new AtomicLong();
    private final HashMap<Long, RuntimeRegionBatch> drainedBatches = new HashMap<>();
    private final Map<Long, RuntimeRegionBatch> pendingBatchesByRegion = new java.util.LinkedHashMap<>();
    private final Object pendingBatchesLock = new Object();
    private final HashMap<Long, RuntimeRegionBatch> waitingForNeighbors = new HashMap<>();
    private long lastIdleEvictNanos = System.nanoTime();
    private volatile boolean closed;

    public LumenRuntimeManager() {
        this(new LumenScheduler(runtimeWorkerCount()), true, null);
    }

    public LumenRuntimeManager(LumenScheduler scheduler) {
        this(scheduler, false, null);
    }

    public LumenRuntimeManager(LumenScheduler scheduler, cn.star.lumen.light.region.RegionLightDataPool recyclePool) {
        this(scheduler, false, recyclePool);
    }

    private LumenRuntimeManager(LumenScheduler scheduler, boolean ownsScheduler,
                                cn.star.lumen.light.region.RegionLightDataPool recyclePool) {
        this.regionCache = new OwnedRegionCache(recyclePool);
        this.scheduler = scheduler;
        this.ownsScheduler = ownsScheduler;
    }

    public static LumenScheduler createScheduler() {
        return new LumenScheduler(runtimeWorkerCount());
    }

    public void invalidate(int x, int z) {
        for (long key : affectedRegionKeys(x >> 4, z >> 4, RUNTIME_REGION_CHUNKS)) {
            RuntimeRegionState state = regionCache.get(key);
            if (state != null) {
                state.invalidate();
                updateQueue.enqueueFullRelight(key, 1);
            }
        }
    }

    public void onChunkUnloaded(int chunkX, int chunkZ) {
        if (closed) return;
        regionCache.onChunkUnloaded(chunkX, chunkZ);
        // 先失效 epoch，再丢弃尚未交给发布器的提交；后台任务仍通过 epoch 拦截。
        synchronized (commitQueue) {
            commitQueue.removeIf(commit -> {
                if (commit.state().epoch() != commit.epoch()) {
                    commit.state().release();
                    return true;
                }
                return false;
            });
        }
    }

    public boolean enqueue(BlockChangeRecord record) {
        return record != null && enqueue(record.x(), record.y(), record.z(), record.oldState(), record.newState());
    }

    public boolean enqueue(int x, int y, int z, BlockState oldState, BlockState newState) {
        if (closed) {
            return false;
        }
        boolean accepted = true;
        int regionChunks = RUNTIME_REGION_CHUNKS;
        int minRegionX = Math.floorDiv((x - MAX_LIGHT_PROPAGATION_DISTANCE) >> 4, regionChunks) * regionChunks;
        int maxRegionX = Math.floorDiv((x + MAX_LIGHT_PROPAGATION_DISTANCE) >> 4, regionChunks) * regionChunks;
        int minRegionZ = Math.floorDiv((z - MAX_LIGHT_PROPAGATION_DISTANCE) >> 4, regionChunks) * regionChunks;
        int maxRegionZ = Math.floorDiv((z + MAX_LIGHT_PROPAGATION_DISTANCE) >> 4, regionChunks) * regionChunks;
        int regionSpanBlocks = regionChunks << 4;
        for (int rz = minRegionZ; rz <= maxRegionZ; rz += regionChunks) {
            int coreMinZ = rz << 4;
            int coreMaxZ = coreMinZ + regionSpanBlocks - 1;
            int dz = z < coreMinZ ? coreMinZ - z : (z > coreMaxZ ? z - coreMaxZ : 0);
            if (dz > MAX_LIGHT_PROPAGATION_DISTANCE) {
                continue;
            }
            for (int rx = minRegionX; rx <= maxRegionX; rx += regionChunks) {
                int coreMinX = rx << 4;
                int coreMaxX = coreMinX + regionSpanBlocks - 1;
                int dx = x < coreMinX ? coreMinX - x : (x > coreMaxX ? x - coreMaxX : 0);
                if (dx + dz <= MAX_LIGHT_PROPAGATION_DISTANCE) {
                    accepted &= enqueueRegion(RegionBounds.regionKey(rx, rz), x, y, z, oldState, newState);
                }
            }
        }
        return accepted;
    }

    static List<Long> affectedRegionKeysForBlock(int blockX, int blockZ, int regionChunks) {
        List<Long> keys = new ArrayList<>(9);
        int minRegionX = Math.floorDiv((blockX - MAX_LIGHT_PROPAGATION_DISTANCE) >> 4, regionChunks) * regionChunks;
        int maxRegionX = Math.floorDiv((blockX + MAX_LIGHT_PROPAGATION_DISTANCE) >> 4, regionChunks) * regionChunks;
        int minRegionZ = Math.floorDiv((blockZ - MAX_LIGHT_PROPAGATION_DISTANCE) >> 4, regionChunks) * regionChunks;
        int maxRegionZ = Math.floorDiv((blockZ + MAX_LIGHT_PROPAGATION_DISTANCE) >> 4, regionChunks) * regionChunks;
        int regionSpanBlocks = regionChunks << 4;
        for (int rz = minRegionZ; rz <= maxRegionZ; rz += regionChunks) {
            int coreMinZ = rz << 4;
            int coreMaxZ = coreMinZ + regionSpanBlocks - 1;
            int dz = blockZ < coreMinZ ? coreMinZ - blockZ : (blockZ > coreMaxZ ? blockZ - coreMaxZ : 0);
            if (dz > MAX_LIGHT_PROPAGATION_DISTANCE) {
                continue;
            }
            for (int rx = minRegionX; rx <= maxRegionX; rx += regionChunks) {
                int coreMinX = rx << 4;
                int coreMaxX = coreMinX + regionSpanBlocks - 1;
                int dx = blockX < coreMinX ? coreMinX - blockX : (blockX > coreMaxX ? blockX - coreMaxX : 0);
                if (dx + dz <= MAX_LIGHT_PROPAGATION_DISTANCE) {
                    keys.add(RegionBounds.regionKey(rx, rz));
                }
            }
        }
        return keys;
    }

    static List<Long> affectedRegionKeys(int chunkX, int chunkZ, int regionChunks) {
        List<Long> keys = new ArrayList<>(9);
        int minX = Math.floorDiv(chunkX - 1, regionChunks) * regionChunks;
        int maxX = Math.floorDiv(chunkX + 1, regionChunks) * regionChunks;
        int minZ = Math.floorDiv(chunkZ - 1, regionChunks) * regionChunks;
        int maxZ = Math.floorDiv(chunkZ + 1, regionChunks) * regionChunks;
        for (int z = minZ; z <= maxZ; z += regionChunks) {
            for (int x = minX; x <= maxX; x += regionChunks) {
                keys.add(RegionBounds.regionKey(x, z));
            }
        }
        return keys;
    }

    private boolean enqueueRegion(long regionKey, int x, int y, int z, BlockState oldState, BlockState newState) {
        boolean accepted = updateQueue.enqueue(regionKey, x, y, z, oldState, newState);
        if (!accepted) {
            updateQueue.enqueueFullRelight(regionKey, 1);
        }
        return true;
    }

    public boolean enqueueFullRelight(long regionKey, long originalChangeCount) {
        if (closed) {
            return false;
        }
        updateQueue.enqueueFullRelight(regionKey, Math.max(1, originalChangeCount));
        return true;
    }

    public boolean canAcceptMoreWork() {
        return !closed && updateQueue.hasCapacity();
    }

    public void tick(ThreadedLevelLightEngine lightEngine, LightChunkGetter getter, LumenRelighter relighter,
                     int regionChunks, int haloChunks, boolean enableSky, boolean enableBlock) {
        if (closed) {
            return;
        }
        scheduleQueuedRegions(getter, relighter, regionChunks, haloChunks, enableSky, enableBlock);
        flushCommits(lightEngine);
        if (regionCache.size() > 0) {
            long idleTimeoutNanos = LumenConfig.regionIdleTimeoutNanos();
            if (idleTimeoutNanos > 0L) {
                long now = System.nanoTime();
                if (now - lastIdleEvictNanos >= IDLE_EVICT_INTERVAL_NANOS) {
                    lastIdleEvictNanos = now;
                    regionCache.evictIdle(now, idleTimeoutNanos);
                }
            }
            if (regionCache.size() > 0) {
                regionCache.trimToBudget(LumenConfig.maxCachedRegions, LumenConfig.cacheBudgetBytes());
            }
        }
        LumenBenchmarkSupport.gauge("lumen.runtime.lastWorldInFlight", scheduledRegions.size());
        LumenBenchmarkSupport.gauge("lumen.runtime.lastWorldPendingRegions", pendingBatchesByRegion.size());
    }

    public boolean hasPendingWork() {
        return !updateQueue.isEmpty()
                || !commitQueue.isEmpty()
                || !scheduledRegions.isEmpty()
                || !pendingBatchesEmpty()
                || scheduler.hasPendingWork();
    }

    private void scheduleQueuedRegions(LightChunkGetter getter, LumenRelighter relighter,
                                       int regionChunks, int haloChunks, boolean enableSky, boolean enableBlock) {
        resumeLoadedRegions(getter, regionChunks, haloChunks);
        if (updateQueue.isEmpty() && pendingBatchesEmpty()) {
            return;
        }

        drainedBatches.clear();
        int drained = updateQueue.drainTo(drainedBatches);
        LumenBenchmarkSupport.count("lumen.runtime.drain.records", drained);
        int scheduled = 0;
        int maxSubmits = runtimeSubmitBudget();
        ArrayList<ScheduledRegionBatch> selected = new ArrayList<>(Math.min(maxSubmits, drainedBatches.size() + 1));
        synchronized (pendingBatchesLock) {
            for (Map.Entry<Long, RuntimeRegionBatch> entry : drainedBatches.entrySet()) {
                pendingBatchesByRegion.merge(entry.getKey(), entry.getValue(), LumenRuntimeManager::mergeBatches);
            }
            drainedBatches.clear();
            LumenBenchmarkSupport.count("lumen.runtime.drain.regions", pendingBatchesByRegion.size());

            Iterator<Map.Entry<Long, RuntimeRegionBatch>> iterator = pendingBatchesByRegion.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<Long, RuntimeRegionBatch> entry = iterator.next();
                if (scheduled >= maxSubmits) {
                    LumenBenchmarkSupport.count("lumen.runtime.requeued.batchLimit");
                    break;
                }
                RuntimeRegionState cached = regionCache.get(entry.getKey());
                if (scheduledRegions.contains(entry.getKey()) || (cached != null && cached.inUse())) {
                    continue;
                }
                RuntimeRegionBatch batch = entry.getValue();
                iterator.remove();
                selected.add(new ScheduledRegionBatch(entry.getKey(), batch));
                scheduled++;
            }
        }

        long startedAt = System.nanoTime();
        for (int i = 0; i < selected.size(); i++) {
            if (scheduledRegions.size() >= MAX_IN_FLIGHT_REGIONS
                    || (i > 0 && System.nanoTime() - startedAt >= PREPARE_BUDGET_NANOS)) {
                synchronized (pendingBatchesLock) {
                    for (int remaining = i; remaining < selected.size(); remaining++) {
                        ScheduledRegionBatch deferred = selected.get(remaining);
                        pendingBatchesByRegion.merge(deferred.regionKey(), deferred.batch(), LumenRuntimeManager::mergeBatches);
                    }
                }
                break;
            }
            ScheduledRegionBatch batch = selected.get(i);
            scheduleRegion(batch.regionKey(), batch.batch(), getter, relighter, regionChunks, haloChunks, enableSky, enableBlock);
        }
    }

    private void resumeLoadedRegions(LightChunkGetter getter, int regionChunks, int haloChunks) {
        Iterator<Map.Entry<Long, RuntimeRegionBatch>> iterator = waitingForNeighbors.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, RuntimeRegionBatch> entry = iterator.next();
            long key = entry.getKey();
            ChunkPos anchor = new ChunkPos(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (getter.getChunkForLighting(anchor.x, anchor.z) == null) {
                iterator.remove();
                continue;
            }
            RegionBounds bounds = RegionBounds.around(anchor, getter.getLevel(), regionChunks, haloChunks);
            if (hasAllLitSourceChunks(getter, bounds)) {
                synchronized (pendingBatchesLock) {
                    pendingBatchesByRegion.merge(key, entry.getValue(), LumenRuntimeManager::mergeBatches);
                }
                iterator.remove();
            }
        }
    }

    private boolean pendingBatchesEmpty() {
        synchronized (pendingBatchesLock) {
            return pendingBatchesByRegion.isEmpty();
        }
    }

    private void scheduleRegion(long regionKey, RuntimeRegionBatch batch, LightChunkGetter getter,
                                LumenRelighter relighter, int regionChunks, int haloChunks, boolean enableSky, boolean enableBlock) {
        if (closed) {
            requeue(regionKey, batch);
            return;
        }

        ChunkPos anchor = new ChunkPos(ChunkPos.getX(regionKey), ChunkPos.getZ(regionKey));
        if (cn.star.lumen.compat.LumenCompat.isSablePlotChunk(getter, anchor.x, anchor.z)) {
            return;
        }
        LightChunk coreChunk = getter.getChunkForLighting(anchor.x, anchor.z);
        if (coreChunk == null) {
            LumenBenchmarkSupport.count("lumen.runtime.requeued.missingChunk");
            RuntimeRegionState previous = regionCache.get(regionKey);
            if (previous != null) {
                previous.invalidate();
            }
            return;
        }
        if (!scheduledRegions.add(regionKey)) {
            LumenBenchmarkSupport.count("lumen.runtime.requeued.alreadyScheduled");
            requeue(regionKey, batch);
            return;
        }

        long ownerId = ownerIds.incrementAndGet();
        if (!ownerTable.tryAcquire(regionKey, ownerId)) {
            LumenBenchmarkSupport.count("lumen.runtime.requeued.ownerBusy");
            scheduledRegions.remove(regionKey);
            requeue(regionKey, batch);
            return;
        }

        RegionBounds bounds = RegionBounds.around(anchor, getter.getLevel(), regionChunks, haloChunks);
        LightChunk[] expectedChunks = captureExpectedChunks(getter, bounds);
        LightChunk[] sources = captureSourceChunks(getter, bounds);
        if (sources == null) {
            RuntimeRegionState previous = regionCache.get(regionKey);
            if (previous != null) {
                previous.invalidate();
            }
            LumenBenchmarkSupport.count("lumen.runtime.cache.skippedMissingSources");
            // 缺少邻区块时交还原版，避免把缺失区块当空气发布。
            for (BlockChangeRecord change : batch.changes()) {
                lightCheckFallback(getter, change);
            }
            waitingForNeighbors.merge(regionKey, RuntimeRegionBatch.fullRelight(batch.originalChangeCount()),
                    LumenRuntimeManager::mergeBatches);
            ownerTable.release(regionKey, ownerId);
            scheduledRegions.remove(regionKey);
            return;
        }
        waitingForNeighbors.remove(regionKey);
        RuntimeRegionState ownedState = regionCache.getOrCreate(bounds, LumenConfig.maxCachedRegions, LumenConfig.cacheBudgetBytes());
        if (ownedState == null) {
            ownerTable.release(regionKey, ownerId);
            scheduledRegions.remove(regionKey);
            requeue(regionKey, batch);
            return;
        }
        ownedState.retain();
        LumenBenchmarkSupport.count("lumen.runtime.jobs.runtime.submit");
        LumenBenchmarkSupport.count("lumen.runtime.jobs.changeRecords", batch.queuedChangeCount());
        PublishedSectionLookup publishedLookup = null;
        if (getter.getLevel() instanceof net.minecraft.world.level.Level level
                && level.getLightEngine() instanceof LumenLightPublisher publisher) {
            publishedLookup = publisher.lumen$createRuntimePublishedLookup(bounds);
        }
        LumenRelighter.PreparedRuntimeRegion prepared;
        try {
            prepared = relighter.prepareRuntimeRegion(getter, ownedState, coreChunk, batch, sources, publishedLookup);
        } catch (Throwable throwable) {
            ownedState.invalidate();
            ownedState.release();
            ownerTable.release(regionKey, ownerId);
            scheduledRegions.remove(regionKey);
            requeue(regionKey, RuntimeRegionBatch.fullRelight(batch.originalChangeCount()));
            throw throwable;
        }
        boolean submitted = scheduler.submit(new LumenJob(() -> {
            long jobStartedAt = LumenBenchmarkSupport.start();
            try {
                List<LumenRelightResult> results = relighter.relightPreparedRuntimeRegion(prepared, enableSky, enableBlock);
                if (closed) {
                    return;
                }
                if (ownedState.epoch() != prepared.epoch()) {
                    requeue(regionKey, RuntimeRegionBatch.fullRelight(batch.originalChangeCount()));
                    return;
                }
                LumenBenchmarkSupport.count("lumen.runtime.jobs.results", results.size());
                for (LumenRelightResult result : results) {
                    LumenBenchmarkSupport.count("lumen.runtime.jobs.sections", result.sections().size());
                    int localX = result.chunkPos().x - bounds.originChunkX();
                    int localZ = result.chunkPos().z - bounds.originChunkZ();
                    LightChunk expectedChunk = (localX >= 0 && localX < bounds.regionChunks()
                            && localZ >= 0 && localZ < bounds.regionChunks())
                            ? expectedChunks[localX + localZ * bounds.regionChunks()]
                            : null;
                    if (expectedChunk == null) {
                        LumenBenchmarkSupport.count("lumen.runtime.commit.skippedMissingExpectedChunk");
                        continue;
                    }
                    synchronized (commitQueue) {
                        if (!closed && ownedState.epoch() == prepared.epoch()) {
                            ownedState.retain();
                            commitQueue.add(new RuntimeCommit(result, expectedChunk, ownedState, prepared.epoch()));
                        }
                    }
                }
            } catch (Throwable throwable) {
                ownedState.invalidate();
                requeue(regionKey, RuntimeRegionBatch.fullRelight(batch.originalChangeCount()));
                throw throwable;
            } finally {
                prepared.releaseSnapshot();
                LumenBenchmarkSupport.recordSince("lumen.stage.runtime.job.runtime", jobStartedAt);
                ownedState.release();
                ownerTable.release(regionKey, ownerId);
                scheduledRegions.remove(regionKey);
            }
        }));
        if (!submitted) {
            LumenBenchmarkSupport.count("lumen.runtime.requeued.submitClosed");
            prepared.releaseSnapshot();
            ownedState.release();
            ownerTable.release(regionKey, ownerId);
            scheduledRegions.remove(regionKey);
            requeue(regionKey, batch);
        }
    }

    private void lightCheckFallback(LightChunkGetter getter, BlockChangeRecord change) {
        cn.star.lumen.light.engine.LumenEngineController controller =
                cn.star.lumen.light.engine.LumenServices.controller();
        controller.beginWorldgenWrite();
        try {
            ((net.minecraft.world.level.Level) getter.getLevel()).getLightEngine()
                    .checkBlock(new net.minecraft.core.BlockPos(change.x(), change.y(), change.z()));
        } finally {
            controller.endWorldgenWrite();
        }
    }

    private void requeue(long regionKey, RuntimeRegionBatch batch) {
        if (closed || batch == null || batch.isEmpty()) {
            return;
        }
        if (batch.fullRelight()) {
            updateQueue.enqueueFullRelight(regionKey, batch.originalChangeCount());
        } else {
            if (updateQueue.enqueueAll(regionKey, batch.changes()) < batch.changes().size()) {
                updateQueue.enqueueFullRelight(regionKey, batch.originalChangeCount());
            }
        }
    }

    private static boolean hasAllLitSourceChunks(LightChunkGetter getter, RegionBounds bounds) {
        int minX = bounds.minBlockX() >> 4;
        int maxX = bounds.maxBlockXExclusive() >> 4;
        int minZ = bounds.minBlockZ() >> 4;
        int maxZ = bounds.maxBlockZExclusive() >> 4;
        for (int z = minZ; z < maxZ; z++) {
            for (int x = minX; x < maxX; x++) {
                LightChunk chunk = getter.getChunkForLighting(x, z);
                if (!(chunk instanceof net.minecraft.world.level.chunk.ChunkAccess access) || !access.isLightCorrect()) {
                    return false;
                }
            }
        }
        return true;
    }

    private LightChunk[] captureSourceChunks(LightChunkGetter getter, RegionBounds bounds) {
        int minX = bounds.minBlockX() >> 4;
        int maxX = bounds.maxBlockXExclusive() >> 4;
        int minZ = bounds.minBlockZ() >> 4;
        int maxZ = bounds.maxBlockZExclusive() >> 4;
        int width = maxX - minX;
        int depth = maxZ - minZ;
        LightChunk[] chunks = new LightChunk[width * depth];
        int index = 0;
        for (int z = minZ; z < maxZ; z++) {
            for (int x = minX; x < maxX; x++) {
                LightChunk chunk = getter.getChunkForLighting(x, z);
                if (!(chunk instanceof net.minecraft.world.level.chunk.ChunkAccess access) || !access.isLightCorrect()) {
                    return null;
                }
                chunks[index++] = chunk;
            }
        }
        return chunks;
    }

    private LightChunk[] captureExpectedChunks(LightChunkGetter getter, RegionBounds bounds) {
        int regionChunks = bounds.regionChunks();
        LightChunk[] expectedChunks = new LightChunk[regionChunks * regionChunks];
        int maxChunkX = bounds.originChunkX() + regionChunks;
        int maxChunkZ = bounds.originChunkZ() + regionChunks;
        int index = 0;
        for (int chunkZ = bounds.originChunkZ(); chunkZ < maxChunkZ; chunkZ++) {
            for (int chunkX = bounds.originChunkX(); chunkX < maxChunkX; chunkX++) {
                expectedChunks[index++] = getter.getChunkForLighting(chunkX, chunkZ);
            }
        }
        return expectedChunks;
    }

    private static RuntimeRegionBatch mergeBatches(RuntimeRegionBatch existing, RuntimeRegionBatch incoming) {
        if (existing.fullRelight() || incoming.fullRelight()) {
            return RuntimeRegionBatch.fullRelight(existing.originalChangeCount() + incoming.originalChangeCount());
        }
        ArrayList<BlockChangeRecord> merged = new ArrayList<>(existing.queuedChangeCount() + incoming.queuedChangeCount());
        merged.addAll(existing.changes());
        merged.addAll(incoming.changes());
        return new RuntimeRegionBatch(merged, false, existing.originalChangeCount() + incoming.originalChangeCount());
    }

    private void flushCommits(ThreadedLevelLightEngine lightEngine) {
        LumenLightPublisher publisher = (LumenLightPublisher) lightEngine;
        RuntimeCommit commit;
        while ((commit = commitQueue.poll()) != null) {
            LumenRelightResult result = commit.result();
            LumenBenchmarkSupport.count("lumen.runtime.commit.results");
            LumenBenchmarkSupport.count("lumen.runtime.commit.sections", result.sections().size());
            RuntimeCommit current = commit;
            try {
                publisher.lumen$publishTracked(result, current.expectedChunk(),
                        () -> !closed && current.state().epoch() == current.epoch())
                        .whenComplete((ignored, failure) -> {
                            if (failure != null && !closed) {
                                current.state().invalidate();
                                updateQueue.enqueueFullRelight(current.state().data().bounds.coreRegionKey(), 1);
                            }
                            current.state().release();
                        });
            } catch (Throwable failure) {
                current.state().invalidate();
                current.state().release();
                updateQueue.enqueueFullRelight(current.state().data().bounds.coreRegionKey(), 1);
                throw failure;
            }
        }
    }

    private long regionKey(int chunkX, int chunkZ, int regionChunks) {
        int originChunkX = Math.floorDiv(chunkX, regionChunks) * regionChunks;
        int originChunkZ = Math.floorDiv(chunkZ, regionChunks) * regionChunks;
        return RegionBounds.regionKey(originChunkX, originChunkZ);
    }

    private static int runtimeWorkerCount() {
        int configured = Integer.getInteger("lumen.runtimeWorkers", 0);
        if (configured > 0) {
            return configured;
        }
        int available = Runtime.getRuntime().availableProcessors();
        return Math.max(1, Math.min(available / 2, 4));
    }

    private static int runtimeSubmitBudget() {
        int configured = MAX_RUNTIME_REGION_SUBMITS_PER_TICK;
        if (configured > 0) {
            return Math.max(1, Math.min(LumenConfig.maxBatchChunks, configured));
        }
        return Math.max(1, LumenConfig.maxBatchChunks);
    }

    @Override
    public void close() {
        closed = true;
        if (ownsScheduler) {
            scheduler.close();
        }
        updateQueue.clear();
        synchronized (commitQueue) {
            RuntimeCommit commit;
            while ((commit = commitQueue.poll()) != null) {
                commit.state().release();
            }
        }
        waitingForNeighbors.clear();
        drainedBatches.clear();
        synchronized (pendingBatchesLock) {
            pendingBatchesByRegion.clear();
        }
        scheduledRegions.clear();
        ownerTable.clear();
        regionCache.clear();
    }

    private record ScheduledRegionBatch(long regionKey, RuntimeRegionBatch batch) {
    }

    private record RuntimeCommit(LumenRelightResult result, LightChunk expectedChunk, RuntimeRegionState state, long epoch) {
    }
}
