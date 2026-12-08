package cn.star.lumen.mixin;

import cn.star.lumen.light.storage.IncrementalSectionStorageSync;
import cn.star.lumen.light.storage.LumenIncrementalStorageBridge;
import cn.star.lumen.light.storage.LumenSkySectionQuery;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.lighting.SkyLightSectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SkyLightSectionStorage.class)
public abstract class SkyLightSectionStorageMixin implements LumenSkySectionQuery {
    @Shadow
    protected abstract boolean isAboveData(long sectionPos);

    @Shadow
    protected abstract int getTopSectionY(long columnNode);
    @Inject(method = "getLightValue(JZ)I", at = @At("HEAD"), cancellable = true)
    private void lumen$getVisibleSkyLightValue(long blockPos, boolean useUpdating, CallbackInfoReturnable<Integer> cir) {
        if (useUpdating) {
            return;
        }
        LumenIncrementalStorageBridge bridge = (LumenIncrementalStorageBridge) this;
        IncrementalSectionStorageSync sync = bridge.lumen$getIncrementalSync();
        if (sync != null) {
            int light = sync.getVisibleSkyLightValue(bridge.lumen$getVisibleSectionData(), blockPos);
            if (light >= 0) {
                cir.setReturnValue(light);
            }
        }
    }

    @Inject(method = "onNodeAdded", at = @At("TAIL"))
    private void lumen$onSkyNodeAdded(long sectionPos, CallbackInfo ci) {
        IncrementalSectionStorageSync sync = ((LumenIncrementalStorageBridge) this).lumen$getIncrementalSync();
        if (sync != null) {
            sync.markDirtySkyColumn(SectionPos.getZeroNode(sectionPos));
        }
    }

    @Inject(method = "onNodeRemoved", at = @At("TAIL"))
    private void lumen$onSkyNodeRemoved(long sectionPos, CallbackInfo ci) {
        IncrementalSectionStorageSync sync = ((LumenIncrementalStorageBridge) this).lumen$getIncrementalSync();
        if (sync != null) {
            sync.markDirtySkyColumn(SectionPos.getZeroNode(sectionPos));
        }
    }

    @Override
    public boolean lumen$isAboveUpdatingSkyData(long sectionPos) {
        return this.isAboveData(sectionPos);
    }

    @Override
    public int lumen$getUpdatingSkyTopSectionY(long columnNode) {
        return this.getTopSectionY(columnNode);
    }
}
