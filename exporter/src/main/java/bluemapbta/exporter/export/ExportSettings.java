package bluemapbta.exporter.export;

import net.minecraft.client.option.GameSettings;
import net.minecraft.client.option.enums.LeavesQuality;
import net.minecraft.core.block.Block;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * What the export draws with, whatever the player's game is set to, while export work runs (see
 * {@link PackExporter#step}); the Leaves Quality setting is put back in between, so the player's own game is unchanged.
 * <ul>
 * <li>Fancy leaves: they look better on a map, and the pack doesn't depend on the Leaves Quality setting.</li>
 * <li>Retro world types: a block model asks BTA's {@code BlockModel.isRetro()} (the world's type is a retro one) to
 * draw the old look (the Aether's dungeon doors; BTA 8.0.1's own retro looks are blocks of their own).
 * At the title screen there is no world, and while playing it's whatever world the player is in: the export answers
 * it itself. Normally "no"; blocks that asked are noted, and drawn again with "yes" for retro worlds' own looks
 * (see {@link PackExporter}).</li>
 * </ul>
 */
public final class ExportSettings {

	private ExportSettings() {}

	/** True while export work runs: {@code isRetro()} is answered by {@link #retroWorld} and its askers noted. */
	private static boolean active;
	/** The answer to {@code isRetro()} while active. */
	static boolean retroWorld;
	/** Blocks whose model asked {@code isRetro()} while the export drew them (main thread only). */
	static final Set<Block<?>> blocksAskedIfRetro = new LinkedHashSet<>();

	private static LeavesQuality savedLeaves;

	static void apply() {
		active = true;
		savedLeaves = GameSettings.LEAVES_QUALITY.value;
		// the field, not set(): its change callbacks would rebuild the player's world
		GameSettings.LEAVES_QUALITY.value = LeavesQuality.FANCY;
	}

	static void restore() {
		GameSettings.LEAVES_QUALITY.value = savedLeaves;
		active = false;
	}

	/** Called from {@code BlockModel.isRetro()}: the export's answer, or null outside export work (the game's own). */
	public static Boolean answerIsRetro(Block<?> block) {
		if (!active) return null;
		if (block != null) blocksAskedIfRetro.add(block);
		return retroWorld;
	}

}
