package cn.star.lumen.mixin;

import cn.star.lumen.config.LumenConfig;
import cn.star.lumen.light.engine.LumenServices;
import cn.star.lumen.light.engine.PublishedSectionLookup;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.runtime.LumenLightPublisher;
import cn.star.lumen.light.runtime.LumenRelightResult;
import cn.star.lumen.light.runtime.LumenSectionData;
import cn.star.lumen.light.runtime.PendingLightNotifications;
import cn.star.lumen.light.runtime.PendingVanillaLightTracker;
import cn.star.lumen.light.runtime.PublishCoalesceController;
import cn.star.lumen.light.storage.IncrementalSectionStorageSync;
import cn.star.lumen.light.storage.LumenIncrementalStorageBridge;
import cn.star.lumen.test.LumenBenchmarkSupport;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectList;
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
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

@Mixin(ThreadedLevelLightEngine.class)
public abstract class ThreadedLevelLightEngineMixin extends LevelLightEngine implements LumenLightPublisher {
    @Shadow
    @Final
    private ObjectList<?> lightTasks;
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
    private final ArrayList<LumenQueuedLightTask> lumen$publishBatch = new ArrayList<>(1000);
    @Unique
    private final PendingLightNotifications lumen$pendingLightNotifications = new PendingLightNotifications();
    @Unique
    private final PublishCoalesceController lumen$publishCoalescer = new PublishCoalesceController();
    @Unique
    private final PendingVanillaLightTracker lumen$pendingVanillaTracker = new PendingVanillaLightTracker();
    @Unique
    private final LongArrayFIFOQueue lumen$queuedVanillaTaskChunks = new LongArrayFIFOQueue(64);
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
        this.lumen$pendingVanillaTracker.clear();
        long action;
        synchronized (this.lumen$publishLock) {
            action = this.lumen$publishCoalescer.onClose(this.lumen$pendingLightTasks.size());
        }
        lumen$dispatchCoalesceAction(action, 0L);
    }

    @ModifyArgs(
            method = "addTask(IILjava/util/function/IntSupplier;Lnet/minecraft/server/level/ThreadedLevelLightEngine$TaskType;Ljava/lang/Runnable;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkTaskPriorityQueueSorter;message(Ljava/lang/Runnable;JLjava/util/function/IntSupplier;)Lnet/minecraft/server/level/ChunkTaskPriorityQueueSorter$Message;"
            )
    )
    private void lumen$trackVanillaTask(Args args) {
        Runnable original = args.get(0);
        long chunkKey = args.get(1);
        this.lumen$pendingVanillaTracker.onTaskQueued(chunkKey);
        args.set(0, (Runnable) () -> {
            // 同步执行 original 前入队，保证满 1000 触发的 runUpdate 返回时 FIFO 计数一致。
            int beforeTasks = this.lightTasks.size();
            this.lumen$queuedVanillaTaskChunks.enqueue(chunkKey);
            try {
                original.run();
            } catch (Throwable throwable) {
                if (this.lightTasks.size() == beforeTasks && !this.lumen$queuedVanillaTaskChunks.isEmpty()) {
                    this.lumen$queuedVanillaTaskChunks.dequeueLastLong();
                    this.lumen$pendingVanillaTracker.onTaskCompleted(chunkKey);
                }
                throw throwable;
            }
        });
    }

    @Inject(method = "runUpdate", at = @At("RETURN"))
    private void lumen$finishTrackedVanillaTasks(CallbackInfo ci) {
        int completed = this.lumen$queuedVanillaTaskChunks.size() - this.lightTasks.size();
        if (completed > 0) {
            this.lumen$pendingVanillaTracker.onTasksCompleted(this.lumen$queuedVanillaTaskChunks, completed);
        }
    }

    @Override
    public PublishedSectionLookup lumen$createRuntimePublishedLookup(RegionBounds bounds) {
        if (this.lumen$pendingVanillaTracker.hasPendingInBounds(bounds)) {
            return null;
        }
        LumenIncrementalStorageBridge blockBridge = lumen$storageBridge(LightLayer.BLOCK);
        LumenIncrementalStorageBridge skyBridge = lumen$storageBridge(LightLayer.SKY);
        IncrementalSectionStorageSync blockSync = blockBridge != null ? blockBridge.lumen$getIncrementalSync() : null;
        IncrementalSectionStorageSync skySync = skyBridge != null ? skyBridge.lumen$getIncrementalSync() : null;
        if ((blockSync == null || !blockSync.isIncrementalActive(blockBridge.lumen$getVisibleSectionData()))
                && (skySync == null || !skySync.isIncrementalActive(skyBridge.lumen$getVisibleSectionData()))) {
            return null;
        }
        long epochAtPrepare = this.lumen$pendingVanillaTracker.writeEpoch();
        return (layer, sectionPos) -> {
            if (this.lumen$pendingVanillaTracker.writeEpoch() != epochAtPrepare
                    && this.lumen$pendingVanillaTracker.hasPendingInBounds(bounds)) {
                return null;
            }
            LumenIncrementalStorageBridge bridge = layer == LightLayer.SKY ? skyBridge : blockBridge;
            IncrementalSectionStorageSync sync = layer == LightLayer.SKY ? skySync : blockSync;
            if (bridge == null || sync == null) {
                return null;
            }
            DataLayer visible = sync.getVisibleLayer(bridge.lumen$getVisibleSectionData(), sectionPos);
            return visible == IncrementalSectionStorageSync.FALLBACK_TO_VANILLA ? null : visible;
        };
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
        List<LumenSectionData> sections = result.sections();
        boolean canSkipUnchanged = expectedChunk != null && !sections.isEmpty();
        if (!sections.isEmpty() && !super.lightOnInSection(SectionPos.of(result.chunkPos(), 0))) {
            // 接管 lightChunk 后仍须启用原版光源，否则天空光缓冲段和回退更新会变黑。
            super.setLightEnabled(result.chunkPos(), true);
            canSkipUnchanged = false;
        }
        for (int i = 0, size = sections.size(); i < size; i++) {
            LumenSectionData section = sections.get(i);
            SectionPos sectionPos = section.sectionPos();
            if (canSkipUnchanged && lumen$isUnchangedRuntimeSection(section.layer(), sectionPos.asLong(), section.dataLayer())) {
                LumenBenchmarkSupport.count("lumen.publish_direct.skippedUnchanged");
                continue;
            }
            super.queueSectionData(section.layer(), sectionPos, section.dataLayer());
            super.updateSectionStatus(sectionPos, false);
            this.lumen$pendingLightNotifications.queueAffected(section.layer(), sectionPos);
        }
        LumenBenchmarkSupport.recordSince("lumen.publish_direct", startedAt);
        LumenBenchmarkSupport.count("lumen.publish_direct.sections", sections.size());
    }

    @Unique
    private boolean lumen$isUnchangedRuntimeSection(LightLayer layer, long sectionPos, DataLayer incoming) {
        LumenIncrementalStorageBridge blockBridge = lumen$storageBridge(LightLayer.BLOCK);
        if (blockBridge != null && !blockBridge.lumen$hasActiveSectionData(sectionPos)) {
            return false;
        }
        LumenIncrementalStorageBridge skyBridge = lumen$storageBridge(LightLayer.SKY);
        if (skyBridge != null && !skyBridge.lumen$hasActiveSectionData(sectionPos)) {
            return false;
        }
        LumenIncrementalStorageBridge targetBridge = layer == LightLayer.SKY ? skyBridge : blockBridge;
        return targetBridge != null && targetBridge.lumen$matchesPublishedSection(sectionPos, incoming);
    }

    @Unique
    private LumenIncrementalStorageBridge lumen$storageBridge(LightLayer layer) {
        LayerLightEventListener listener = super.getLayerListener(layer);
        if (listener instanceof LightEngineAccessor accessor) {
            LayerLightSectionStorage<?> storage = accessor.lumen$getStorage();
            if (storage instanceof LumenIncrementalStorageBridge bridge) {
                return bridge;
            }
        }
        return null;
    }

    @Unique
    private void lumen$notifyPublishedLightSections() {
        this.lumen$pendingLightNotifications.drain(this.lumen$chunkSource);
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
        ArrayList<LumenQueuedLightTask> batch = this.lumen$publishBatch;
        batch.clear();
        this.lumen$pendingLightNotifications.clear();
        synchronized (this.lumen$publishLock) {
            int count = Math.min(1000, this.lumen$pendingLightTasks.size());
            for (int index = 0; index < count; index++) {
                batch.add(this.lumen$pendingLightTasks.removeFirst());
            }
        }

        int batchSize = batch.size();
        try {
            for (int i = 0; i < batchSize; i++) {
                batch.get(i).runnable().run();
            }
            if (batchSize > 0) {
                super.runLightUpdates();
                lumen$notifyPublishedLightSections();
            }
            for (int i = 0; i < batchSize; i++) {
                CompletableFuture<Void> completion = batch.get(i).completion();
                if (completion != null) {
                    completion.complete(null);
                }
            }
            LumenBenchmarkSupport.recordSince("lumen.publish_batch.drain", startedAt);
            LumenBenchmarkSupport.count("lumen.publish_batch.tasks", batchSize);
        } catch (Throwable throwable) {
            for (int i = 0; i < batchSize; i++) {
                CompletableFuture<Void> completion = batch.get(i).completion();
                if (completion != null) {
                    completion.completeExceptionally(throwable);
                }
            }
            throw throwable;
        } finally {
            batch.clear();
            this.lumen$pendingLightNotifications.clear();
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
}
