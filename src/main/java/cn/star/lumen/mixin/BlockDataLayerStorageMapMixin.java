package cn.star.lumen.mixin;

import cn.star.lumen.light.storage.LumenBlockStorageMapBridge;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(targets = "net.minecraft.world.level.lighting.BlockLightSectionStorage$BlockDataLayerStorageMap")
public abstract class BlockDataLayerStorageMapMixin implements LumenBlockStorageMapBridge {
}
