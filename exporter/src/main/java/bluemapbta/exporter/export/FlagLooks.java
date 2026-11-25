package bluemapbta.exporter.export;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.nbt.tags.CompoundTag;
import net.minecraft.core.block.Block;

/**
 * Layer 3: pixel images from saved data (flag patterns): the surfaces the image is drawn on, and the colour of each
 * dye as it looks on the cloth. Main thread only.
 */
final class FlagLooks {

	private final BlockEntityLooks looks;

	FlagLooks(BlockEntityLooks looks) {
		this.looks = looks;
	}

	/**
	 * A pixel image saved with the block, drawn on a surface of its look (a flag's pattern on its cloth): the
	 * surfaces are the quads drawn with the image's texture, recorded for each value of {@code switchKey} (the flag's
	 * mirroring).
	 */
	record PixelsDeclaration(String key, int width, int height, String switchKey) {}

	static PixelsDeclaration pixels(Block<?> block) {
		if (block.entitySupplier == null) return null;
		if (!(block.entitySupplier.get() instanceof net.minecraft.core.block.entity.TileEntityFlag)) return null;
		return new PixelsDeclaration("Colors", net.minecraft.core.block.entity.TileEntityFlag.CANVAS_WIDTH,
				net.minecraft.core.block.entity.TileEntityFlag.CANVAS_HEIGHT, "Flip");
	}

	/**
	 * The surfaces the image is drawn on (quads drawn with a texture BTA generated, i.e. not loaded from a file), as
	 * {@code {"corners": [[x, y, z, u, v] x4]}} in block units, texture coordinates 0-1.
	 */
	JsonArray pixelSurfaces(Block<?> block, int meta, CompoundTag saved) {
		JsonArray out = new JsonArray();
		for (BlockEntityRecorder.Quad q : looks.record(block, meta, saved)) {
			if (!q.texture().startsWith("gl:")) continue;
			JsonArray corners = new JsonArray();
			for (int c = 0; c < 4; c++) {
				JsonArray v = new JsonArray();
				for (int k = 0; k < 3; k++) v.add(BlockEntityLooks.round(q.xyz()[c * 3 + k]));
				v.add(BlockEntityLooks.round(q.uv()[c * 2]));
				v.add(BlockEntityLooks.round(q.uv()[c * 2 + 1]));
				corners.add(v);
			}
			JsonObject surface = new JsonObject();
			surface.add("corners", corners);
			out.add(surface);
		}
		return out;
	}

	/**
	 * A flag pixel's colour by dye damage: BTA's flag colour, as it looks blended onto the white cloth (the pattern
	 * is drawn with ONE_MINUS_SRC_COLOR, SRC_COLOR: c (1 - c) + cloth c, i.e. c (2 - c) on white).
	 */
	static JsonArray flagColors() {
		JsonArray out = new JsonArray();
		for (int d = 0; d < 16; d++) {
			int argb = net.minecraft.client.util.helper.Colors.allFlagColors[net.minecraft.core.net.command.TextFormatting.get(15 - d).id].getARGB();
			int rgb = 0;
			for (int shift = 16; shift >= 0; shift -= 8) {
				double c = (argb >> shift & 0xFF) / 255.0;
				rgb |= BlockEntityLooks.channel(c * (2 - c)) << shift;
			}
			out.add(String.format("#%06x", rgb));
		}
		return out;
	}

}
