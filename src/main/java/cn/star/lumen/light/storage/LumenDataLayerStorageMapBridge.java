package cn.star.lumen.light.storage;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.chunk.DataLayer;

public interface LumenDataLayerStorageMapBridge {
    Long2ObjectOpenHashMap<DataLayer> lumen$getMap();

    void lumen$attachDirtyTracker(LongOpenHashSet dirtySections);

    void lumen$convertMapToOptimistic();
}
