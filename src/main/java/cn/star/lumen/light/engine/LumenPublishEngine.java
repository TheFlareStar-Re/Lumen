package cn.star.lumen.light.engine;

import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.runtime.LumenRelightResult;
import cn.star.lumen.light.runtime.LumenSectionData;
import cn.star.lumen.light.util.NibblePacker;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

public final class LumenPublishEngine {
    public LumenRelightResult publishChunk(ChunkPos chunkPos, RegionLightData data) {
        List<LumenSectionData> sections = new ArrayList<>(data.bounds.sectionCount() << 1);
        RegionBounds bounds = data.bounds;
        int minChunkX = bounds.originChunkX();
        int minChunkZ = bounds.originChunkZ();
        int maxChunkX = minChunkX + bounds.regionChunks();
        int maxChunkZ = minChunkZ + bounds.regionChunks();
        if (chunkPos.x < minChunkX || chunkPos.x >= maxChunkX || chunkPos.z < minChunkZ || chunkPos.z >= maxChunkZ) {
            return new LumenRelightResult(chunkPos, List.of());
        }

        collect(data, chunkPos, LightLayer.BLOCK, false, data.dirtyBlockSections, sections);
        collect(data, chunkPos, LightLayer.SKY, true, data.dirtySkySections, sections);
        LumenBenchmarkSupport.count("lumen.publish.chunk.calls");
        LumenBenchmarkSupport.count("lumen.publish.chunk.sections", sections.size());
        return new LumenRelightResult(chunkPos, sections);
    }

    public List<LumenRelightResult> publishRegion(RegionLightData data) {
        int regionChunks = data.bounds.regionChunks();
        List<LumenRelightResult> results = new ArrayList<>(regionChunks * regionChunks);
        if (regionChunks == 1) {
            LumenRelightResult result = publishChunk(new ChunkPos(data.bounds.originChunkX(), data.bounds.originChunkZ()), data);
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
                LumenRelightResult result = publishChunk(chunkPos, data);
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

    private void collect(RegionLightData data, ChunkPos chunkPos, LightLayer layer, boolean sky, BitSet dirtyMask, List<LumenSectionData> out) {
        int sectionWidth = data.sectionWidth;
        int localChunkX = chunkPos.x - (data.bounds.originChunkX() - data.bounds.haloChunks());
        int localChunkZ = chunkPos.z - (data.bounds.originChunkZ() - data.bounds.haloChunks());
        int sectionIndexBase = localChunkX + localChunkZ * sectionWidth;
        int sectionsPerPlane = data.sectionsPerPlane;
        byte[] source = sky ? data.skyLight : data.blockLight;

        for (int sectionY = 0; sectionY < data.bounds.sectionCount(); sectionY++) {
            int linear = sectionIndexBase + sectionY * sectionsPerPlane;
            if (!dirtyMask.get(linear)) {
                continue;
            }

            int worldSectionX = chunkPos.x << 4;
            int worldSectionZ = chunkPos.z << 4;
            int worldSectionY = data.bounds.minSectionY() + sectionY;
            DataLayer packed = NibblePacker.packSection(data, source, worldSectionX, worldSectionY, worldSectionZ);
            out.add(new LumenSectionData(SectionPos.of(chunkPos, data.bounds.minSectionY() + sectionY), layer, packed));
            LumenBenchmarkSupport.count(sky ? "lumen.publish.sky.sections" : "lumen.publish.block.sections");
        }
    }
}
