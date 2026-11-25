package bluemapbta.exporter.export;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.nbt.tags.CompoundTag;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.core.block.Block;

import java.awt.image.BufferedImage;
import java.util.*;

/**
 * Layer 3: text from saved data (sign text). Records BTA's default font (glyphs, font pages, the baked outline
 * texture), chat colours, and the maps from a text line's coordinates onto the block. Main thread only.
 */
final class TextLooks {

	private final BlockEntityLooks looks;
	private final Map<String, BufferedImage> images;

	/**
	 * @param looks  the recorder, to record the block with saved text
	 * @param images pack images by zip path; font pages and the outline texture are added here
	 */
	TextLooks(BlockEntityLooks looks, Map<String, BufferedImage> images) {
		this.looks = looks;
		this.images = images;
	}

	/** Saved text drawn on the block (sign text): the line keys, the colour index key and the glow key. */
	record TextDeclaration(String[] lines, String colorKey, String glowKey) {}

	static TextDeclaration text(Block<?> block) {
		if (block.entitySupplier == null) return null;
		if (!(block.entitySupplier.get() instanceof net.minecraft.core.block.entity.TileEntitySign)) return null;
		return new TextDeclaration(new String[] {"Text1", "Text2", "Text3", "Text4"}, "Color", "Glowing");
	}

	/** Records the block with saved text, keeping only the glyphs (block units). */
	List<BlockEntityRecorder.Quad> recordText(Block<?> block, int meta, CompoundTag saved) {
		List<BlockEntityRecorder.Quad> glyphs = new ArrayList<>();
		for (BlockEntityRecorder.Quad q : looks.record(block, meta, saved)) if (q.source().equals("font")) glyphs.add(q);
		return glyphs;
	}

	private net.minecraft.client.render.font.FontRendererDefault fontRenderer;

	net.minecraft.client.render.font.FontRendererDefault fontRenderer() {
		if (fontRenderer == null) {
			fontRenderer = new net.minecraft.client.render.font.FontRendererDefault();
			fontRenderer.init();
		}
		return fontRenderer;
	}

	/** Font pages (GL texture id -> index) and their pack texture keys. */
	private final Map<Integer, Integer> fontPages = new LinkedHashMap<>();
	final List<String> fontPageKeys = new ArrayList<>();
	private final List<BufferedImage> fontPageImages = new ArrayList<>();
	static final String FONT_OUTLINE_KEY = PackExporter.NAMESPACE + ":block/te/font/outline";

	/**
	 * One character of BTA's default font: {@code [advance]} or {@code [advance, x0, x1, y0, y1, u0, u1, v0, v1, page]}:
	 * the glyph rectangle relative to the pen (font units, y down) and its texture coordinates (0-16) at mesh corner
	 * 0 and 1 of each axis (BTA draws corners (0,1) (1,1) (1,0) (0,0)), and the font page; null if the font can't
	 * draw the character. Main thread.
	 */
	JsonArray fontChar(char c) {
		var fr = fontRenderer();
		var font = fr.getFont(); // the player's Font setting, as signs use it
		if (!font.canRenderChar(c)) return null;
		var tess = fr.getTessellator();
		int frames = BlockEntityRecorder.frameDepth();
		GLRenderer.pushFrame();
		BlockEntityRecorder.start();
		double advance;
		List<BlockEntityRecorder.Quad> glyphs;
		try {
			GLRenderer.modelM4f().identity();
			tess.startDrawing();
			tess.setTexture(font.textureForChar(c));
			advance = font.renderChar(tess, c, 0, 0, 0);
			tess.draw();
			glyphs = BlockEntityRecorder.stop();
		} finally {
			if (BlockEntityRecorder.isActive()) BlockEntityRecorder.stop();
			BlockEntityRecorder.restoreFrames(frames);
		}
		JsonArray out = new JsonArray();
		out.add(BlockEntityLooks.round(advance));
		if (glyphs.size() == 1) {
			BlockEntityRecorder.Quad g = glyphs.get(0);
			// recorded corners: 0 = mesh (0,1), 2 = mesh (1,0); written as x(0) x(1) y(0) y(1) u(0) u(1) v(0) v(1)
			float[] p = g.xyz(), t = g.uv();
			for (double v : new double[] {p[0], p[6], p[7], p[1], t[0] * 16, t[4] * 16, t[5] * 16, t[1] * 16}) out.add(BlockEntityLooks.round(v));
			out.add(fontPage(g.glTexture()));
		}
		return out;
	}

	private int fontPage(int glTexture) {
		return fontPages.computeIfAbsent(glTexture, id -> {
			int index = fontPageKeys.size();
			BufferedImage image = BlockEntityLooks.readTexture(id);
			String path = "font/" + index;
			fontPageKeys.add(PackExporter.NAMESPACE + ":block/te/" + path);
			fontPageImages.add(image);
			if (image != null) images.put("assets/" + PackExporter.NAMESPACE + "/textures/block/te/" + path + ".png", image);
			return index;
		});
	}

	/**
	 * Outlines for every glyph in {@code chars} (BTA's font shader: a glyph's pixels grown by 2 texels in each
	 * direction, a 5x5 square, drawn behind it in a quarter of its colour): baked into one texture
	 * ({@link #FONT_OUTLINE_KEY}), each glyph's own outline in its own slot, so neighbouring glyphs on a font page don't
	 * bleed in. Appends {@code [x0, x1, y0, y1, u0, u1, v0, v1]} of the outline quad (1 font unit = 2 texels larger on
	 * each side) to each glyph entry.
	 */
	List<Runnable> fontOutlineWork(JsonObject chars) {
		List<Map.Entry<String, com.google.gson.JsonElement>> glyphs = new ArrayList<>();
		int slotW = 0, slotH = 0;
		for (var e : chars.entrySet()) {
			JsonArray g = e.getValue().getAsJsonArray();
			if (g.size() < 10) continue;
			BufferedImage page = fontPageImages.get(g.get(9).getAsInt());
			if (page == null) continue;
			int w = Math.abs(texel(g.get(6), page.getWidth()) - texel(g.get(5), page.getWidth()));
			int h = Math.abs(texel(g.get(8), page.getHeight()) - texel(g.get(7), page.getHeight()));
			slotW = Math.max(slotW, w + 4);
			slotH = Math.max(slotH, h + 4);
			glyphs.add(e);
		}
		if (glyphs.isEmpty()) return List.of();
		int columns = 64, rows = (glyphs.size() + columns - 1) / columns;
		BufferedImage atlas = new BufferedImage(columns * slotW, rows * slotH, BufferedImage.TYPE_INT_ARGB);
		List<Runnable> work = new ArrayList<>();
		int fw = slotW, fh = slotH;
		for (int from = 0; from < glyphs.size(); from += 64) {
			int start = from;
			work.add(() -> outlines(glyphs, start, Math.min(start + 64, glyphs.size()), atlas, fw, fh, columns));
		}
		work.add(() -> images.put("assets/" + PackExporter.NAMESPACE + "/textures/block/te/font/outline.png", atlas));
		return work;
	}

	private void outlines(List<Map.Entry<String, com.google.gson.JsonElement>> glyphs, int from, int to, BufferedImage atlas,
						  int slotW, int slotH, int columns) {
		for (int i = from; i < to; i++) {
			JsonArray g = glyphs.get(i).getValue().getAsJsonArray();
			BufferedImage page = fontPageImages.get(g.get(9).getAsInt());
			int tx0 = texel(g.get(5), page.getWidth()), tx1 = texel(g.get(6), page.getWidth());
			int ty0 = texel(g.get(7), page.getHeight()), ty1 = texel(g.get(8), page.getHeight());
			int x0 = Math.min(tx0, tx1), y0 = Math.min(ty0, ty1), w = Math.abs(tx1 - tx0), h = Math.abs(ty1 - ty0);
			int sx = (i % columns) * slotW, sy = (i / columns) * slotH;
			for (int y = -2; y < h + 2; y++) {
				for (int x = -2; x < w + 2; x++) {
					boolean near = false;
					for (int dy = -2; dy <= 2 && !near; dy++) {
						for (int dx = -2; dx <= 2 && !near; dx++) {
							int gx = x + dx, gy = y + dy;
							if (gx < 0 || gy < 0 || gx >= w || gy >= h) continue;
							near = (page.getRGB(x0 + gx, y0 + gy) >>> 24) > 25; // the shader's alpha > 0.1
						}
					}
					if (near) atlas.setRGB(sx + x + 2, sy + y + 2, 0xFFFFFFFF);
				}
			}
			double aw = atlas.getWidth(), ah = atlas.getHeight();
			// mesh corner 0 is the low texel edge unless the glyph's texture coordinates run backwards
			boolean uBack = tx1 < tx0, vBack = ty1 < ty0;
			double ou0 = sx / aw * 16, ou1 = (sx + w + 4) / aw * 16, ov0 = sy / ah * 16, ov1 = (sy + h + 4) / ah * 16;
			g.add(BlockEntityLooks.round(g.get(1).getAsDouble() - 1)); g.add(BlockEntityLooks.round(g.get(2).getAsDouble() + 1));
			g.add(BlockEntityLooks.round(g.get(3).getAsDouble() - 1)); g.add(BlockEntityLooks.round(g.get(4).getAsDouble() + 1));
			g.add(BlockEntityLooks.round(uBack ? ou1 : ou0)); g.add(BlockEntityLooks.round(uBack ? ou0 : ou1));
			g.add(BlockEntityLooks.round(vBack ? ov1 : ov0)); g.add(BlockEntityLooks.round(vBack ? ov0 : ov1));
		}
	}

	private static int texel(com.google.gson.JsonElement uv16, int size) {
		return (int) Math.round(uv16.getAsDouble() / 16 * size);
	}

	/** BTA's chat colours (for colour codes in text), as hex. */
	static JsonArray chatColors() {
		JsonArray colors = new JsonArray();
		for (var color : net.minecraft.client.util.helper.Colors.allChatColors) colors.add(String.format("#%06x", color.value & 0xFFFFFF));
		return colors;
	}

	/**
	 * The affine map from a text line's coordinates (font units: x along the line from the pen, y down) to block units
	 * (row-major 3x3: x, y, translation per output coordinate), from corresponding glyph corners; null if they don't
	 * fit within 1/1000 block.
	 */
	static double[] solveLine(List<double[]> from, List<double[]> to) {
		double[][] ata = new double[3][3];
		double[][] atb = new double[3][3];
		for (int n = 0; n < from.size(); n++) {
			double[] p = {from.get(n)[0], from.get(n)[1], 1};
			for (int i = 0; i < 3; i++) {
				for (int j = 0; j < 3; j++) ata[i][j] += p[i] * p[j];
				for (int k = 0; k < 3; k++) atb[k][i] += p[i] * to.get(n)[k];
			}
		}
		double[] m = new double[9];
		for (int k = 0; k < 3; k++) {
			double[][] a = new double[3][4];
			for (int i = 0; i < 3; i++) {
				System.arraycopy(ata[i], 0, a[i], 0, 3);
				a[i][3] = atb[k][i];
			}
			for (int col = 0; col < 3; col++) {
				int pivot = col;
				for (int r = col + 1; r < 3; r++) if (Math.abs(a[r][col]) > Math.abs(a[pivot][col])) pivot = r;
				if (Math.abs(a[pivot][col]) < 1e-12) return null;
				double[] t = a[col]; a[col] = a[pivot]; a[pivot] = t;
				for (int r = 0; r < 3; r++) {
					if (r == col) continue;
					double f = a[r][col] / a[col][col];
					for (int c = col; c < 4; c++) a[r][c] -= f * a[col][c];
				}
			}
			for (int i = 0; i < 3; i++) m[k * 3 + i] = a[i][3] / a[i][i];
		}
		for (int n = 0; n < from.size(); n++) {
			for (int k = 0; k < 3; k++) {
				double v = m[k * 3] * from.get(n)[0] + m[k * 3 + 1] * from.get(n)[1] + m[k * 3 + 2];
				if (Math.abs(v - to.get(n)[k]) > 0.001) return null;
			}
		}
		return m;
	}

	/** A line map (block units) turned by a variant's {@code y} around the block's vertical centre line. */
	static float[] turnLine(double[] m, float y) {
		double r = Math.toRadians(y), cos = Math.cos(r), sin = Math.sin(r);
		double[][] rot = {{cos, 0, -sin}, {0, 1, 0}, {sin, 0, cos}};
		double[] centre = {0.5, 0, 0.5};
		float[] out = new float[9];
		for (int i = 0; i < 3; i++) {
			double a = 0, b = 0, t = 0;
			for (int k = 0; k < 3; k++) {
				a += rot[i][k] * m[k * 3];
				b += rot[i][k] * m[k * 3 + 1];
				t += rot[i][k] * (m[k * 3 + 2] - centre[k]);
			}
			out[i * 3] = (float) a;
			out[i * 3 + 1] = (float) b;
			out[i * 3 + 2] = (float) (t + centre[i]);
		}
		return out;
	}

}
