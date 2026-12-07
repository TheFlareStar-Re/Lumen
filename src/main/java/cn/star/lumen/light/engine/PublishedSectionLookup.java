package cn.star.lumen.light.engine;

import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;

import javax.annotation.Nullable;

@FunctionalInterface
public interface PublishedSectionLookup {
    @Nullable
    DataLayer getPublishedLayer(LightLayer layer, long sectionPos);
}
