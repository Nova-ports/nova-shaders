package com.novashaders.mixin;

import com.novashaders.gui.NovaShadersScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Renderable;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Adds the "Nova Shaders…" button to vanilla Video Settings (bottom-left,
 * mirroring where Iris puts its shaderpack button). Opens our standalone
 * pack picker / settings screen and returns here on close.
 */
@Mixin(VideoSettingsScreen.class)
public abstract class VideoSettingsMixin {

    @Shadow
    public int width;

    @Shadow
    public int height;

    @Shadow
    public abstract <T extends GuiEventListener & Renderable & NarratableEntry> T addRenderableWidget(T widget);

    @Inject(method = "addOptions", at = @At("TAIL"))
    private void novashaders$addButton(CallbackInfo ci) {
        try {
            // Guard against duplicates on repeated init/rebuild cycles.
            Screen self = (Screen) (Object) this;
            for (var child : self.children()) {
                if (child instanceof Button b && b.getMessage().getString().startsWith("Nova Shaders")) {
                    return;
                }
            }
            Minecraft mc = Minecraft.getInstance();
            Button button = Button.builder(
                            Component.literal("Nova Shaders…"),
                            btn -> mc.setScreen(new NovaShadersScreen(self)))
                    .bounds(10, Math.max(10, height - 28), 130, 20)
                    .build();
            addRenderableWidget(button);
        } catch (Throwable t) {
            // A broken extra button must never break Video Settings itself.
            com.novashaders.NovaShadersMod.LOGGER.warn(
                    "NovaShaders: could not add Video Settings button: {}", t.toString());
        }
    }
}
