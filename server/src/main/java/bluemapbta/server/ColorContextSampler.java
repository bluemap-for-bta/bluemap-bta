package bluemapbta.server;

import de.bluecolored.bluemap.common.plugin.BtaColorContexts;
import de.bluecolored.bluemap.core.map.hires.block.color.BtaColorizerCalculator;
import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.world.bta.BtaColorContext;
import net.minecraft.core.world.noise.ImprovedPerlinNoise;
import net.minecraft.core.world.season.Season;
import net.minecraft.core.world.season.Seasons;
import net.minecraft.core.world.type.WorldType;
import net.minecraft.core.world.type.WorldTypes;
import net.minecraft.core.world.type.tag.WorldTypeTags;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.WorldServer;

import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Feeds BTA's colour inputs (season, world type, noise) to BlueMap's colour calculation. BTA's worlds may only be
 * read on the server thread, so they are sampled there and BlueMap's threads read the samples.
 */
final class ColorContextSampler {

	/** BTA's colour noise for tall grass and autumn oak leaves (same seed as BTA's block colours). */
	private static final ImprovedPerlinNoise COLOR_NOISE = new ImprovedPerlinNoise(new Random(0L));
	private static final int SAMPLE_INTERVAL_TICKS = 20;

	/** The worlds' colour contexts by dimension. */
	private final Map<Key, BtaColorContext> colorContexts = new ConcurrentHashMap<>();
	private int ticksSinceColorContextSample = 0;

	/** Makes BlueMap's colour calculation use the samples and BTA's noise. */
	void install() {
		BtaColorContexts.setProvider(colorContexts::get);
		BtaColorizerCalculator.setNoise(COLOR_NOISE::getValue);
	}

	/** Counts a server tick; true when it is time to {@link #sample}. */
	boolean tickDue() {
		if (++ticksSinceColorContextSample < SAMPLE_INTERVAL_TICKS) return false;
		ticksSinceColorContextSample = 0;
		return true;
	}

	/**
	 * Reads what decides each world's colour maps, like BTA's {@code Colorizer}: the current season, the special
	 * overworld types with their own maps (hell, winter), the dimension, and whether it's a retro world type.
	 */
	void sample(MinecraftServer server) {
		if (server.dimensionWorlds == null) return;
		for (WorldServer world : server.dimensionWorlds.values()) {
			Season current = world.getSeasonManager() == null ? null : world.getSeasonManager().getCurrentSeason();
			String season = current == null || current == Seasons.NULL ? null : normalize(current.getId());
			WorldType type = world.getWorldType();
			String worldType = type == WorldTypes.OVERWORLD_HELL ? "hell" : type == WorldTypes.OVERWORLD_WINTER ? "winter" : null;
			String dimension = normalize(world.dimension.languageKey);
			boolean retro = type != null && type.hasTag(WorldTypeTags.RETRO);

			Key key = BtaServerWorld.dimensionKey(world.dimension.languageKey);
			BtaColorContext sampled = new BtaColorContext(season, worldType, dimension, retro);
			if (!sampled.equals(colorContexts.get(key))) colorContexts.put(key, sampled);
		}
	}

	/** BTA's ids as colour map file names. */
	private static String normalize(String id) {
		return id.replace('.', '_').toLowerCase(Locale.ROOT);
	}

}
