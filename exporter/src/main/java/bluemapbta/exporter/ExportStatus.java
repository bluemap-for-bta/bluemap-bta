package bluemapbta.exporter;

import net.minecraft.client.Minecraft;

/**
 * The export's status line in the top-right corner, on every screen (title screen, menus, in-game), drawn the way BTA
 * draws its own resource download progress: shadowed text on a translucent dark box.
 */
final class ExportStatus {

	private static final int BACKGROUND = 0xA0000000, TEXT = 0xFFFFFFFF;

	private ExportStatus() {}

	static void draw(Minecraft mc, String text) {
		if (text == null || mc.guiToasts == null || mc.font == null) return;
		int width = mc.font.stringWidth(text);
		int right = mc.resolution.getScaledWidthScreenCoords() - 2;
		mc.guiToasts.drawRect(right - width - 4, 2, right, 2 + 12, BACKGROUND);
		mc.guiToasts.drawStringShadow(mc.font, text, right - width - 2, 4, TEXT);
	}

}
