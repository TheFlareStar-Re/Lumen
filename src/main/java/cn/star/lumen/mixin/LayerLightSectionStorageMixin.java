package cn.star.lumen.mixin;

import cn.star.lumen.light.storage.IncrementalSectionStorageSync;
import cn.star.lumen.light.storage.LumenIncrementalStorageBridge;
import cn.star.lumen.light.storage.LumenSkySectionQuery;
import cn.star.lumen.light.storage.PublishedSectionMatcher;
import cn.star.lumen.light.storage.SharedUniformDataLayer;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerChunkCache;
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
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LayerLightSectionStorage.class)
public abstract class LayerLightSectionStorageMixin<M extends DataLayerStorageMap<M>> implements LumenIncrementalStorageBridge {
    @Shadow
    @Final
    private LightLayer layer;

    @Shadow
    @Final
    protected LightChunkGetter chunkSource;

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
    protected LongSet sectionsAffectedByLightUpdates;

    @Shadow
    @Final
    protected Long2ByteMap sectionStates;

    @Shadow
    @Final
    protected Long2ObjectMap<DataLayer> queuedSections;

    @Shadow
    @Final
    private LongSet toRemove;

    @Shadow
    protected abstract boolean lightOnInSection(long sectionPos);

    @Shadow
    protected abstract void markSectionAndNeighborsAsAffected(long sectionPos);

    @Unique
    private IncrementalSectionStorageSync lumen$incrementalSync;

    @Unique
    private boolean lumen$suppressInitNotifications;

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

    @Inject(method = "setStoredLevel", at = @At("HEAD"))
    private void lumen$copySharedLayerBeforeSetStoredLevel(long blockPos, int level, CallbackInfo ci) {
        long sectionPos = SectionPos.blockToSection(blockPos);
        // 即使 sectionPos 已在 changedSections 中，写前也必须替换共享只读层，避免抛出 UnsupportedOperationException。
        if (this.updatingSectionData.getLayer(sectionPos) instanceof SharedUniformDataLayer) {
            this.updatingSectionData.copyDataLayer(sectionPos);
            this.changedSections.add(sectionPos);
        }
    }

    @Inject(method = "getDataLayerToWrite", at = @At("RETURN"), cancellable = true)
    private void lumen$copySharedLayerForWrite(long sectionPos, CallbackInfoReturnable<DataLayer> cir) {
        if (cir.getReturnValue() instanceof SharedUniformDataLayer shared) {
            DataLayer mutable = shared.copy();
            this.updatingSectionData.setLayer(sectionPos, mutable);
            this.updatingSectionData.clearCache();
            this.changedSections.add(sectionPos);
            cir.setReturnValue(mutable);
        }
    }

    @Redirect(
            method = "initializeSection",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/lighting/LayerLightSectionStorage;markSectionAndNeighborsAsAffected(J)V"
            )
    )
    private void lumen$filterInitSectionNotifications(LayerLightSectionStorage<M> instance, long sectionPos) {
        if (this.lumen$suppressInitNotifications) {
            return;
        }
        // 服务端只在存在显式入队数据时精确通知本段，避免占位初始化向邻近区块扩散广播。
        if (this.chunkSource instanceof ServerChunkCache) {
            if (this.queuedSections.containsKey(sectionPos)) {
                this.sectionsAffectedByLightUpdates.add(sectionPos);
            }
            return;
        }
        this.markSectionAndNeighborsAsAffected(sectionPos);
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
        boolean queued = this.queuedSections.containsKey(sectionPos);
        boolean pendingRemoval = this.toRemove.contains(sectionPos);
        byte sectionState = this.sectionStates.get(sectionPos);
        DataLayer current = this.updatingSectionData.getLayer(sectionPos);
        boolean skyAboveData = false;
        boolean skyLightEnabled = false;
        DataLayer skyInheritedUpper = null;
        if (current == null && this.layer == LightLayer.SKY && !queued && !pendingRemoval) {
            skyLightEnabled = this.lightOnInSection(sectionPos);
            if (skyLightEnabled && this instanceof LumenSkySectionQuery skyQuery) {
                skyAboveData = skyQuery.lumen$isAboveUpdatingSkyData(sectionPos);
                if (!skyAboveData) {
                    int topY = skyQuery.lumen$getUpdatingSkyTopSectionY(SectionPos.getZeroNode(sectionPos));
                    int sx = SectionPos.x(sectionPos);
                    int sz = SectionPos.z(sectionPos);
                    for (int y = SectionPos.y(sectionPos) + 1; y < topY; y++) {
                        long upperPos = SectionPos.asLong(sx, y, sz);
                        if (this.queuedSections.containsKey(upperPos) || this.toRemove.contains(upperPos)) {
                            skyInheritedUpper = null;
                            break;
                        }
                        DataLayer upper = this.updatingSectionData.getLayer(upperPos);
                        if (upper != null) {
                            skyInheritedUpper = upper;
                            break;
                        }
                    }
                }
            }
        }
        return PublishedSectionMatcher.matchesPublished(
                this.layer, sectionState, queued, pendingRemoval, current, incoming,
                skyAboveData, skyLightEnabled, skyInheritedUpper);
    }

    @Override
    public void lumen$setSuppressInitNotifications(boolean suppress) {
        this.lumen$suppressInitNotifications = suppress;
    }
}
