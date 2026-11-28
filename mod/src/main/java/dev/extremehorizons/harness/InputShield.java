package dev.extremehorizons.harness;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

/**
 * An invisible screen held open while a harness script runs in a world: the mouse is released and keys go nowhere,
 * so someone touching the test window cannot turn the camera or pause the game in the middle of a measurement. It
 * does not pause the game and draws nothing (no menu blur).
 */
final class InputShield extends Screen {
	InputShield() {
		super(Component.empty());
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public boolean shouldCloseOnEsc() {
		return false;
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		return true;
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
	}
}
