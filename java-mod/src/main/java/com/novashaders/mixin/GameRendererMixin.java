package com.novashaders.mixin;

import com.novashaders.ScaleManager;
import com.novashaders.api.GameRendererInvoker;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin implements GameRendererInvoker {

    @org.spongepowered.asm.mixin.gen.Invoker("setPostEffect")
    public abstract void novashaders$setPostEffect(Identifier id);

    /** Frame pacing: tail of render() runs once per presented frame. */
    @Inject(method = "render", at = @At("TAIL"))
    private void novashaders$onRenderTail(DeltaTracker deltaTracker, boolean bl, CallbackInfo ci) {
        ScaleManager.onFrameEnd();
    }

    /** Vanilla resize restores full window size; re-apply our scale after it. */
    @Inject(method = "resize", at = @At("TAIL"))
    private void novashaders$onResize(int width, int height, CallbackInfo ci) {
        ScaleManager.onWindowResized(width, height);
    }
}
