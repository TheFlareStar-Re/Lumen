package cn.star.lumen.mixin;

import cn.star.lumen.light.engine.LumenServices;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.chunk.LightChunkGetter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheMixin {
    @Shadow
    @Final
    ThreadedLevelLightEngine lightEngine;

    @Inject(method = "tick", at = @At("TAIL"))
    private void lumen$tick(java.util.function.BooleanSupplier hasTimeLeft, boolean tickChunks, CallbackInfo ci) {
        long startedAt = LumenBenchmarkSupport.start();
        LumenServices.controller().tickRuntime(lightEngine, (LightChunkGetter) (Object) this);
        LumenBenchmarkSupport.recordSince("lumen.runtime_tick", startedAt);
    }
}
