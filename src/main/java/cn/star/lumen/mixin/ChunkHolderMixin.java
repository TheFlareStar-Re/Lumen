package cn.star.lumen.mixin;

import cn.star.lumen.light.runtime.LumenChunkHolderBridge;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.ref.WeakReference;
import java.util.BitSet;
import java.util.concurrent.Executor;

@Mixin(ChunkHolder.class)
public abstract class ChunkHolderMixin implements LumenChunkHolderBridge {
    @Unique
    private static final int LUMEN$FULL_CHUNK_LEVEL = 33;

    @Shadow
    @Final
    private BitSet blockChangedLightSectionFilter;

    @Shadow
    @Final
    private BitSet skyChangedLightSectionFilter;

    @Shadow
    public abstract int getTicketLevel();

    @Unique
    private WeakReference<LevelChunk> lumen$initialSentChunk;

    @Unique
    private boolean lumen$awaitingInitialSend;

    @Unique
    private LevelChunk lumen$getInitialSentChunk() {
        WeakReference<LevelChunk> ref = this.lumen$initialSentChunk;
        if (ref == null) {
            return null;
        }
        LevelChunk sent = ref.get();
        if (sent == null) {
            this.lumen$initialSentChunk = null;
        }
        return sent;
    }

    @Unique
    private void lumen$clearInitialSentChunkRef() {
        WeakReference<LevelChunk> ref = this.lumen$initialSentChunk;
        if (ref != null) {
            ref.clear();
            this.lumen$initialSentChunk = null;
        }
    }

    @Override
    public void lumen$markAwaitingInitialSend() {
        this.lumen$awaitingInitialSend = true;
    }

    @Override
    public void lumen$clearInitialSendTracking() {
        this.lumen$awaitingInitialSend = false;
        this.lumen$clearInitialSentChunkRef();
    }

    @Override
    public void lumen$onInitialFullChunkPacket(LevelChunk chunk) {
        this.lumen$awaitingInitialSend = false;
        WeakReference<LevelChunk> ref = this.lumen$initialSentChunk;
        // 仅在该 LevelChunk 实例首次下发完整区块包时清脏，避免第二名玩家加入时清掉既有玩家的待广播更新。
        if (ref != null && ref.get() == chunk) {
            return;
        }
        if (ref != null) {
            ref.clear();
        }
        this.lumen$initialSentChunk = chunk != null ? new WeakReference<>(chunk) : null;
        if (!this.skyChangedLightSectionFilter.isEmpty() || !this.blockChangedLightSectionFilter.isEmpty()) {
            this.skyChangedLightSectionFilter.clear();
            this.blockChangedLightSectionFilter.clear();
            LumenBenchmarkSupport.count("lumen.chunk_holder.clearedOnInitialSend");
        }
    }

    @Inject(method = "broadcastChanges", at = @At("HEAD"))
    private void lumen$clearStaleInitialLightFilters(LevelChunk chunk, CallbackInfo ci) {
        LevelChunk sentChunk = this.lumen$getInitialSentChunk();
        if (!this.lumen$awaitingInitialSend) {
            if (sentChunk != null && sentChunk != chunk) {
                this.lumen$clearInitialSentChunkRef();
            }
            return;
        }
        if (sentChunk == chunk && chunk != null) {
            this.lumen$awaitingInitialSend = false;
            return;
        }
        this.lumen$clearInitialSentChunkRef();
        this.lumen$awaitingInitialSend = false;
        if (!this.skyChangedLightSectionFilter.isEmpty() || !this.blockChangedLightSectionFilter.isEmpty()) {
            this.skyChangedLightSectionFilter.clear();
            this.blockChangedLightSectionFilter.clear();
            LumenBenchmarkSupport.count("lumen.chunk_holder.clearedBeforeInitialSend");
        }
    }

    @Inject(method = "updateFutures", at = @At("TAIL"))
    private void lumen$clearInitialSentChunkOnDemote(ChunkMap chunkMap, Executor executor, CallbackInfo ci) {
        if (this.getTicketLevel() > LUMEN$FULL_CHUNK_LEVEL) {
            this.lumen$clearInitialSendTracking();
        }
    }
}
