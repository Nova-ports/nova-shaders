package com.novashaders.api;

import net.minecraft.resources.Identifier;

/**
 * Invoker surface implemented by the GameRenderer mixin so plain mod code
 * can call the private {@code GameRenderer.setPostEffect} — the vanilla
 * hook that loads a post chain by identifier and applies it to the main
 * render target every frame.
 *
 * <p>Lives outside the mixin package on purpose: Mixin forbids referencing
 * classes that live in a declared mixin package from regular code
 * ({@code IllegalClassLoadError}), which crashed startup when this type
 * sat in {@code com.novashaders.mixin}.</p>
 */
public interface GameRendererInvoker {
    void novashaders$setPostEffect(Identifier id);
}
