package cn.star.lumen.mixin;

import cn.star.lumen.light.runtime.LumenChunkHolderBridge;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerChunkSender.class)
public abstract class PlayerChunkSenderMixin {
    @Inject(method = "sendChunk", at = @At("HEAD"))
    private static void lumen$clearLightFiltersOnInitialChunkPacket(ServerGamePacketListenerImpl packetListener,
                                                                   ServerLevel level,
                                                                   LevelChunk chunk,
                                                                   CallbackInfo ci) {
        ChunkHolder holder = level.getChunkSource().chunkMap.getVisibleChunkIfPresent(chunk.getPos().toLong());
        if (holder != null) {
            ((LumenChunkHolderBridge) holder).lumen$onInitialFullChunkPacket(chunk);
        }
    }
}
