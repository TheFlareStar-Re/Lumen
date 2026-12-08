package cn.star.lumen.mixin;

import cn.star.lumen.light.LumenBlockStateCache;
import net.minecraft.world.level.block.state.BlockBehaviour;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class BlockStateBaseMixin implements LumenBlockStateCache {
    @Unique
    private int lumen$cachedLightMaterial;

    @Override
    public int lumen$getLightMaterial() {
        return this.lumen$cachedLightMaterial;
    }

    @Override
    public void lumen$setLightMaterial(int encoded) {
        this.lumen$cachedLightMaterial = encoded;
    }
}
