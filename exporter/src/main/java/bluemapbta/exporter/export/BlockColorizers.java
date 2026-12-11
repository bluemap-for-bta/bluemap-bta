package bluemapbta.exporter.export;

import net.minecraft.client.render.block.color.BlockColor;
import net.minecraft.client.render.block.color.BlockColorCustom;
import net.minecraft.client.render.block.color.BlockColorLeavesOak;
import net.minecraft.client.render.block.color.BlockColorTallGrass;
import net.minecraft.client.render.colorizer.ColorMap;
import net.minecraft.client.render.colorizer.Colorizer;
import net.minecraft.client.render.colorizer.Colorizers;
import net.minecraft.client.render.texturepack.TexturePack;
import net.minecraft.core.world.Dimension;
import net.minecraft.core.world.season.Season;
import net.minecraft.core.world.season.Seasons;

import java.awt.image.BufferedImage;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Colour maps: which blocks are coloured by climate and season, their colours at the fake world, and the map files. */
final class BlockColorizers {

	private final List<String> warnings;
	private final Map<String, BufferedImage> images;

	/**
	 * @param warnings export warnings
	 * @param images   pack images by zip path; the colour maps are added here
	 */
	BlockColorizers(List<String> warnings, Map<String, BufferedImage> images) {
		this.warnings = warnings;
		this.images = images;
	}

	/**
	 * Tints of colorizer-based blocks (grass, leaves, water, ...): BTA loads its colormaps per dimension and season
	 * when a world loads, and the export may run at the title screen or in any world and season. So the summer
	 * overworld colormap is loaded here (the same file {@code Colorizer.setup} would pick) and sampled at the fake
	 * world's temperature and humidity; the game's own colorizers are never changed. It only decides which faces
	 * are tinted: the map colours these blocks with {@code @bta:} colours (climate and season).
	 */
	private final Map<Colorizer, Integer> summerColors = new HashMap<>();

	int summerColor(Colorizer colorizer) {
		return summerColors.computeIfAbsent(colorizer, c -> {
			for (String file : List.of("overworld_summer", "default")) {
				String path = "/assets/minecraft/textures/colormap/" + c.name + "/" + file + ".png";
				TexturePack pack = Colorizers.findTexturePackWithFile(Colorizers.mc, path);
				if (pack == null) continue;
				ColorMap map = Colorizers.loadColorData(pack, path);
				if (map == null) continue;
				return map.getColor(FakeWorld.TEMPERATURE, FakeWorld.HUMIDITY) & 0xFFFFFF;
			}
			warnings.add("no colormap for " + c.name);
			return -1;
		});
	}

	/** Colorizers some block is coloured with: their colour maps go into the pack. */
	private final Set<Colorizer> usedColorizers = new LinkedHashSet<>();

	/**
	 * The map's colour function for colorizer blocks ({@code @bta:<colorizer>[/<noise>]}): BlueMap colours them from
	 * the block's climate and the world's current season, like BTA. Null for other blocks (fixed colours).
	 */
	String colorFunction(BlockColor blockColor) {
		if (!(blockColor instanceof BlockColorCustom custom)) return null;
		if (blockColor instanceof BlockColorTallGrass) { // always the grass colour map, plus BTA's per-block noise
			usedColorizers.add(Colorizers.grass);
			return "@bta:" + Colorizers.grass.name + "/tallgrass";
		}
		usedColorizers.add(custom.colorizer);
		if (blockColor instanceof BlockColorLeavesOak) return "@bta:" + custom.colorizer.name + "/fall_leaves";
		return "@bta:" + custom.colorizer.name;
	}

	/**
	 * The colour maps of the used colorizers, as BTA finds them (the first texture pack that has the file): one per
	 * season, dimension and special world type, and the default. BlueMap picks one by the world it renders.
	 */
	void addColormapWork(Deque<Runnable> work) {
		Set<String> files = new LinkedHashSet<>(List.of("default", "hell", "winter"));
		for (Dimension dimension : Dimension.getDimensionList().values()) {
			files.add(dimension.languageKey.replace('.', '_').toLowerCase(Locale.ROOT));
		}
		for (Season season : Seasons.getAllSeasons()) {
			if (season != Seasons.NULL) files.add(season.getId().replace('.', '_').toLowerCase(Locale.ROOT));
		}
		for (Colorizer colorizer : usedColorizers) {
			for (String file : files) {
				work.add(() -> {
					String path = "/assets/minecraft/textures/colormap/" + colorizer.name + "/" + file + ".png";
					TexturePack pack = Colorizers.findTexturePackWithFile(Colorizers.mc, path);
					if (pack == null) return;
					ColorMap map = Colorizers.loadColorData(pack, path);
					if (map == null) return;
					BufferedImage image = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
					image.setRGB(0, 0, 256, 256, map.buffer, 0, 256);
					images.put("assets/minecraft/textures/colormap/" + colorizer.name + "/" + file + ".png", image);
				});
			}
		}
	}

}
