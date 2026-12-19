package cn.star.lumen.mixin;

import cn.star.lumen.light.runtime.LumenChunkHolderBridge;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.annotation.Nullable;
import java.util.concurrent.CompletableFuture;

@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow
    @Nullable
    protected abstract ChunkHolder getVisibleChunkIfPresent(long chunkPos);

    @Inject(method = "prepareTickingChunk", at = @At("HEAD"))
    private void lumen$markAwaitingInitialChunkSend(ChunkHolder holder, CallbackInfoReturnable<?> cir) {
        ((LumenChunkHolderBridge) holder).lumen$markAwaitingInitialSend();
    }

    @Inject(method = "playerLoadedChunk", at = @At("HEAD"))
    private void lumen$clearLightFiltersOnInitialChunkPacket(ServerPlayer player,
                                                            MutableObject<ClientboundLevelChunkWithLightPacket> packetHolder,
                                                            LevelChunk chunk, CallbackInfo ci) {
        if (packetHolder.getValue() != null) {
            return;
        }
        ChunkHolder holder = this.getVisibleChunkIfPresent(chunk.getPos().toLong());
        if (holder != null) {
            ((LumenChunkHolderBridge) holder).lumen$onInitialFullChunkPacket(chunk);
        }
    }

    @Inject(method = "scheduleUnload", at = @At("HEAD"))
    private void lumen$clearInitialChunkSendOnUnload(long chunkPos, ChunkHolder holder, CallbackInfo ci) {
        ((LumenChunkHolderBridge) holder).lumen$clearInitialSendTracking();
    }
}
