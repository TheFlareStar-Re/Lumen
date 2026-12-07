package cn.star.lumen.mixin;

import net.minecraft.world.level.chunk.DataLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.annotation.Nullable;
import java.lang.invoke.VarHandle;
import java.util.Arrays;

@Mixin(DataLayer.class)
public abstract class DataLayerMixin {
    @Shadow
    @Nullable
    protected byte[] data;

    @Shadow
    private int defaultValue;

    @Inject(method = "getData", at = @At("HEAD"), cancellable = true)
    private void lumen$fillBeforePublish(CallbackInfoReturnable<byte[]> cir) {
        byte[] current = this.data;
        if (current != null) {
            cir.setReturnValue(current);
            return;
        }
        int value = this.defaultValue;
        if (value == 0) {
            return;
        }
        byte[] filled = new byte[DataLayer.SIZE];
        int nibble = value & 0xF;
        Arrays.fill(filled, (byte) (nibble | (nibble << 4)));
        // 确保填充完成后再发布数组引用，避免并发读或 COW copy 看到全 0 未填满的数组。
        VarHandle.releaseFence();
        this.data = filled;
        cir.setReturnValue(filled);
    }
}
