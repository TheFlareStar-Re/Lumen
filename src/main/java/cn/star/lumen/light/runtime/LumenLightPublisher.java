package cn.star.lumen.light.runtime;

import net.minecraft.world.level.chunk.LightChunk;

public interface LumenLightPublisher {
    void lumen$publish(LumenRelightResult result, LightChunk expectedChunk);

    void lumen$publish(LumenRelightResult result, LightChunk expectedChunk, java.util.function.BooleanSupplier valid);

    java.util.concurrent.CompletableFuture<Void> lumen$publishTracked(LumenRelightResult result, LightChunk expectedChunk,
                                                                     java.util.function.BooleanSupplier valid);
}
