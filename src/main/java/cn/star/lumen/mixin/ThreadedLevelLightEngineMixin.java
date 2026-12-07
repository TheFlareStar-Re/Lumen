package cn.star.lumen.mixin;

import cn.star.lumen.config.LumenConfig;
import cn.star.lumen.light.engine.LumenServices;
import cn.star.lumen.light.runtime.LumenLightPublisher;
import cn.star.lumen.light.runtime.LumenRelightResult;
import cn.star.lumen.light.runtime.LumenSectionData;
import cn.star.lumen.light.runtime.PublishCoalesceController;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskPriorityQueueSorter;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.thread.ProcessorMailbox;
import net.minecraft.util.thread.ProcessorHandle;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

@Mixin(ThreadedLevelLightEngine.class)
public abstract class ThreadedLevelLightEngineMixin extends LevelLightEngine implements LumenLightPublisher {
    @Unique
    private LightChunkGetter lumen$chunkSource;
    @Unique
    private ChunkMap lumen$chunkMap;
    @Unique
    private ProcessorMailbox<Runnable> lumen$taskMailbox;
    @Unique
    private ProcessorHandle<ChunkTaskPriorityQueueSorter.Message<Runnable>> lumen$sorterMailbox;
    @Unique
    private final Object lumen$publishLock = new Object();
    @Unique
    private final Deque<LumenQueuedLightTask> lumen$pendingLightTasks = new ArrayDeque<>();
    @Unique
    private final ArrayDeque<LumenQueuedLightTask> lumen$publishBatch = new ArrayDeque<>(1000);
    @Unique
    private final ArrayDeque<LumenLightNotification> lumen$pendingLightNotifications = new ArrayDeque<>(1000);
    @Unique
    private final HashSet<LumenLightNotification> lumen$pendingLightNotificationKeys = new HashSet<>(1000);
    @Unique
    private final PublishCoalesceController lumen$publishCoalescer = new PublishCoalesceController();
    @Unique
    private final ThreadLocal<Long> lumen$checkBlockStartedAt = new ThreadLocal<>();

    protected ThreadedLevelLightEngineMixin(LightChunkGetter chunkSource, boolean hasBlockLight, boolean hasSkyLight) {
        super(chunkSource, hasBlockLight, hasSkyLight);
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void lumen$init(LightChunkGetter chunkSource, net.minecraft.server.level.ChunkMap chunkMap, boolean hasSkyLight,
                            net.minecraft.util.thread.ProcessorMailbox<Runnable> taskMailbox,
                            net.minecraft.util.thread.ProcessorHandle<net.minecraft.server.level.ChunkTaskPriorityQueueSorter.Message<Runnable>> sorterMailbox,
                            CallbackInfo ci) {
        this.lumen$chunkSource = chunkSource;
        this.lumen$chunkMap = chunkMap;
        this.lumen$taskMailbox = taskMailbox;
        this.lumen$sorterMailbox = sorterMailbox;
    }

    @Inject(method = "lightChunk", at = @At("HEAD"), cancellable = true)
    private void lumen$lightChunk(ChunkAccess chunk, boolean trustEdges, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        if (!LumenServices.controller().shouldHandleWorldgen(lumen$chunkSource, chunk)) {
            return;
        }

        long startedAt = LumenBenchmarkSupport.start();
        ChunkPos chunkPos = chunk.getPos();
        CompletableFuture<LumenRelightResult> computed = LumenServices.controller()
                .relightChunkAsync(lumen$chunkSource, chunk, trustEdges);
        if (computed == null) {
            return;
        }
        chunk.setLightCorrect(false);
        CompletableFuture<ChunkAccess> future = computed.thenCompose(result -> {
                    LumenBenchmarkSupport.recordSince("lumen.light_chunk.compute", startedAt);
                    long publishStartedAt = LumenBenchmarkSupport.start();
                    CompletableFuture<Void> published = lumen$publishAsync(result, chunkPos.x, chunkPos.z);
                    return published.thenApply(ignored -> {
                        LumenBenchmarkSupport.recordSince("lumen.light_chunk.publish_wait", publishStartedAt);
                        chunk.setLightCorrect(true);
                        LumenBenchmarkSupport.recordSince("lumen.light_chunk", startedAt);
                        return chunk;
                    });
                })
                .whenComplete((ignored, throwable) -> ((ChunkMapAccessor) this.lumen$chunkMap).lumen$releaseLightTicket(chunkPos));
        cir.setReturnValue(future);
    }

    @Inject(method = "checkBlock", at = @At("HEAD"), cancellable = true)
    private void lumen$checkBlock(BlockPos pos, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        lumen$checkBlockStartedAt.remove();
        if (!LumenServices.controller().enqueueLightCheck(lumen$chunkSource, pos)) {
            if (LumenBenchmarkSupport.enabled()) {
                lumen$checkBlockStartedAt.set(LumenBenchmarkSupport.start());
            }
            return;
        }

        long startedAt = LumenBenchmarkSupport.start();
        LumenBenchmarkSupport.recordSince("lumen.check_block", startedAt);
        ci.cancel();
    }

    @Inject(method = "checkBlock", at = @At("RETURN"))
    private void lumen$finishVanillaCheckBlock(BlockPos pos, CallbackInfo ci) {
        Long startedAt = lumen$checkBlockStartedAt.get();
        if (startedAt != null) {
            LumenBenchmarkSupport.recordSince("engine.check_block", startedAt);
        }
        lumen$checkBlockStartedAt.remove();
    }

    @Override
    public void lumen$publish(LumenRelightResult result, LightChunk expectedChunk) {
        lumen$publish(result, expectedChunk, () -> true);
    }

    @Override
    public void lumen$publish(LumenRelightResult result, LightChunk expectedChunk, java.util.function.BooleanSupplier valid) {
        lumen$publishTracked(result, expectedChunk, valid);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void lumen$onClose(CallbackInfo ci) {
        long action;
        synchronized (this.lumen$publishLock) {
            action = this.lumen$publishCoalescer.onClose(this.lumen$pendingLightTasks.size());
        }
        lumen$dispatchCoalesceAction(action, 0L);
    }

    @Override
    public CompletableFuture<Void> lumen$publishTracked(LumenRelightResult result, LightChunk expectedChunk,
                                                       java.util.function.BooleanSupplier valid) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        this.lumen$taskMailbox.tell(() -> {
            long coalesceNanos = LumenConfig.publishCoalesceNanos;
            long action;
            synchronized (this.lumen$publishLock) {
                this.lumen$pendingLightTasks.addLast(new LumenQueuedLightTask(
                        () -> {
                            if (valid.getAsBoolean()) {
                                lumen$publishDirect(result, expectedChunk);
                            }
                        }, completion));
                action = this.lumen$publishCoalescer.onTasksQueued(
                        this.lumen$pendingLightTasks.size(), coalesceNanos, LumenConfig.publishFlushThreshold);
            }
            lumen$dispatchCoalesceAction(action, coalesceNanos);
        });
        return completion;
    }

    @Unique
    private CompletableFuture<Void> lumen$publishAsync(LumenRelightResult result, int chunkX, int chunkZ) {
        return lumen$addPostTask(chunkX, chunkZ, () -> lumen$publishDirect(result, null));
    }

    @Unique
    private void lumen$publishDirect(LumenRelightResult result, LightChunk expectedChunk) {
        if (expectedChunk != null) {
            ChunkPos chunkPos = result.chunkPos();
            if (this.lumen$chunkSource.getChunkForLighting(chunkPos.x, chunkPos.z) != expectedChunk) {
                LumenBenchmarkSupport.count("lumen.runtime.commit.staleChunk");
                return;
            }
        }
        long startedAt = LumenBenchmarkSupport.start();
        if (!result.sections().isEmpty() && !super.lightOnInSection(SectionPos.of(result.chunkPos(), 0))) {
            // 接管 lightChunk 后仍须启用原版光源，否则天空光缓冲段和回退更新会变黑。
            super.setLightEnabled(result.chunkPos(), true);
        }
        for (LumenSectionData section : result.sections()) {
            super.queueSectionData(section.layer(), section.sectionPos(), section.dataLayer());
            super.updateSectionStatus(section.sectionPos(), false);
            lumen$queueAffectedLightNotifications(section.layer(), section.sectionPos());
        }
        LumenBenchmarkSupport.recordSince("lumen.publish_direct", startedAt);
        LumenBenchmarkSupport.count("lumen.publish_direct.sections", result.sections().size());
    }

    @Unique
    private void lumen$notifyPublishedLightSections() {
        ArrayDeque<LumenLightNotification> notifications = this.lumen$pendingLightNotifications;
        while (!notifications.isEmpty()) {
            LumenLightNotification notification = notifications.removeFirst();
            this.lumen$chunkSource.onLightUpdate(notification.layer(), SectionPos.of(notification.sectionPos()));
        }
        this.lumen$pendingLightNotificationKeys.clear();
    }

    @Unique
    private void lumen$queueAffectedLightNotifications(LightLayer layer, SectionPos sectionPos) {
        for (int offsetX = -1; offsetX <= 1; offsetX++) {
            for (int offsetY = -1; offsetY <= 1; offsetY++) {
                for (int offsetZ = -1; offsetZ <= 1; offsetZ++) {
                    lumen$queueLightNotification(layer, SectionPos.of(
                            sectionPos.x() + offsetX,
                            sectionPos.y() + offsetY,
                            sectionPos.z() + offsetZ
                    ));
                }
            }
        }
    }

    @Unique
    private void lumen$queueLightNotification(LightLayer layer, SectionPos sectionPos) {
        LumenLightNotification notification = new LumenLightNotification(layer, sectionPos.asLong());
        if (this.lumen$pendingLightNotificationKeys.add(notification)) {
            this.lumen$pendingLightNotifications.addLast(notification);
        }
    }

    @Unique
    private void lumen$addPreTask(int chunkX, int chunkZ, Runnable task) {
        lumen$enqueueLightTask(chunkX, chunkZ, lumen$queueLevel(chunkX, chunkZ), task, null);
    }

    @Unique
    private CompletableFuture<Void> lumen$addPostTask(int chunkX, int chunkZ, Runnable preTask) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        lumen$enqueueLightTask(chunkX, chunkZ, lumen$queueLevel(chunkX, chunkZ), preTask, future);
        return future;
    }

    @Unique
    private IntSupplier lumen$queueLevel(int chunkX, int chunkZ) {
        return ((ChunkMapAccessor) this.lumen$chunkMap).lumen$getChunkQueueLevel(ChunkPos.asLong(chunkX, chunkZ));
    }

    @Unique
    private void lumen$enqueueLightTask(int chunkX, int chunkZ, IntSupplier queueLevel, Runnable preTask, CompletableFuture<Void> completion) {
        this.lumen$sorterMailbox.tell(ChunkTaskPriorityQueueSorter.message(() -> {
            long coalesceNanos = LumenConfig.publishCoalesceNanos;
            long action;
            synchronized (this.lumen$publishLock) {
                this.lumen$pendingLightTasks.addLast(new LumenQueuedLightTask(preTask, completion));
                LumenBenchmarkSupport.count("lumen.publish_batch.queued");
                action = this.lumen$publishCoalescer.onTasksQueued(
                        this.lumen$pendingLightTasks.size(), coalesceNanos, LumenConfig.publishFlushThreshold);
            }
            lumen$dispatchCoalesceAction(action, coalesceNanos);
        }, ChunkPos.asLong(chunkX, chunkZ), queueLevel));
    }

    @Unique
    private void lumen$dispatchCoalesceAction(long action, long coalesceNanos) {
        if (action == PublishCoalesceController.ACTION_NONE || this.lumen$taskMailbox == null) {
            return;
        }
        if (action == PublishCoalesceController.ACTION_IMMEDIATE) {
            this.lumen$taskMailbox.tell(this::lumen$drainQueuedLightTasks);
            return;
        }
        CompletableFuture.delayedExecutor(coalesceNanos, TimeUnit.NANOSECONDS).execute(() -> {
            if (this.lumen$publishCoalescer.tryFireDelayed(action)) {
                this.lumen$taskMailbox.tell(this::lumen$drainQueuedLightTasks);
            }
        });
    }

    @Unique
    private void lumen$drainQueuedLightTasks() {
        long startedAt = LumenBenchmarkSupport.start();
        ArrayDeque<LumenQueuedLightTask> batch = this.lumen$publishBatch;
        batch.clear();
        this.lumen$pendingLightNotifications.clear();
        this.lumen$pendingLightNotificationKeys.clear();
        synchronized (this.lumen$publishLock) {
            int count = Math.min(1000, this.lumen$pendingLightTasks.size());
            for (int index = 0; index < count; index++) {
                batch.add(this.lumen$pendingLightTasks.removeFirst());
            }
        }

        try {
            for (LumenQueuedLightTask task : batch) {
                task.runnable().run();
            }
            if (!batch.isEmpty()) {
                super.runLightUpdates();
                lumen$notifyPublishedLightSections();
            }
            for (LumenQueuedLightTask task : batch) {
                if (task.completion() != null) {
                    task.completion().complete(null);
                }
            }
            LumenBenchmarkSupport.recordSince("lumen.publish_batch.drain", startedAt);
            LumenBenchmarkSupport.count("lumen.publish_batch.tasks", batch.size());
        } catch (Throwable throwable) {
            for (LumenQueuedLightTask task : batch) {
                if (task.completion() != null) {
                    task.completion().completeExceptionally(throwable);
                }
            }
            throw throwable;
        } finally {
            batch.clear();
            this.lumen$pendingLightNotifications.clear();
            this.lumen$pendingLightNotificationKeys.clear();
            long coalesceNanos = LumenConfig.publishCoalesceNanos;
            long action;
            synchronized (this.lumen$publishLock) {
                action = this.lumen$publishCoalescer.onDrainFinished(
                        this.lumen$pendingLightTasks.size(), coalesceNanos, LumenConfig.publishFlushThreshold);
            }
            lumen$dispatchCoalesceAction(action, coalesceNanos);
        }
    }

    @Unique
    private record LumenQueuedLightTask(Runnable runnable, CompletableFuture<Void> completion) {
    }

    @Unique
    private record LumenLightNotification(LightLayer layer, long sectionPos) {
    }
}
