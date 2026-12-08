package cn.star.lumen.light.engine;

import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.LightMaterialCache;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.region.RuntimeRegionState;
import cn.star.lumen.light.runtime.LumenRelightResult;
import cn.star.lumen.light.runtime.BlockChangeRecord;
import cn.star.lumen.light.runtime.RuntimeRegionBatch;
import cn.star.lumen.light.runtime.RuntimeLightChangeBuffer;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.List;

public final class LumenRelighter {
    private final LumenRegionExtractor extractor;
    private final LightMaterialCache materialCache;
    private final LumenSkyLightEngine skyLightEngine = new LumenSkyLightEngine();
    private final LumenBlockLightEngine blockLightEngine = new LumenBlockLightEngine();
    private final LumenPublishEngine publishEngine = new LumenPublishEngine();
    private final ThreadLocal<BlockPos.MutableBlockPos> runtimeMaterialPos = ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    public LumenRelighter(LightMaterialCache materialCache, LumenRegionExtractor extractor) {
        this.materialCache = materialCache;
        this.extractor = extractor;
    }

    public LumenRelightResult relightChunk(LightChunkGetter getter, ChunkAccess chunk, boolean enableSky, boolean enableBlock,
                                           int regionChunks, int haloChunks) {
        ChunkPos chunkPos = chunk.getPos();
        long startedAt = LumenBenchmarkSupport.start();
        RegionLightData data = extractChunkData(getter, chunk, regionChunks, haloChunks);
        LumenBenchmarkSupport.recordSince("lumen.stage.worldgen.extract", startedAt);
        return relightPreparedChunk(chunkPos, data, enableSky, enableBlock);
    }

    public RegionLightData extractChunkData(LightChunkGetter getter, ChunkAccess chunk, int regionChunks, int haloChunks) {
        RegionBounds bounds = RegionBounds.around(chunk.getPos(), chunk.getHeightAccessorForGeneration(), regionChunks, haloChunks);
        return extractor.extract(getter, bounds, chunk);
    }

    public void populateChunkData(LightChunkGetter getter, ChunkAccess chunk, RegionLightData data) {
        extractor.populate(getter, data, chunk);
    }

    public LumenRelightResult relightPreparedChunk(ChunkPos chunkPos, RegionLightData data, boolean enableSky, boolean enableBlock) {
        long startedAt = LumenBenchmarkSupport.start();
        if (enableSky) {
            skyLightEngine.compute(data);
        } else {
            Arrays.fill(data.skyLight, (byte) 0);
        }
        LumenBenchmarkSupport.recordSince("lumen.stage.worldgen.sky", startedAt);
        startedAt = LumenBenchmarkSupport.start();
        if (enableBlock) {
            blockLightEngine.compute(data);
        } else {
            Arrays.fill(data.blockLight, (byte) 0);
        }
        LumenBenchmarkSupport.recordSince("lumen.stage.worldgen.block", startedAt);
        startedAt = LumenBenchmarkSupport.start();
        LumenRelightResult result = publishEngine.publishChunk(chunkPos, data);
        LumenBenchmarkSupport.recordSince("lumen.stage.worldgen.publish", startedAt);
        LumenBenchmarkSupport.count("lumen.worldgen.sections", result.sections().size());
        return result;
    }

    public List<LumenRelightResult> relightRegion(LightChunkGetter getter, ChunkPos anchorChunk, boolean enableSky, boolean enableBlock,
                                                  int regionChunks, int haloChunks) {
        RegionBounds bounds = RegionBounds.around(anchorChunk, getter.getLevel(), regionChunks, haloChunks);
        RegionLightData data = extractor.extract(getter, bounds);
        return relightPopulatedRegion(data, enableSky, enableBlock);
    }

    public List<LumenRelightResult> relightPreparedRegion(LightChunkGetter getter, RegionLightData data,
                                                          boolean enableSky, boolean enableBlock) {
        long startedAt = LumenBenchmarkSupport.start();
        extractor.populate(getter, data);
        LumenBenchmarkSupport.recordSince("lumen.stage.region.extract", startedAt);
        return relightPopulatedRegion(data, enableSky, enableBlock);
    }

    private List<LumenRelightResult> relightPopulatedRegion(RegionLightData data, boolean enableSky, boolean enableBlock) {
        long startedAt = LumenBenchmarkSupport.start();
        if (enableSky) {
            skyLightEngine.compute(data);
        } else {
            Arrays.fill(data.skyLight, (byte) 0);
        }
        LumenBenchmarkSupport.recordSince("lumen.stage.region.sky", startedAt);
        startedAt = LumenBenchmarkSupport.start();
        if (enableBlock) {
            blockLightEngine.compute(data);
        } else {
            Arrays.fill(data.blockLight, (byte) 0);
        }
        LumenBenchmarkSupport.recordSince("lumen.stage.region.block", startedAt);
        startedAt = LumenBenchmarkSupport.start();
        List<LumenRelightResult> results = publishEngine.publishRegion(data);
        LumenBenchmarkSupport.recordSince("lumen.stage.region.publish", startedAt);
        countPublished("lumen.region", results);
        return results;
    }

    public PreparedRuntimeRegion prepareRuntimeRegion(LightChunkGetter getter, RuntimeRegionState state,
                                                       LightChunk coreChunk, RuntimeRegionBatch batch,
                                                       java.util.Map<Long, LightChunk> sources) {
        return prepareRuntimeRegion(getter, state, coreChunk, batch, sources, null);
    }

    public PreparedRuntimeRegion prepareRuntimeRegion(LightChunkGetter getter, RuntimeRegionState state,
                                                       LightChunk coreChunk, RuntimeRegionBatch batch,
                                                       LightChunk[] sources,
                                                       @Nullable PublishedSectionLookup publishedLookup) {
        RegionLightData data = state.data();
        boolean full = batch.fullRelight() || !state.initializedForSources(sources);
        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer(batch.queuedChangeCount());
        RuntimeRegionSnapshot snapshot = null;
        LumenBenchmarkSupport.count(full
                ? (batch.fullRelight() ? "lumen.runtime.full.requested" : "lumen.runtime.full.uninitializedSources")
                : "lumen.runtime.prepare.incremental");
        if (full) {
            snapshot = RuntimeRegionSnapshot.capture(getter.getLevel(), data.bounds, sources, materialCache);
        } else {
            materializeChanges(getter, data, batch.changes(), changes);
        }
        return new PreparedRuntimeRegion(state, coreChunk, null, sources, changes, full, state.epoch(), snapshot, publishedLookup);
    }

    public PreparedRuntimeRegion prepareRuntimeRegion(LightChunkGetter getter, RuntimeRegionState state,
                                                       LightChunk coreChunk, RuntimeRegionBatch batch,
                                                       java.util.Map<Long, LightChunk> sources,
                                                       @Nullable PublishedSectionLookup publishedLookup) {
        RegionLightData data = state.data();
        boolean full = batch.fullRelight() || !state.initializedForSources(sources);
        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer(batch.queuedChangeCount());
        RuntimeRegionSnapshot snapshot = null;
        LumenBenchmarkSupport.count(full
                ? (batch.fullRelight() ? "lumen.runtime.full.requested" : "lumen.runtime.full.uninitializedSources")
                : "lumen.runtime.prepare.incremental");
        if (full) {
            snapshot = RuntimeRegionSnapshot.capture(getter.getLevel(), data.bounds, sources, materialCache);
        } else {
            materializeChanges(getter, data, batch.changes(), changes);
        }
        return new PreparedRuntimeRegion(state, coreChunk, sources, null, changes, full, state.epoch(), snapshot, publishedLookup);
    }

    public List<LumenRelightResult> relightPreparedRuntimeRegion(PreparedRuntimeRegion prepared,
                                                               boolean enableSky, boolean enableBlock) {
        RuntimeRegionState state = prepared.state();
        RegionLightData data = state.data();
        if (prepared.full()) {
            prepared.snapshot().populate(data);
            if (enableSky) {
                skyLightEngine.compute(data);
            } else {
                Arrays.fill(data.skyLight, (byte) 0);
            }
            if (enableBlock) {
                blockLightEngine.compute(data);
            } else {
                Arrays.fill(data.blockLight, (byte) 0);
            }
            if (prepared.sourceArray() != null) {
                state.complete(prepared.epoch(), prepared.coreChunk(), prepared.sourceArray());
            } else {
                state.complete(prepared.epoch(), prepared.coreChunk(), prepared.sources());
            }
            List<LumenRelightResult> results = publishEngine.publishRegion(data, prepared.publishedLookup());
            data.clearDirty();
            return results;
        }

        RuntimeLightChangeBuffer runtimeChanges = prepared.changes();
        if (runtimeChanges.isEmpty()) {
            return List.of();
        }
        LumenBenchmarkSupport.count("lumen.runtime.region.incremental");
        LumenBenchmarkSupport.count("lumen.runtime.change.records", runtimeChanges.size());
        data.clearDirty();
        long startedAt = LumenBenchmarkSupport.start();
        applyMaterialChanges(data, runtimeChanges);
        LumenBenchmarkSupport.recordSince("lumen.stage.runtime.incremental.materials", startedAt);
        startedAt = LumenBenchmarkSupport.start();
        boolean opacityChanged = runtimeChanges.hasOpacityChange();
        boolean skyChanged = runtimeChanges.hasSkyChange();
        LumenBenchmarkSupport.count(opacityChanged ? "lumen.runtime.opacity.changed" : "lumen.runtime.opacity.unchanged");
        LumenBenchmarkSupport.count(skyChanged ? "lumen.runtime.sky.changed" : "lumen.runtime.sky.unchanged");
        if (enableSky && skyChanged) {
            skyLightEngine.applyRuntimeChanges(data, runtimeChanges);
        }
        LumenBenchmarkSupport.recordSince("lumen.stage.runtime.incremental.sky", startedAt);
        startedAt = LumenBenchmarkSupport.start();
        boolean emissionChanged = runtimeChanges.hasEmissionChange();
        LumenBenchmarkSupport.count(emissionChanged ? "lumen.runtime.emission.changed" : "lumen.runtime.emission.unchanged");
        boolean blockAffected = emissionChanged || (opacityChanged && hasNearbyBlockLight(data, runtimeChanges));
        if (enableBlock && blockAffected) {
            if (runtimeChanges.size() > 1 && runtimeChanges.blockFastEligible()) {
                LumenBenchmarkSupport.count("lumen.runtime.block.fastBatch");
                blockLightEngine.applyRuntimeChangesFastEligible(data, runtimeChanges);
            } else {
                blockLightEngine.applyRuntimeChanges(data, runtimeChanges);
            }
        } else if (enableBlock) {
            LumenBenchmarkSupport.count(blockAffected
                    ? "lumen.runtime.block.skipped.disabled"
                    : "lumen.runtime.block.skipped.noAffectedLight");
        }
        LumenBenchmarkSupport.recordSince("lumen.stage.runtime.incremental.block", startedAt);
        startedAt = LumenBenchmarkSupport.start();
        List<LumenRelightResult> results = publishEngine.publishRegion(data, prepared.publishedLookup());
        LumenBenchmarkSupport.recordSince("lumen.stage.runtime.incremental.publish", startedAt);
        countPublished("lumen.runtime.incremental", results);
        data.clearDirty();
        runtimeChanges.clear();
        return results;
    }

    private void materializeChanges(LightChunkGetter getter, RegionLightData data, List<BlockChangeRecord> changes, RuntimeLightChangeBuffer runtimeChanges) {
        BlockPos.MutableBlockPos pos = runtimeMaterialPos.get();
        RegionBounds bounds = data.bounds;
        int minBlockX = bounds.minBlockX();
        int minBlockZ = bounds.minBlockZ();
        int minBuildY = bounds.minBuildY();
        int width = bounds.widthBlocks();
        int depth = bounds.depthBlocks();
        int height = bounds.heightBlocks();
        java.util.HashSet<Long> visited = new java.util.HashSet<>();
        for (BlockChangeRecord change : changes) {
            if (!visited.add(BlockPos.asLong(change.x(), change.y(), change.z()))) {
                continue;
            }
            int localX = change.x() - minBlockX;
            int localY = change.y() - minBuildY;
            int localZ = change.z() - minBlockZ;
            if (localX < 0 || localX >= width || localZ < 0 || localZ >= depth || localY < 0 || localY >= height) {
                continue;
            }
            pos.set(change.x(), change.y(), change.z());
            LightChunk chunk = getter.getChunkForLighting(change.x() >> 4, change.z() >> 4);
            if (chunk == null) {
                continue;
            }
            int index = data.localIndex(localX, localY, localZ);
            int oldMaterial = data.packedMaterial(index);
            int newMaterial = materialCache.lookupLight(getter.getLevel(), chunk.getBlockState(pos), pos);
            if (LightMaterial.hasSameRuntimeProperties(oldMaterial, newMaterial)) {
                continue;
            }
            runtimeChanges.add(index, oldMaterial, newMaterial);
        }
    }

    private void applyMaterialChanges(RegionLightData data, RuntimeLightChangeBuffer changes) {
        byte[] flagsOut = data.materialFlags;
        for (int i = 0; i < changes.size(); i++) {
            long change = changes.get(i);
            int index = RuntimeLightChangeBuffer.localIndex(change);
            int newMat = RuntimeLightChangeBuffer.newMaterial(change);
            data.opacity[index] = (byte) (newMat & 0xF);
            data.emission[index] = (byte) ((newMat >>> 4) & 0xF);
            if (flagsOut != null) {
                flagsOut[index] = (byte) ((newMat >>> 8) & 0xFF);
            }
        }
    }

    private boolean hasNearbyBlockLight(RegionLightData data, RuntimeLightChangeBuffer changes) {
        int width = data.bounds.widthBlocks();
        int depth = data.bounds.depthBlocks();
        int height = data.bounds.heightBlocks();
        int area = data.bounds.area();
        for (int i = 0; i < changes.size(); i++) {
            long change = changes.get(i);
            if (RuntimeLightChangeBuffer.oldOpacity(change) == RuntimeLightChangeBuffer.newOpacity(change)) {
                continue;
            }
            int index = RuntimeLightChangeBuffer.localIndex(change);
            if ((data.blockLight[index] & 0xF) != 0) {
                return true;
            }
            int y = index / area;
            int rem = index - y * area;
            int z = rem / width;
            int x = rem - z * width;
            if (x + 1 < width && (data.blockLight[index + data.offsetPosX] & 0xF) != 0) return true;
            if (x > 0 && (data.blockLight[index + data.offsetNegX] & 0xF) != 0) return true;
            if (z + 1 < depth && (data.blockLight[index + data.offsetPosZ] & 0xF) != 0) return true;
            if (z > 0 && (data.blockLight[index + data.offsetNegZ] & 0xF) != 0) return true;
            if (y + 1 < height && (data.blockLight[index + data.offsetPosY] & 0xF) != 0) return true;
            if (y > 0 && (data.blockLight[index + data.offsetNegY] & 0xF) != 0) return true;
        }
        return false;
    }

    public record PreparedRuntimeRegion(RuntimeRegionState state, LightChunk coreChunk,
                                        @Nullable java.util.Map<Long, LightChunk> sources,
                                        @Nullable LightChunk[] sourceArray,
                                        RuntimeLightChangeBuffer changes, boolean full, long epoch,
                                        RuntimeRegionSnapshot snapshot,
                                        @Nullable PublishedSectionLookup publishedLookup) {
        public PreparedRuntimeRegion(RuntimeRegionState state, LightChunk coreChunk,
                                     java.util.Map<Long, LightChunk> sources,
                                     RuntimeLightChangeBuffer changes, boolean full, long epoch,
                                     RuntimeRegionSnapshot snapshot) {
            this(state, coreChunk, sources, null, changes, full, epoch, snapshot, null);
        }

        public PreparedRuntimeRegion(RuntimeRegionState state, LightChunk coreChunk,
                                     java.util.Map<Long, LightChunk> sources,
                                     RuntimeLightChangeBuffer changes, boolean full, long epoch,
                                     RuntimeRegionSnapshot snapshot,
                                     @Nullable PublishedSectionLookup publishedLookup) {
            this(state, coreChunk, sources, null, changes, full, epoch, snapshot, publishedLookup);
        }

        public void releaseSnapshot() {
            if (snapshot != null) {
                snapshot.release();
            }
        }
    }

    private void countPublished(String prefix, List<LumenRelightResult> results) {
        int sections = 0;
        for (LumenRelightResult result : results) {
            sections += result.sections().size();
        }
        LumenBenchmarkSupport.count(prefix + ".results", results.size());
        LumenBenchmarkSupport.count(prefix + ".sections", sections);
    }
}
