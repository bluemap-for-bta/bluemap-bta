package bluemapbta.exporter.export;

import net.minecraft.client.render.colorizer.Colorizer;

import java.util.ArrayList;
import java.util.List;

/**
 * Colour-mapped items (grass, leaves, ...) are recorded with a marker colour per colour map instead of a colour (see
 * BlockColorCustomMixin): red {@value #RED}, no green, blue (index + 1) * {@value #STEP}, so the marker survives BTA
 * darkening a face: red and blue shrink together and their ratio stays. Main thread only.
 */
final class ColorizerMarkers {

	private static final int RED = 252, STEP = 8;
	/** Colorizer names by marker index: the colour maps the recordings so far used. */
	private static final List<String> names = new ArrayList<>();

	private ColorizerMarkers() {}

	/** What a recorded colour says: the colour map's name, and the brightness (0-255) BTA shaded the face with. */
	record Decoded(String colorizer, int shade) {}

	static int argb(Colorizer colorizer) {
		int index = names.indexOf(colorizer.name);
		if (index < 0) {
			index = names.size();
			names.add(colorizer.name);
		}
		return 0xFF000000 | RED << 16 | Math.min(255, (index + 1) * STEP);
	}

	/**
	 * The colour map a recorded vertex colour marks, or null if it is an ordinary colour. A real colour with no green
	 * and some red must not pass for a marker, so the blue has to match a marker's within the rounding of the shading.
	 */
	static Decoded decode(int argb) {
		int r = argb >> 16 & 0xFF, g = argb >> 8 & 0xFF, b = argb & 0xFF;
		if (g > 2 || r < 64) return null;
		double scaledBlue = b * (double) RED / r;
		int index = (int) Math.round(scaledBlue / STEP) - 1;
		if (index < 0 || index >= names.size()) return null;
		int expected = Math.min(255, (index + 1) * STEP);
		// red and blue are each rounded once by the shading, which moves the scaled blue by up to (blue + red) / red
		if (Math.abs(scaledBlue - expected) > (expected + RED) / (double) r) return null;
		return new Decoded(names.get(index), TileEntityCapture.channel(Math.min(1, r / (double) RED)));
	}

}
