package cn.star.lumen.mixin;

import cn.star.lumen.light.runtime.LumenChunkHolderBridge;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Inject(method = "prepareTickingChunk", at = @At("HEAD"))
    private void lumen$markAwaitingInitialChunkSend(ChunkHolder holder, CallbackInfoReturnable<?> cir) {
        ((LumenChunkHolderBridge) holder).lumen$markAwaitingInitialSend();
    }

    @Inject(method = "scheduleUnload", at = @At("HEAD"))
    private void lumen$clearInitialChunkSendOnUnload(long chunkPos, ChunkHolder holder, CallbackInfo ci) {
        ((LumenChunkHolderBridge) holder).lumen$clearInitialSendTracking();
    }
}
