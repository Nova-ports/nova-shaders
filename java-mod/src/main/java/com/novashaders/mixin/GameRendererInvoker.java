package com.novashaders.mixin;

import net.minecraft.resources.Identifier;

/**
 * Invoker surface implemented by {@link GameRendererMixin} so plain mod
 * code can call the private {@code GameRenderer.setPostEffect} — the
 * vanilla hook that loads a post chain by identifier and applies it to
 * the main render target every frame.
 */
public interface GameRendererInvoker {
    void novashaders$setPostEffect(Identifier id);
}
