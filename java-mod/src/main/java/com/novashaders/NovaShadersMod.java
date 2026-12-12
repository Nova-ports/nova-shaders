package com.novashaders;

import com.novashaders.gui.NovaShadersScreen;
import com.novashaders.nativebridge.RustNative;
import com.novashaders.pack.ShaderpackManager;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client entrypoint. Wires together: config, the native Rust core (or its
 * Java fallback), scale manager, HUD and the F6 mode-cycle keybind.
 */
public final class NovaShadersMod implements ClientModInitializer {

    public static final String MOD_ID = "novashaders";
    public static final Logger LOGGER = LoggerFactory.getLogger("NovaShaders");

    private static KeyMapping cycleKey;
    private static KeyMapping cyclePackKey;
    private static KeyMapping openGuiKey;

    @Override
    public void onInitializeClient() {
        var gameDir = FabricLoader.getInstance().getGameDir();
        ModConfig config = ModConfig.load(gameDir);

        boolean nativeOk = RustNative.init(gameDir);
        LOGGER.info("NovaShaders {} (native core {}, governor: {})",
                FabricLoader.getInstance().getModContainer(MOD_ID)
                        .map(c -> c.getMetadata().getVersion().getFriendlyString())
                        .orElse("?"),
                nativeOk ? RustNative.version() : "unavailable",
                nativeOk ? "Rust" : "Java fallback");

        ScaleManager.init(config, gameDir);
        ShaderpackManager.init(gameDir);

        HudElementRegistry.addLast(
                Identifier.fromNamespaceAndPath(MOD_ID, "hud"),
                new NovaShadersHud());

        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(MOD_ID, "main"));
        // Vanilla KeyMapping self-registers in its constructor (MAP/ALL);
        // Fabric's key-mapping helper is not needed for a single bind.
        cycleKey = new KeyMapping(
                "key.novashaders.cycle_mode", GLFW.GLFW_KEY_F6, category);
        cyclePackKey = new KeyMapping(
                "key.novashaders.cycle_pack", GLFW.GLFW_KEY_F7, category);
        openGuiKey = new KeyMapping(
                "key.novashaders.open_gui", GLFW.GLFW_KEY_F8, category);

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // One-shot: enable the config-named standalone pack once the
            // client (resource manager, shader manager) fully exists.
            ShaderpackManager.tryEnableConfigured(client);
            while (openGuiKey.consumeClick()) {
                if (client.screen instanceof NovaShadersScreen) {
                    client.setScreen(null);
                } else {
                    client.setScreen(new NovaShadersScreen(client.screen));
                }
            }
            while (cyclePackKey.consumeClick()) {
                String status = ShaderpackManager.cycleNext(client);
                if (client.player != null) {
                    client.player.sendSystemMessage(Component.literal(
                            "NovaShaders: шейдерпак — " + status));
                }
            }
            while (cycleKey.consumeClick()) {
                ModConfig.Mode mode = ScaleManager.cycleMode();
                if (client.player != null) {
                    client.player.sendSystemMessage(Component.literal(
                            "NovaShaders: режим " + mode.name().toLowerCase()
                                    + " · масштаб " + String.format(java.util.Locale.ROOT, "%.2f", ScaleManager.scale())
                                    + (RustNative.isAvailable() ? "" : " · Java-ядро (нет нативной либы)")));
                }
            }
        });
    }
}
