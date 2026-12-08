package cn.star.lumen.mixin;

import cn.star.lumen.light.storage.UniformDataLayerBytes;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.world.level.chunk.DataLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ClientboundLightUpdatePacketData.class)
public abstract class ClientboundLightUpdatePacketDataMixin {
    // 发包路径仅只读序列化 byte[]，均一 DataLayer 直接跳过 copy() 并复用共享常量表。
    @Redirect(
            method = "prepareSectionData",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/DataLayer;copy()Lnet/minecraft/world/level/chunk/DataLayer;"
            )
    )
    private DataLayer lumen$skipCopyingUniformDataLayer(DataLayer layer) {
        return layer.isDefinitelyHomogenous() ? layer : layer.copy();
    }

    @Redirect(
            method = "prepareSectionData",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/DataLayer;getData()[B"
            )
    )
    private byte[] lumen$readUniformDataLayerBytes(DataLayer layer) {
        if (layer.isDefinitelyHomogenous()) {
            return UniformDataLayerBytes.forLevel(layer.get(0, 0, 0));
        }
        return layer.getData();
    }
}
