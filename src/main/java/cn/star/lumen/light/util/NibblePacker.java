package cn.star.lumen.light.util;

import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.storage.UniformDataLayerBytes;
import net.minecraft.world.level.chunk.DataLayer;

import javax.annotation.Nullable;

public final class NibblePacker {
    private static final NibbleSectionPacker.PackSink<DataLayer> DATA_LAYER_SINK = new NibbleSectionPacker.PackSink<>() {
        @Override
        public DataLayer uniform(int lightLevel) {
            return UniformDataLayerBytes.sharedLayer(lightLevel);
        }

        @Override
        public DataLayer packed(byte[] data) {
            return new DataLayer(data);
        }
    };

    private NibblePacker() {
    }

    public static DataLayer packSection(RegionLightData data, byte[] source, int sectionWorldX, int sectionY, int sectionWorldZ) {
        return NibbleSectionPacker.packSection(data, source, sectionWorldX, sectionY, sectionWorldZ, DATA_LAYER_SINK);
    }

    @Nullable
    public static DataLayer packSectionIfChanged(RegionLightData data, byte[] source,
                                                 int sectionWorldX, int sectionY, int sectionWorldZ,
                                                 @Nullable DataLayer existing) {
        if (existing == null) {
            return packSection(data, source, sectionWorldX, sectionY, sectionWorldZ);
        }
        if (existing.isDefinitelyHomogenous()) {
            return NibbleSectionPacker.packSectionIfChanged(
                    data, source, sectionWorldX, sectionY, sectionWorldZ, existing.get(0, 0, 0), DATA_LAYER_SINK);
        }
        return NibbleSectionPacker.packSectionIfChanged(
                data, source, sectionWorldX, sectionY, sectionWorldZ, existing.getData(), DATA_LAYER_SINK);
    }
}
