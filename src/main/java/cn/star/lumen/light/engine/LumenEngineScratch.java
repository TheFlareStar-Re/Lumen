package cn.star.lumen.light.engine;

import cn.star.lumen.light.util.IntBucketQueue;
import cn.star.lumen.light.util.IntRingQueue;

import java.util.BitSet;

final class LumenEngineScratch {
    private static final ThreadLocal<LumenEngineScratch> SCRATCH = ThreadLocal.withInitial(LumenEngineScratch::new);

    final IntBucketQueue lightQueue = new IntBucketQueue(16, 256, 2);
    final IntRingQueue removals = new IntRingQueue(512);
    final BitSet litSections = new BitSet();

    private LumenEngineScratch() {
    }

    static LumenEngineScratch get() {
        return SCRATCH.get();
    }
}
