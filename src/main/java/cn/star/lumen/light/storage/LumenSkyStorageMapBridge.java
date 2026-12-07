package cn.star.lumen.light.storage;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

public interface LumenSkyStorageMapBridge extends LumenDataLayerStorageMapBridge {
    Long2IntOpenHashMap lumen$getTopSections();

    int lumen$getCurrentLowestY();

    void lumen$setCurrentLowestY(int lowestY);

    void lumen$convertSkyMapsToOptimistic();
}
