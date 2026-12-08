package cn.star.lumen.mixin;

import cn.star.lumen.light.runtime.LumenChunkHolderBridge;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.BitSet;

@Mixin(ChunkHolder.class)
public abstract class ChunkHolderMixin implements LumenChunkHolderBridge {
    @Shadow
    @Final
    private BitSet blockChangedLightSectionFilter;

    @Shadow
    @Final
    private BitSet skyChangedLightSectionFilter;

    @Unique
    private LevelChunk lumen$initialSentChunk;

    @Unique
    private boolean lumen$awaitingInitialSend;

    @Override
    public void lumen$markAwaitingInitialSend() {
        this.lumen$awaitingInitialSend = true;
    }

    @Override
    public void lumen$onInitialFullChunkPacket(LevelChunk chunk) {
        this.lumen$awaitingInitialSend = false;
        // 仅在该 LevelChunk 实例首次下发完整区块包时清脏，避免第二名玩家加入时清掉既有玩家的待广播更新。
        if (this.lumen$initialSentChunk == chunk) {
            return;
        }
        this.lumen$initialSentChunk = chunk;
        if (!this.skyChangedLightSectionFilter.isEmpty() || !this.blockChangedLightSectionFilter.isEmpty()) {
            this.skyChangedLightSectionFilter.clear();
            this.blockChangedLightSectionFilter.clear();
            LumenBenchmarkSupport.count("lumen.chunk_holder.clearedOnInitialSend");
        }
    }

    @Inject(method = "broadcastChanges", at = @At("HEAD"))
    private void lumen$clearStaleInitialLightFilters(LevelChunk chunk, CallbackInfo ci) {
        if (!this.lumen$awaitingInitialSend || this.lumen$initialSentChunk == chunk) {
            return;
        }
        this.lumen$awaitingInitialSend = false;
        if (!this.skyChangedLightSectionFilter.isEmpty() || !this.blockChangedLightSectionFilter.isEmpty()) {
            this.skyChangedLightSectionFilter.clear();
            this.blockChangedLightSectionFilter.clear();
            LumenBenchmarkSupport.count("lumen.chunk_holder.clearedBeforeInitialSend");
        }
    }
}
