package cn.star.lumen.light.runtime;

import net.minecraft.world.level.chunk.LevelChunk;

public interface LumenChunkHolderBridge {
    void lumen$markAwaitingInitialSend();

    void lumen$onInitialFullChunkPacket(LevelChunk chunk);

    void lumen$clearInitialSendTracking();
}
