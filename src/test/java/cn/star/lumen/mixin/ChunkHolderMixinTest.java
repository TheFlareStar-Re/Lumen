package cn.star.lumen.mixin;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import sun.misc.Unsafe;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.BitSet;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;

class ChunkHolderMixinTest {
    private static final Unsafe UNSAFE = initUnsafe();
    private static final Field BLOCK_FILTER_FIELD = mixinField("blockChangedLightSectionFilter");
    private static final Field SKY_FILTER_FIELD = mixinField("skyChangedLightSectionFilter");
    private static final Field INITIAL_SENT_FIELD = mixinField("lumen$initialSentChunk");
    private static final Field AWAITING_FIELD = mixinField("lumen$awaitingInitialSend");
    private static final Method CLEAR_STALE_METHOD = mixinMethod("lumen$clearStaleInitialLightFilters", LevelChunk.class, CallbackInfo.class);
    private static final Method CLEAR_ON_DEMOTE_METHOD = mixinMethod("lumen$clearInitialSentChunkOnDemote", ChunkMap.class, Executor.class, CallbackInfo.class);

    @Test
    void recordedInitialSentChunkCanBeGarbageCollectedWhenUnreferenced() throws Exception {
        TestChunkHolder holder = new TestChunkHolder();
        WeakReference<LevelChunk> chunkRef = recordFreshChunk(holder);

        assertInstanceOf(WeakReference.class, INITIAL_SENT_FIELD.get(holder));
        assertTrue(awaitGc(chunkRef), "Recorded LevelChunk must be collectible without external strong references");

        CLEAR_STALE_METHOD.invoke(holder, null, new CallbackInfo("broadcastChanges", false));
        assertNull(INITIAL_SENT_FIELD.get(holder));
    }

    @Test
    void sameChunkSkipsRepeatedClearWhileNewChunkClearsBitSets() throws Exception {
        TestChunkHolder holder = new TestChunkHolder();
        LevelChunk chunkA = allocateLevelChunk();
        LevelChunk chunkB = allocateLevelChunk();

        holder.dirtyBoth(2);
        holder.lumen$onInitialFullChunkPacket(chunkA);
        assertTrue(holder.blockFilter.isEmpty());
        assertTrue(holder.skyFilter.isEmpty());

        holder.dirtyBoth(3);
        holder.lumen$onInitialFullChunkPacket(chunkA);
        assertFalse(holder.blockFilter.isEmpty());
        assertFalse(holder.skyFilter.isEmpty());

        holder.lumen$onInitialFullChunkPacket(chunkB);
        assertTrue(holder.blockFilter.isEmpty());
        assertTrue(holder.skyFilter.isEmpty());
        @SuppressWarnings("unchecked")
        WeakReference<LevelChunk> stored = (WeakReference<LevelChunk>) INITIAL_SENT_FIELD.get(holder);
        assertNotNull(stored);
        assertSame(chunkB, stored.get());
    }

    @Test
    void lifecycleHooksClearReferenceOnMismatchDemoteAndUnloadWithoutBreakingPreSendClear() throws Exception {
        TestChunkHolder holder = new TestChunkHolder();
        LevelChunk chunkA = allocateLevelChunk();
        LevelChunk chunkB = allocateLevelChunk();

        // 首次发包前 broadcastChanges 仍应清空过期光照位图并清理引用。
        holder.dirtyBoth(1);
        holder.lumen$markAwaitingInitialSend();
        CLEAR_STALE_METHOD.invoke(holder, chunkA, new CallbackInfo("broadcastChanges", false));
        assertTrue(holder.blockFilter.isEmpty());
        assertTrue(holder.skyFilter.isEmpty());
        assertFalse(AWAITING_FIELD.getBoolean(holder));
        assertNull(INITIAL_SENT_FIELD.get(holder));

        // !awaitingInitialSend 时同 chunk 保留引用，不匹配时清理引用。
        holder.lumen$onInitialFullChunkPacket(chunkA);
        CLEAR_STALE_METHOD.invoke(holder, chunkA, new CallbackInfo("broadcastChanges", false));
        assertNotNull(INITIAL_SENT_FIELD.get(holder));

        CLEAR_STALE_METHOD.invoke(holder, chunkB, new CallbackInfo("broadcastChanges", false));
        assertNull(INITIAL_SENT_FIELD.get(holder));

        // ticketLevel 32/33（BLOCK_TICKING/FULL）保留引用，降级至 34（INACCESSIBLE）及 45（UNLOADED）立即清理。
        holder.lumen$onInitialFullChunkPacket(chunkA);
        holder.lumen$markAwaitingInitialSend();
        holder.ticketLevel = 33;
        CLEAR_ON_DEMOTE_METHOD.invoke(holder, null, null, new CallbackInfo("updateFutures", false));
        assertNotNull(INITIAL_SENT_FIELD.get(holder));
        assertTrue(AWAITING_FIELD.getBoolean(holder));

        holder.ticketLevel = 32;
        CLEAR_ON_DEMOTE_METHOD.invoke(holder, null, null, new CallbackInfo("updateFutures", false));
        assertNotNull(INITIAL_SENT_FIELD.get(holder));

        holder.ticketLevel = 34;
        CLEAR_ON_DEMOTE_METHOD.invoke(holder, null, null, new CallbackInfo("updateFutures", false));
        assertNull(INITIAL_SENT_FIELD.get(holder));
        assertFalse(AWAITING_FIELD.getBoolean(holder));

        holder.lumen$onInitialFullChunkPacket(chunkA);
        holder.lumen$markAwaitingInitialSend();
        holder.ticketLevel = 45;
        CLEAR_ON_DEMOTE_METHOD.invoke(holder, null, null, new CallbackInfo("updateFutures", false));
        assertNull(INITIAL_SENT_FIELD.get(holder));
        assertFalse(AWAITING_FIELD.getBoolean(holder));

        // 模拟 ChunkMap.scheduleUnload 调用清理桥接方法。
        holder.lumen$onInitialFullChunkPacket(chunkB);
        holder.lumen$markAwaitingInitialSend();
        holder.lumen$clearInitialSendTracking();
        assertNull(INITIAL_SENT_FIELD.get(holder));
        assertFalse(AWAITING_FIELD.getBoolean(holder));
    }

    private static WeakReference<LevelChunk> recordFreshChunk(TestChunkHolder holder) throws Exception {
        LevelChunk chunk = allocateLevelChunk();
        WeakReference<LevelChunk> ref = new WeakReference<>(chunk);
        holder.lumen$onInitialFullChunkPacket(chunk);
        return ref;
    }

    private static boolean awaitGc(WeakReference<?> ref) throws InterruptedException {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (ref.get() != null && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(20L);
        }
        return ref.get() == null;
    }

    private static LevelChunk allocateLevelChunk() throws Exception {
        return (LevelChunk) UNSAFE.allocateInstance(LevelChunk.class);
    }

    private static Unsafe initUnsafe() {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (Unsafe) field.get(null);
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Field mixinField(String name) {
        try {
            Field field = ChunkHolderMixin.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Method mixinMethod(String name, Class<?>... params) {
        try {
            Method method = ChunkHolderMixin.class.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static final class TestChunkHolder extends ChunkHolderMixin {
        final BitSet blockFilter = new BitSet();
        final BitSet skyFilter = new BitSet();
        int ticketLevel = 31;

        TestChunkHolder() throws Exception {
            BLOCK_FILTER_FIELD.set(this, blockFilter);
            SKY_FILTER_FIELD.set(this, skyFilter);
        }

        void dirtyBoth(int index) {
            blockFilter.set(index);
            skyFilter.set(index);
        }

        @Override
        public int getTicketLevel() {
            return ticketLevel;
        }
    }
}
