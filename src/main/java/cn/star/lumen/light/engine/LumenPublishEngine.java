package cn.star.lumen.light.engine;

import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.runtime.LumenRelightResult;
import cn.star.lumen.light.runtime.LumenSectionData;
import cn.star.lumen.light.storage.UniformDataLayerBytes;
import cn.star.lumen.light.util.NibblePacker;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

public final class LumenPublishEngine {
    public LumenRelightResult publishChunk(ChunkPos chunkPos, RegionLightData data) {
        return publishChunk(chunkPos, data, null);
    }

    public LumenRelightResult publishChunk(ChunkPos chunkPos, RegionLightData data, @Nullable PublishedSectionLookup publishedLookup) {
        RegionBounds bounds = data.bounds;
        int minChunkX = bounds.originChunkX();
        int minChunkZ = bounds.originChunkZ();
        int maxChunkX = minChunkX + bounds.regionChunks();
        int maxChunkZ = minChunkZ + bounds.regionChunks();
        if (chunkPos.x < minChunkX || chunkPos.x >= maxChunkX || chunkPos.z < minChunkZ || chunkPos.z >= maxChunkZ) {
            return new LumenRelightResult(chunkPos, List.of());
        }

        List<LumenSectionData> sections = new ArrayList<>(publishedLookup != null ? 8 : (bounds.sectionCount() << 1));
        collect(data, chunkPos, LightLayer.BLOCK, false, data.dirtyBlockSections, publishedLookup, sections);
        collect(data, chunkPos, LightLayer.SKY, true, data.dirtySkySections, publishedLookup, sections);
        LumenBenchmarkSupport.count("lumen.publish.chunk.calls");
        LumenBenchmarkSupport.count("lumen.publish.chunk.sections", sections.size());
        return new LumenRelightResult(chunkPos, sections);
    }

    public List<LumenRelightResult> publishRegion(RegionLightData data) {
        return publishRegion(data, null);
    }

    public List<LumenRelightResult> publishRegion(RegionLightData data, @Nullable PublishedSectionLookup publishedLookup) {
        int regionChunks = data.bounds.regionChunks();
        List<LumenRelightResult> results = new ArrayList<>(regionChunks * regionChunks);
        if (regionChunks == 1) {
            LumenRelightResult result = publishChunk(new ChunkPos(data.bounds.originChunkX(), data.bounds.originChunkZ()),
                    data, publishedLookup);
            if (!result.sections().isEmpty()) {
                results.add(result);
            }
            return results;
        }
        for (int chunkZ = 0; chunkZ < regionChunks; chunkZ++) {
            for (int chunkX = 0; chunkX < regionChunks; chunkX++) {
                if (!hasDirtySections(data, chunkX, chunkZ)) {
                    continue;
                }
                ChunkPos chunkPos = new ChunkPos(data.bounds.originChunkX() + chunkX, data.bounds.originChunkZ() + chunkZ);
                LumenRelightResult result = publishChunk(chunkPos, data, publishedLookup);
                if (!result.sections().isEmpty()) {
                    results.add(result);
                }
            }
        }
        return results;
    }

    private boolean hasDirtySections(RegionLightData data, int coreChunkX, int coreChunkZ) {
        int localChunkX = data.coreLocalChunkStart + coreChunkX;
        int localChunkZ = data.coreLocalChunkStart + coreChunkZ;
        int sectionIndexBase = localChunkX + localChunkZ * data.sectionWidth;
        int sectionsPerPlane = data.sectionsPerPlane;
        for (int sectionY = 0; sectionY < data.bounds.sectionCount(); sectionY++) {
            int linear = sectionIndexBase + sectionY * sectionsPerPlane;
            if (data.dirtyBlockSections.get(linear) || data.dirtySkySections.get(linear)) {
                return true;
            }
        }
        return false;
    }

    private void collect(RegionLightData data, ChunkPos chunkPos, LightLayer layer, boolean sky, BitSet dirtyMask,
                         @Nullable PublishedSectionLookup publishedLookup, List<LumenSectionData> out) {
        int sectionWidth = data.sectionWidth;
        int localChunkX = chunkPos.x - (data.bounds.originChunkX() - data.bounds.haloChunks());
        int localChunkZ = chunkPos.z - (data.bounds.originChunkZ() - data.bounds.haloChunks());
        int sectionIndexBase = localChunkX + localChunkZ * sectionWidth;
        int sectionsPerPlane = data.sectionsPerPlane;
        byte[] source = sky ? data.skyLight : data.blockLight;
        boolean metrics = LumenBenchmarkSupport.enabled();

        for (int sectionY = 0; sectionY < data.bounds.sectionCount(); sectionY++) {
            int linear = sectionIndexBase + sectionY * sectionsPerPlane;
            if (!dirtyMask.get(linear)) {
                continue;
            }

            int worldSectionX = chunkPos.x << 4;
            int worldSectionZ = chunkPos.z << 4;
            int worldSectionY = data.bounds.minSectionY() + sectionY;
            DataLayer packed;
            if (!sky && data.isBlockSectionDefinitelyZero(linear)) {
                if (publishedLookup != null) {
                    long sectionPosLong = SectionPos.asLong(chunkPos.x, worldSectionY, chunkPos.z);
                    DataLayer existing = publishedLookup.getPublishedLayer(layer, sectionPosLong);
                    if (existing != null && (existing.isDefinitelyFilledWith(0)
                            || (!existing.isDefinitelyHomogenous() && UniformDataLayerBytes.isAllZero(existing.getData())))) {
                        if (metrics) {
                            LumenBenchmarkSupport.count("lumen.publish.skippedUnchangedBeforePack");
                        }
                        continue;
                    }
                }
                packed = UniformDataLayerBytes.sharedLayer(0);
            } else if (publishedLookup != null) {
                long sectionPosLong = SectionPos.asLong(chunkPos.x, worldSectionY, chunkPos.z);
                DataLayer existing = publishedLookup.getPublishedLayer(layer, sectionPosLong);
                packed = NibblePacker.packSectionIfChanged(data, source, worldSectionX, worldSectionY, worldSectionZ, existing);
                if (packed == null) {
                    if (metrics) {
                        LumenBenchmarkSupport.count("lumen.publish.skippedUnchangedBeforePack");
                    }
                    continue;
                }
            } else {
                packed = NibblePacker.packSection(data, source, worldSectionX, worldSectionY, worldSectionZ);
            }
            out.add(new LumenSectionData(SectionPos.of(chunkPos, worldSectionY), layer, packed));
            if (metrics) {
                LumenBenchmarkSupport.count(sky ? "lumen.publish.sky.sections" : "lumen.publish.block.sections");
                LumenBenchmarkSupport.count(packed.isDefinitelyHomogenous()
                        ? "lumen.publish.packedUniform"
                        : "lumen.publish.packedMixed");
            }
        }
    }
}
