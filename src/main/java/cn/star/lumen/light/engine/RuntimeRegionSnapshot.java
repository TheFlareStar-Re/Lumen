package cn.star.lumen.light.engine;

import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.LightMaterialCache;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LightChunk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class RuntimeRegionSnapshot {
    private final List<SectionSnapshot> sections;

    private RuntimeRegionSnapshot(List<SectionSnapshot> sections) {
        this.sections = sections;
    }

    public static RuntimeRegionSnapshot capture(BlockGetter level, RegionBounds bounds,
                                                LightChunk[] sources, LightMaterialCache cache) {
        int minChunkX = bounds.minBlockX() >> 4;
        int maxChunkX = bounds.maxBlockXExclusive() >> 4;
        int minChunkZ = bounds.minBlockZ() >> 4;
        int maxChunkZ = bounds.maxBlockZExclusive() >> 4;
        int chunkWidth = maxChunkX - minChunkX;
        List<SectionSnapshot> snapshots = new ArrayList<>(sources.length * bounds.sectionCount());
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        RuntimeSectionSnapshot.BlockStateMaterialResolver resolver =
                new RuntimeSectionSnapshot.BlockStateMaterialResolver(level, cache, pos);
        try {
            for (int cz = minChunkZ; cz < maxChunkZ; cz++) {
                int z = cz << 4;
                int rowOffset = (cz - minChunkZ) * chunkWidth;
                for (int cx = minChunkX; cx < maxChunkX; cx++) {
                    ChunkAccess chunk = (ChunkAccess) sources[rowOffset + (cx - minChunkX)];
                    int x = cx << 4;
                    var chunkSections = chunk.getSections();
                    int minSection = chunk.getMinSection();
                    for (int i = 0; i < chunkSections.length; i++) {
                        int y = (minSection + i) << 4;
                        if (y >= bounds.maxBuildY() || y + 16 <= bounds.minBuildY()) {
                            continue;
                        }
                        var states = chunkSections[i].getStates();
                        RuntimeSectionSnapshot<BlockState> snapshot =
                                RuntimeSectionSnapshot.capture(states, resolver.at(x, y, z));
                        snapshots.add(new SectionSnapshot(x, y, z, snapshot));
                    }
                }
            }
            return new RuntimeRegionSnapshot(snapshots);
        } catch (Throwable throwable) {
            for (int i = 0, size = snapshots.size(); i < size; i++) {
                snapshots.get(i).snapshot().release();
            }
            throw throwable;
        }
    }

    public static RuntimeRegionSnapshot capture(BlockGetter level, RegionBounds bounds,
                                                Map<Long, LightChunk> sources, LightMaterialCache cache) {
        List<SectionSnapshot> snapshots = new ArrayList<>(sources.size() * bounds.sectionCount());
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        RuntimeSectionSnapshot.BlockStateMaterialResolver resolver =
                new RuntimeSectionSnapshot.BlockStateMaterialResolver(level, cache, pos);
        try {
            for (Map.Entry<Long, LightChunk> source : sources.entrySet()) {
                ChunkAccess chunk = (ChunkAccess) source.getValue();
                int x = ChunkPos.getX(source.getKey()) << 4;
                int z = ChunkPos.getZ(source.getKey()) << 4;
                var chunkSections = chunk.getSections();
                int minSection = chunk.getMinSection();
                for (int i = 0; i < chunkSections.length; i++) {
                    int y = (minSection + i) << 4;
                    if (y >= bounds.maxBuildY() || y + 16 <= bounds.minBuildY()) {
                        continue;
                    }
                    var states = chunkSections[i].getStates();
                    RuntimeSectionSnapshot<BlockState> snapshot =
                            RuntimeSectionSnapshot.capture(states, resolver.at(x, y, z));
                    snapshots.add(new SectionSnapshot(x, y, z, snapshot));
                }
            }
            return new RuntimeRegionSnapshot(snapshots);
        } catch (Throwable throwable) {
            for (int i = 0, size = snapshots.size(); i < size; i++) {
                snapshots.get(i).snapshot().release();
            }
            throw throwable;
        }
    }

    public void populate(RegionLightData data) {
        data.beginFullPopulate();
        try {
            for (SectionSnapshot section : sections) {
                populateSection(data, section);
            }
        } finally {
            release();
        }
    }

    public void release() {
        for (int i = 0, size = sections.size(); i < size; i++) {
            sections.get(i).snapshot().release();
        }
    }

    private static void populateSection(RegionLightData data, SectionSnapshot section) {
        section.snapshot().populate(data, section.x(), section.y(), section.z());
    }

    static void fillRow(RegionLightData data, int row, int material) {
        Arrays.fill(data.opacity, row, row + 16, LightMaterial.opacity(material));
        Arrays.fill(data.emission, row, row + 16, LightMaterial.emission(material));
        if (data.materialFlags != null) {
            Arrays.fill(data.materialFlags, row, row + 16, LightMaterial.flags(material));
        }
    }

    private record SectionSnapshot(int x, int y, int z, RuntimeSectionSnapshot<BlockState> snapshot) {
    }
}
