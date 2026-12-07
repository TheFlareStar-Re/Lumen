package cn.star.lumen.mixin;

import cn.star.lumen.light.storage.LumenSkyStorageMapBridge;
import cn.star.lumen.light.storage.OptimisticLong2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.world.level.lighting.SkyLightSectionStorage$SkyDataLayerStorageMap")
public abstract class SkyDataLayerStorageMapMixin implements LumenSkyStorageMapBridge {
    @Shadow
    int currentLowestY;

    @Shadow
    @Final
    @Mutable
    Long2IntOpenHashMap topSections;

    @Override
    public Long2IntOpenHashMap lumen$getTopSections() {
        return this.topSections;
    }

    @Override
    public int lumen$getCurrentLowestY() {
        return this.currentLowestY;
    }

    @Override
    public void lumen$setCurrentLowestY(int lowestY) {
        this.currentLowestY = lowestY;
    }

    @Override
    public void lumen$convertSkyMapsToOptimistic() {
        this.lumen$convertMapToOptimistic();
        if (!(this.topSections instanceof OptimisticLong2IntOpenHashMap)) {
            this.topSections = new OptimisticLong2IntOpenHashMap(this.topSections);
        }
    }
}
