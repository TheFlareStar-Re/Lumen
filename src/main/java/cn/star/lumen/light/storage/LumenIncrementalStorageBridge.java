package cn.star.lumen.light.storage;

import net.minecraft.world.level.lighting.DataLayerStorageMap;

public interface LumenIncrementalStorageBridge {
    IncrementalSectionStorageSync lumen$getIncrementalSync();

    DataLayerStorageMap<?> lumen$getVisibleSectionData();
}
