package dev.extremehorizons.ui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.extremehorizons.core.EhConfig;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

/** F6: LODs on/off. F7: Extreme Horizons settings. J: bug capture (BugCapture). (Rebindable in Controls.) */
public final class EhKeys {
	private static KeyMapping toggle;
	private static KeyMapping settings;
	private static KeyMapping capture;

	private EhKeys() {
	}

	public static void register() {
		KeyMapping.Category cat = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("extremehorizons", "main"));
		toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.extremehorizons.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F6, cat));
		settings = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.extremehorizons.settings", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F7, cat));
		capture = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.extremehorizons.capture", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, cat));
		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			while (toggle.consumeClick()) {
				boolean on = !EhConfig.get().enabled;
				EhConfig.get().set("enabled", Boolean.toString(on));
				EhConfig.get().save();
				EhCommands.applySideEffects("enabled");
				if (mc.player != null) {
					mc.gui.setOverlayMessage(Component.translatable(on ? "extremehorizons.on" : "extremehorizons.off"), false);
				}
			}
			while (settings.consumeClick()) {
				mc.setScreen(new EhSettingsScreen(mc.screen));
			}
			while (capture.consumeClick()) {
				BugCapture.start(mc);
			}
			BugCapture.tick(mc);
		});
	}
}
