package cn.star.lumen.light.storage;

import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;

public interface LumenIncrementalStorageBridge {
    IncrementalSectionStorageSync lumen$getIncrementalSync();

    DataLayerStorageMap<?> lumen$getVisibleSectionData();

    boolean lumen$hasActiveSectionData(long sectionPos);

    boolean lumen$matchesPublishedSection(long sectionPos, DataLayer incoming);

    void lumen$setSuppressInitNotifications(boolean suppress);
}
