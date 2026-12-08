package cn.star.lumen.mixin;

import cn.star.lumen.light.storage.UniformDataLayerBytes;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ChunkSerializer.class)
public abstract class ChunkSerializerMixin {
    // 均一 DataLayer 保存时直接返回共享只读常量表，避免触发 DataLayerMixin 展开并永久驻留 2KB 数组。
    @Redirect(
            method = "write",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/DataLayer;getData()[B"
            )
    )
    private static byte[] lumen$readDataLayerWithoutExpandingUniform(DataLayer layer) {
        if (layer.isDefinitelyHomogenous()) {
            return UniformDataLayerBytes.forLevel(layer.get(0, 0, 0));
        }
        return layer.getData();
    }

    @ModifyArg(
            method = "read",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;queueSectionData(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/SectionPos;Lnet/minecraft/world/level/chunk/DataLayer;)V"
            ),
            index = 2
    )
    private static DataLayer lumen$compactLoadedUniformDataLayer(DataLayer layer) {
        return UniformDataLayerBytes.compactIfUniform(layer);
    }
}
