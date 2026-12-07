package cn.star.lumen.mixin;

import cn.star.lumen.light.storage.LumenDataLayerStorageMapBridge;
import cn.star.lumen.light.storage.OptimisticLong2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(DataLayerStorageMap.class)
public abstract class DataLayerStorageMapMixin implements LumenDataLayerStorageMapBridge {
    @Shadow
    @Final
    @Mutable
    protected Long2ObjectOpenHashMap<DataLayer> map;

    @Unique
    private LongOpenHashSet lumen$dirtySections;

    @Inject(method = "setLayer", at = @At("HEAD"))
    private void lumen$onSetLayer(long sectionPos, DataLayer layer, CallbackInfo ci) {
        if (this.lumen$dirtySections != null) {
            this.lumen$dirtySections.add(sectionPos);
        }
    }

    @Inject(method = "removeLayer", at = @At("HEAD"))
    private void lumen$onRemoveLayer(long sectionPos, CallbackInfoReturnable<DataLayer> cir) {
        if (this.lumen$dirtySections != null) {
            this.lumen$dirtySections.add(sectionPos);
        }
    }

    @Inject(method = "copyDataLayer", at = @At("HEAD"))
    private void lumen$onCopyDataLayer(long sectionPos, CallbackInfoReturnable<DataLayer> cir) {
        if (this.lumen$dirtySections != null) {
            this.lumen$dirtySections.add(sectionPos);
        }
    }

    @Override
    public Long2ObjectOpenHashMap<DataLayer> lumen$getMap() {
        return this.map;
    }

    @Override
    public void lumen$attachDirtyTracker(LongOpenHashSet dirtySections) {
        this.lumen$dirtySections = dirtySections;
    }

    @Override
    public void lumen$convertMapToOptimistic() {
        if (!(this.map instanceof OptimisticLong2ObjectOpenHashMap<?>)) {
            this.map = new OptimisticLong2ObjectOpenHashMap<>(this.map);
        }
    }
}
