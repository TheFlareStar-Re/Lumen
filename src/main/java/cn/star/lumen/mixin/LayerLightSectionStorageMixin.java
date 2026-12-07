package cn.star.lumen.mixin;

import cn.star.lumen.light.storage.DataLayerContentEquals;
import cn.star.lumen.light.storage.IncrementalSectionStorageSync;
import cn.star.lumen.light.storage.LumenIncrementalStorageBridge;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LayerLightSectionStorage.class)
public abstract class LayerLightSectionStorageMixin<M extends DataLayerStorageMap<M>> implements LumenIncrementalStorageBridge {
    @Shadow
    protected volatile M visibleSectionData;

    @Shadow
    @Final
    protected M updatingSectionData;

    @Shadow
    @Final
    protected LongSet changedSections;

    @Shadow
    @Final
    protected Long2ByteMap sectionStates;

    @Shadow
    @Final
    protected Long2ObjectMap<DataLayer> queuedSections;

    @Shadow
    @Final
    private LongSet toRemove;

    @Unique
    private IncrementalSectionStorageSync lumen$incrementalSync;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void lumen$initIncrementalSync(LightLayer layer, LightChunkGetter chunkSource, M initialMap, CallbackInfo ci) {
        this.lumen$incrementalSync = IncrementalSectionStorageSync.create(this.updatingSectionData, this.visibleSectionData);
        // 通过 volatile 写为并发读线程建立安全发布屏障。
        this.visibleSectionData = this.visibleSectionData;
    }

    @Inject(method = "getDataLayer(JZ)Lnet/minecraft/world/level/chunk/DataLayer;", at = @At("HEAD"), cancellable = true)
    private void lumen$getVisibleDataLayer(long sectionPos, boolean cached, CallbackInfoReturnable<DataLayer> cir) {
        if (!cached && this.lumen$incrementalSync != null) {
            DataLayer layer = this.lumen$incrementalSync.getVisibleLayer(this.visibleSectionData, sectionPos);
            if (layer != IncrementalSectionStorageSync.FALLBACK_TO_VANILLA) {
                cir.setReturnValue(layer);
            }
        }
    }

    @Inject(method = "getDataLayer(Lnet/minecraft/world/level/lighting/DataLayerStorageMap;J)Lnet/minecraft/world/level/chunk/DataLayer;", at = @At("HEAD"), cancellable = true)
    private void lumen$getDataLayerFromVisibleMap(M map, long sectionPos, CallbackInfoReturnable<DataLayer> cir) {
        M currentVisible = this.visibleSectionData;
        if (map == currentVisible && this.lumen$incrementalSync != null) {
            DataLayer layer = this.lumen$incrementalSync.getVisibleLayer(currentVisible, sectionPos);
            if (layer != IncrementalSectionStorageSync.FALLBACK_TO_VANILLA) {
                cir.setReturnValue(layer);
            }
        }
    }

    @Inject(method = "swapSectionMap", at = @At("HEAD"))
    private void lumen$incrementalSwapSectionMap(CallbackInfo ci) {
        if (this.lumen$incrementalSync == null) {
            return;
        }
        M nextVisible = this.lumen$incrementalSync.swapSectionMap(this.updatingSectionData, this.visibleSectionData, this.changedSections);
        if (nextVisible != this.visibleSectionData) {
            this.visibleSectionData = nextVisible;
        }
    }

    @Override
    public IncrementalSectionStorageSync lumen$getIncrementalSync() {
        return this.lumen$incrementalSync;
    }

    @Override
    public DataLayerStorageMap<?> lumen$getVisibleSectionData() {
        return this.visibleSectionData;
    }

    @Override
    public boolean lumen$hasActiveSectionData(long sectionPos) {
        return (this.sectionStates.get(sectionPos) & 32) != 0 && !this.toRemove.contains(sectionPos);
    }

    @Override
    public boolean lumen$matchesPublishedSection(long sectionPos, DataLayer incoming) {
        if (!lumen$hasActiveSectionData(sectionPos) || this.queuedSections.containsKey(sectionPos)) {
            return false;
        }
        DataLayer current = this.updatingSectionData.getLayer(sectionPos);
        return current != null && DataLayerContentEquals.equalsContent(current, incoming);
    }
}
