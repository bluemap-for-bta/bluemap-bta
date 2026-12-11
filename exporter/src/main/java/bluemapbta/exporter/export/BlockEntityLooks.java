package bluemapbta.exporter.export;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.nbt.tags.CompoundTag;
import net.minecraft.client.Minecraft;
import net.minecraft.client.render.TileEntityRenderDispatcher;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.State;
import net.minecraft.client.render.texture.stitcher.AtlasStitcher;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.world.WorldClient;
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.entity.TileEntity;
import net.minecraft.core.block.motion.CarriedBlock;
import net.minecraft.core.entity.Entity;
import net.minecraft.core.entity.EntityItem;
import net.minecraft.core.world.pos.TilePos;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.*;

/**
 * The look of blocks drawn by a tile entity renderer (signs, flags, statues, ...): BTA's own renderer draws a fake
 * tile entity for the block and meta while {@link BlockEntityRecorder} records it (layer 1 of the block entity
 * design: the default look, no saved data). Works for any renderer that draws through BTA's entity models, shader
 * tessellator or font, so mod tile entities are covered too. Textures are copied into the pack under
 * {@code bluemap-bta:block/te/...} (BlueMap's block atlas only loads textures from {@code block/}).
 * This class records, copies the textures into the pack and converts the recording to model quads; the saved-field
 * declarations, text, flag pixels and held items built on it are in {@link SavedFields}, {@link TextLooks},
 * {@link FlagLooks} and {@link HeldItemLooks}. Main thread only.
 */
final class BlockEntityLooks {

	private final Map<String, BufferedImage> images;
	private final List<String> warnings;
	/** Pack texture key by recorded texture (name + GL id), null if it couldn't be read. */
	private final Map<String, String> textureKeys = new HashMap<>();

	/**
	 * @param images   pack images by zip path; recorded textures are added here
	 * @param warnings export warnings
	 */
	BlockEntityLooks(Map<String, BufferedImage> images, List<String> warnings) {
		this.images = images;
		this.warnings = warnings;
	}

	/** Records the block with the given field values saved ({@code values}: one per field, null for the default). */
	JsonArray recordWith(Block<?> block, int meta, List<SavedFields.Value> values) {
		CompoundTag tag = new CompoundTag();
		for (SavedFields.Value v : values) if (v != null) v.save().accept(tag);
		return toModelQuads(block.namespaceId().toString(), record(block, meta, tag));
	}

	private static Entity holder;

	/**
	 * A tile entity of the block as it is once placed in a world: {@code saved} read by BTA's own loader (null:
	 * nothing saved), position set, and initialised the way the Catalyst library does when a tile entity enters a
	 * world (its {@code init(Block)}, used by Catalyst-based mods such as Signal Industries to set up multiblocks).
	 * Mods' tile entities are also ticked once, as the world ticks every tile entity before it's drawn: some set up
	 * what they look like there (e.g. Signal Industries' sensor conduits take their kind from the block). BTA's own
	 * aren't: ticking moves things (a spawner's mob turns), and they don't need it.
	 */
	static TileEntity newTileEntity(Block<?> block, int meta, TilePos pos, CompoundTag saved) {
		TileEntity te = block.entitySupplier.get();
		if (saved != null) te.readAdditionalData(saved); // BTA's own loader sets the fields
		te.tilePos = pos;
		te.worldObj = WorldEmpty.INSTANCE;
		if (holder == null) holder = new EntityItem(WorldEmpty.INSTANCE);
		te.carriedBlock = new CarriedBlock(holder, block, meta, te); // getBlock()/getBlockMeta() read it first
		initialise(te, block);
		if (!te.getClass().getName().startsWith("net.minecraft.")) {
			try {
				te.tick();
			} catch (Throwable ignored) {
				// as far as it got
			}
		}
		return te;
	}

	private static void initialise(TileEntity te, Block<?> block) {
		java.lang.reflect.Method init;
		try {
			init = te.getClass().getMethod("init", Block.class);
		} catch (NoSuchMethodException e) {
			return;
		}
		try {
			try {
				te.getClass().getMethod("setInitialized").invoke(te);
			} catch (NoSuchMethodException ignored) {}
			init.invoke(te, block);
		} catch (Throwable t) {
			// left as it is: recording reports it if the renderer can't cope
		}
	}

	/** True if the block has a tile entity that BTA draws with a renderer. */
	static boolean hasRenderer(Block<?> block) {
		if (block.entitySupplier == null) return false;
		try {
			return TileEntityRenderDispatcher.instance.getRenderer(block.entitySupplier.get()) != null;
		} catch (Throwable t) {
			return false;
		}
	}

	/** Records BTA's renderer drawing the block's tile entity ({@code saved}: its saved data, or null for none). */
	List<BlockEntityRecorder.Quad> record(Block<?> block, int meta, CompoundTag saved) {
		Minecraft mc = Minecraft.getMinecraft();
		TileEntity te = newTileEntity(block, meta, new TilePos(0, 0, 0), saved);
		WorldClient world = mc.currentWorld;
		mc.currentWorld = WorldEmpty.INSTANCE; // some renderers (flags, statues) read it directly
		int frames = BlockEntityRecorder.frameDepth();
		double[] offset = BlockEntityRecorder.tessellatorOffset();
		GLRenderer.pushFrame();
		BlockEntityRecorder.start();
		try {
			GLRenderer.modelM4f().identity();
			GLRenderer.setColor4f(1, 1, 1, 1);
			GLRenderer.enableState(State.CULL_FACE); // as in the world pass
			GLRenderer.disableState(State.BLEND);
			// renderers that turn blending on without choosing a mode get plain transparency, not whatever was set last
			GLRenderer.setBlendFunc(net.minecraft.client.render.renderer.BlendFactor.SRC_ALPHA, net.minecraft.client.render.renderer.BlendFactor.ONE_MINUS_SRC_ALPHA);
			BlockEntityRecorder.setRecorded(te, block, meta);
			TileEntityRenderDispatcher.instance.renderTileEntity(GLRenderer.getTessellator(), te, 0, 0, 0, 0f);
			return BlockEntityRecorder.stop();
		} finally {
			if (BlockEntityRecorder.isActive()) BlockEntityRecorder.stop();
			BlockEntityRecorder.setRecorded(null, null, 0);
			GLRenderer.getTessellator().drawing = false;
			BlockEntityRecorder.restoreFrames(frames);
			BlockEntityRecorder.restoreTessellatorOffset(offset);
			mc.currentWorld = world;
		}
	}

	/**
	 * The recorded quads as {@code quads} model entries (model units, texture units 0-16). Two-sided quads get a
	 * back face. Multiplied quads (sign pictures) get a texture that darkens like multiplying (see
	 * {@link #multiplied}); quads with other blend modes BlueMap doesn't have (flag patterns) and text are left out
	 * (layer 3).
	 */
	JsonArray toModelQuads(String key, List<BlockEntityRecorder.Quad> quads) {
		JsonArray out = new JsonArray();
		for (BlockEntityRecorder.Quad q : quads) {
			if ("other".equals(q.blend()) || q.source().equals("font")) continue;
			String texture = textureKey(q);
			if (texture != null && "multiply".equals(q.blend())) texture = multiplied(texture);
			// drawn see-through (e.g. Catalyst's preview of a multiblock's missing blocks): the alpha goes into the texture
			int alpha = q.argb() >>> 24;
			boolean seeThrough = texture != null && "alpha".equals(q.blend()) && alpha < 255;
			if (seeThrough) texture = faded(texture, alpha);
			// a see-through face in another block's space (a preview of a block to place there) is hidden where that
			// space is taken, as previews are in the game
			int[] cell = seeThrough ? otherCell(q.xyz()) : null;
			int first = out.size();
			if (texture == null) continue;
			float[] uv = q.uv();
			if (q.texture().startsWith("atlas:")) {
				uv = atlasToIcon(q);
				if (uv == null) continue;
			}
			// a colour BTA draws the quad with (redstone dust, grass and leaf items, ...): the quad's own colour on the map.
			// BTA only tints the pixels its mask layer marks: a partly masked texture is drawn uncoloured with a
			// coloured overlay of the masked pixels (as for blocks)
			String color = (q.argb() & 0xFFFFFF) == 0xFFFFFF ? null : String.format("#%06x", q.argb() & 0xFFFFFF);
			// colour-mapped (grass, leaves, ...): the map colours it in the world's current season; the marker's
			// brightness is BTA's shading of the face, kept as a grey colour
			String colorizer = null;
			int r = q.argb() >> 16 & 0xFF, g = q.argb() >> 8 & 0xFF, b = q.argb() & 0xFF;
			if (g <= 2 && r >= 64) {
				int index = (int) Math.round(b * (double) MARKER_RED / r / MARKER_STEP) - 1;
				if (index >= 0 && index < colorizerMarkers.size()) {
					colorizer = colorizerMarkers.get(index);
					int shade = channel(Math.min(1, r / (double) MARKER_RED * 255 / 255.0));
					color = shade >= 254 ? null : String.format("#%02x%02x%02x", shade, shade, shade);
				}
			}
			String overlay = (color != null || colorizer != null) && q.texture().startsWith("atlas:") ? maskOverlay(q, texture) : null;
			out.add(quad(q.xyz(), uv, texture, false, overlay != null ? null : color, overlay != null ? null : colorizer));
			if (!q.cull()) out.add(quad(q.xyz(), uv, texture, true, overlay != null ? null : color, overlay != null ? null : colorizer));
			if (overlay != null) {
				out.add(quad(q.xyz(), uv, overlay, false, color, colorizer));
				if (!q.cull()) out.add(quad(q.xyz(), uv, overlay, true, color, colorizer));
			}
			if (cell != null) {
				for (int i = first; i < out.size(); i++) {
					JsonArray offset = new JsonArray();
					for (int c : cell) offset.add(c);
					out.get(i).getAsJsonObject().add("hideIfOccupied", offset);
				}
			}
		}
		return out;
	}

	/**
	 * The block offset the quad's centre lies in (block units), or null for the block's own space. (Faces just past
	 * the block, e.g. a spawner's spider reaching below its cage, then only hide where that space is taken, and they'd
	 * be inside that block.)
	 */
	private static int[] otherCell(float[] xyz) {
		int[] cell = new int[3];
		for (int a = 0; a < 3; a++) {
			float centre = (xyz[a] + xyz[3 + a] + xyz[6 + a] + xyz[9 + a]) / 4;
			cell[a] = (int) Math.floor(centre);
		}
		return cell[0] == 0 && cell[1] == 0 && cell[2] == 0 ? null : cell;
	}

	/** A hash of everything {@link #toModelQuads} reads from a recording, to convert identical recordings once. */
	static long recordingHash(List<BlockEntityRecorder.Quad> quads) {
		long h = 1125899906842597L;
		for (BlockEntityRecorder.Quad q : quads) {
			h = 31 * h + q.texture().hashCode();
			h = 31 * h + q.glTexture();
			for (float f : q.xyz()) h = 31 * h + Float.floatToIntBits(f);
			for (float f : q.uv()) h = 31 * h + Float.floatToIntBits(f);
			h = 31 * h + q.argb();
			h = 31 * h + (q.cull() ? 1 : 0);
			h = 31 * h + (q.blend() == null ? 0 : q.blend().hashCode());
			h = 31 * h + q.source().hashCode();
		}
		return h * 31 + quads.size();
	}

	/**
	 * Identifies a look for reusing models: coordinates rounded to 1/100 model unit, so the same look rendered at an
	 * angle past 360 degrees (e.g. statue meta 21 = meta 5) isn't a new model over float noise.
	 */
	static String lookKey(JsonArray quads) {
		StringBuilder key = new StringBuilder();
		for (var quad : quads) {
			JsonObject q = quad.getAsJsonObject();
			key.append(q.get("texture").getAsString()).append(':');
			for (var vertex : q.getAsJsonArray("vertices")) {
				for (var n : vertex.getAsJsonArray()) key.append(Math.round(n.getAsDouble() * 100)).append(',');
			}
			key.append(';');
		}
		return key.toString();
	}

	/**
	 * If {@code turned} is {@code base} turned around the block's vertical axis by a multiple of 22.5 degrees, the
	 * angle as a blockstate variant's {@code y} (BlueMap's convention, clockwise seen from above:
	 * x' = x cos y - z sin y, z' = x sin y + z cos y around the block centre); NaN otherwise. Quads must match in
	 * order (the same renderer draws them in the same order), corners within 1/100 model unit, UVs and textures
	 * exactly.
	 */
	static float turnedBy(JsonArray base, JsonArray turned) {
		if (base.size() != turned.size()) return Float.NaN;
		for (int step = 1; step < 16; step++) {
			double y = Math.toRadians(step * 22.5), cos = Math.cos(y), sin = Math.sin(y);
			boolean match = true;
			for (int i = 0; match && i < base.size(); i++) {
				JsonObject a = base.get(i).getAsJsonObject(), b = turned.get(i).getAsJsonObject();
				if (!a.get("texture").equals(b.get("texture"))) return Float.NaN;
				JsonArray va = a.getAsJsonArray("vertices"), vb = b.getAsJsonArray("vertices");
				for (int c = 0; match && c < 4; c++) {
					JsonArray p = va.get(c).getAsJsonArray(), q = vb.get(c).getAsJsonArray();
					double x = p.get(0).getAsDouble() - 8, z = p.get(2).getAsDouble() - 8;
					match = Math.abs(x * cos - z * sin + 8 - q.get(0).getAsDouble()) < 0.01
							&& Math.abs(p.get(1).getAsDouble() - q.get(1).getAsDouble()) < 0.01
							&& Math.abs(x * sin + z * cos + 8 - q.get(2).getAsDouble()) < 0.01
							&& Math.abs(p.get(3).getAsDouble() - q.get(3).getAsDouble()) < 0.001
							&& Math.abs(p.get(4).getAsDouble() - q.get(4).getAsDouble()) < 0.001;
				}
			}
			if (match) return (float) (step * 22.5);
		}
		return Float.NaN;
	}

	private static JsonObject quad(float[] xyz, float[] uv, String texture, boolean reversed, String color) {
		return quad(xyz, uv, texture, reversed, color, null);
	}

	private static JsonObject quad(float[] xyz, float[] uv, String texture, boolean reversed, String color, String colorizer) {
		JsonArray vertices = new JsonArray();
		for (int i = 0; i < 4; i++) {
			int c = reversed ? 3 - i : i;
			JsonArray v = new JsonArray();
			for (int a = 0; a < 3; a++) v.add(round(xyz[c * 3 + a] * 16));
			v.add(round(uv[c * 2] * 16));
			v.add(round(uv[c * 2 + 1] * 16));
			vertices.add(v);
		}
		JsonObject quad = new JsonObject();
		quad.add("vertices", vertices);
		quad.addProperty("texture", texture);
		if (color != null) quad.addProperty("color", color);
		if (colorizer != null) quad.addProperty("colorizer", colorizer); // climate: BTA's item colour (1.0, 0.7), the default
		return quad;
	}

	/**
	 * Colour-mapped items (grass, leaves, ...) are recorded with a marker colour per colour map instead of a colour
	 * (BlockColorCustomMixin): red {@value #MARKER_RED}, no green, blue (index + 1) * {@value #MARKER_STEP} scaled the
	 * same, so the marker survives BTA darkening a face (its ratio stays).
	 */
	private static final int MARKER_RED = 252, MARKER_STEP = 8;
	private static final List<String> colorizerMarkers = new ArrayList<>();

	static synchronized int marker(net.minecraft.client.render.colorizer.Colorizer colorizer) {
		int index = colorizerMarkers.indexOf(colorizer.name);
		if (index < 0) {
			index = colorizerMarkers.size();
			colorizerMarkers.add(colorizer.name);
		}
		return 0xFF000000 | MARKER_RED << 16 | Math.min(255, (index + 1) * MARKER_STEP);
	}

	/**
	 * BTA multiplies some overlays onto what's behind (dst * src). BlueMap only blends by alpha
	 * (a * k + (1 - a) * dst); with a = 1 - grey(src) and k = 0 that is exact for grey pixels. Coloured pixels get
	 * k = 0.6 * (src - (1 - a)) / a, exact over a mid-bright (0.6) background, close over others.
	 */
	private String multiplied(String texture) {
		String key = texture + "_multiply";
		if (textureKeys.containsValue(key)) return key;
		String path = "assets/" + PackExporter.NAMESPACE + "/textures/" + texture.substring(PackExporter.NAMESPACE.length() + 1) + ".png";
		BufferedImage source = images.get(path);
		if (source == null) return texture;
		BufferedImage out = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < source.getHeight(); y++) {
			for (int x = 0; x < source.getWidth(); x++) {
				int argb = source.getRGB(x, y);
				double r = (argb >> 16 & 0xFF) / 255.0, g = (argb >> 8 & 0xFF) / 255.0, b = (argb & 0xFF) / 255.0;
				double a = 1 - (r + g + b) / 3;
				int alpha = (int) Math.round(a * (argb >>> 24));
				int kr = 0, kg = 0, kb = 0;
				if (a > 1e-3) {
					kr = channel(0.6 * (r - (1 - a)) / a);
					kg = channel(0.6 * (g - (1 - a)) / a);
					kb = channel(0.6 * (b - (1 - a)) / a);
				}
				out.setRGB(x, y, alpha << 24 | kr << 16 | kg << 8 | kb);
			}
		}
		images.put(path.substring(0, path.length() - 4) + "_multiply.png", out);
		textureKeys.put(key, key);
		return key;
	}

	/** A copy of the texture with its alpha scaled by {@code alpha} (0-255): BlueMap has no per-face opacity. */
	private String faded(String texture, int alpha) {
		String key = texture + "_a" + alpha;
		if (textureKeys.containsValue(key)) return key;
		String path = "assets/" + PackExporter.NAMESPACE + "/textures/" + texture.substring(PackExporter.NAMESPACE.length() + 1) + ".png";
		BufferedImage source = images.get(path);
		if (source == null) return texture;
		BufferedImage out = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < source.getHeight(); y++) {
			for (int x = 0; x < source.getWidth(); x++) {
				int argb = source.getRGB(x, y);
				int a = (int) Math.round((argb >>> 24) * alpha / 255.0);
				out.setRGB(x, y, a << 24 | argb & 0xFFFFFF);
			}
		}
		images.put(path.substring(0, path.length() - 4) + "_a" + alpha + ".png", out);
		textureKeys.put(key, key);
		return key;
	}

	static int channel(double v) {
		return (int) Math.round(Math.max(0, Math.min(1, v)) * 255);
	}

	/** Atlas textures: the UVs relative to the icon the quad samples (0-1), and the icon is exported on its own. */
	private float[] atlasToIcon(BlockEntityRecorder.Quad q) {
		IconCoordinate icon = atlasIcon(q);
		if (icon == null) return null;
		float[] uv = new float[8];
		for (int c = 0; c < 4; c++) {
			uv[c * 2] = (float) ((q.uv()[c * 2] - icon.getIconUMin()) / (icon.getIconUMax() - icon.getIconUMin()));
			uv[c * 2 + 1] = (float) ((q.uv()[c * 2 + 1] - icon.getIconVMin()) / (icon.getIconVMax() - icon.getIconVMin()));
		}
		return uv;
	}

	private static IconCoordinate atlasIcon(BlockEntityRecorder.Quad q) {
		AtlasStitcher atlas = TextureRegistry.stitcherMap.get(q.texture().substring("atlas:".length()));
		if (atlas == null) return null;
		double u = 0, v = 0;
		for (int c = 0; c < 4; c++) {
			u += q.uv()[c * 2] / 4;
			v += q.uv()[c * 2 + 1] / 4;
		}
		for (IconCoordinate icon : atlas.iconMap.values()) {
			if (u >= icon.getIconUMin() && u <= icon.getIconUMax() && v >= icon.getIconVMin() && v <= icon.getIconVMax()) return icon;
		}
		return null;
	}

	/** The pack texture for a recorded one; copies its pixels into the pack the first time. */
	private String textureKey(BlockEntityRecorder.Quad q) {
		String name = q.texture();
		boolean atlas = name.startsWith("atlas:");
		IconCoordinate icon = atlas ? atlasIcon(q) : null;
		String id = atlas ? name + "|" + (icon == null ? "?" : icon.namespaceId) : name + "|" + q.glTexture();
		if (textureKeys.containsKey(id)) return textureKeys.get(id);
		String key = null;
		BufferedImage image = atlas ? iconImage(name, icon) : readTexture(q.glTexture());
		if (image == null) {
			warn("can't read tile entity texture " + name);
		} else {
			String path;
			if (atlas) {
				path = "atlas/" + name.substring(6) + "/" + icon.namespaceId.namespace() + "/" + icon.namespaceId.value();
			} else if (name.startsWith("/assets/") && name.endsWith(".png")) {
				// /assets/<ns>/textures/<path>.png -> <ns>/<path>
				String rest = name.substring("/assets/".length(), name.length() - ".png".length());
				path = rest.replaceFirst("/textures/", "/");
			} else {
				path = "generated/" + hash(image); // a texture made by the game (e.g. a flag pattern)
			}
			path = path.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_./-]", "_");
			key = PackExporter.NAMESPACE + ":block/te/" + path;
			images.put("assets/" + PackExporter.NAMESPACE + "/textures/block/te/" + path + ".png", image);
		}
		textureKeys.put(id, key);
		return key;
	}

	/**
	 * For an atlas quad BTA tints: if the atlas' mask layer marks only part of the icon, a texture of just those
	 * pixels (the overlay to colour) and its key; null if all or none of it is marked (then the whole quad is coloured).
	 */
	private String maskOverlay(BlockEntityRecorder.Quad q, String texture) {
		String key = texture + "_overlay";
		if (textureKeys.containsValue(key)) return key;
		if (textureKeys.containsKey("none:" + key)) return null;
		IconCoordinate icon = atlasIcon(q);
		AtlasStitcher atlas = TextureRegistry.stitcherMap.get(q.texture().substring(6));
		BufferedImage color = atlas == null ? null : atlas.layerImageMap.get("color");
		BufferedImage mask = atlas == null ? null : atlas.layerImageMap.get("maskColor");
		if (icon == null || color == null || mask == null) {
			textureKeys.put("none:" + key, null);
			return null;
		}
		BufferedImage out = new BufferedImage(icon.width, icon.height, BufferedImage.TYPE_INT_ARGB);
		int masked = 0;
		for (int y = 0; y < icon.height; y++) {
			for (int x = 0; x < icon.width; x++) {
				if (((mask.getRGB(icon.iconX + x, icon.iconY + y) >> 16) & 0xFF) <= 127) continue; // as PackExporter.isMasked
				out.setRGB(x, y, color.getRGB(icon.iconX + x, icon.iconY + y));
				masked++;
			}
		}
		if (masked == 0 || masked == icon.width * icon.height) {
			textureKeys.put("none:" + key, null);
			return null;
		}
		String path = "assets/" + PackExporter.NAMESPACE + "/textures/" + key.substring(PackExporter.NAMESPACE.length() + 1) + ".png";
		images.put(path, out);
		textureKeys.put(key, key);
		return key;
	}

	private static BufferedImage iconImage(String atlasName, IconCoordinate icon) {
		if (icon == null) return null;
		AtlasStitcher atlas = TextureRegistry.stitcherMap.get(atlasName.substring(6));
		BufferedImage color = atlas == null ? null : atlas.layerImageMap.get("color");
		if (color == null) return null;
		return copy(color.getSubimage(icon.iconX, icon.iconY, icon.width, icon.height));
	}

	/** A texture's pixels, read back from OpenGL: files (with texture packs applied) and generated textures alike. */
	static BufferedImage readTexture(int glTexture) {
		if (glTexture < 0) return null;
		// the game's texture manager remembers what it bound last: put its binding back afterwards
		int previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		ByteBuffer buf;
		int w, h;
		try {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexture);
			w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
			h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
			if (w <= 0 || h <= 0 || (long) w * h > 4096 * 4096) return null;
			buf = BufferUtils.createByteBuffer(w * h * 4);
			GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
		} finally {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previous);
		}
		BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
		int[] row = new int[w];
		for (int y = 0; y < h; y++) {
			for (int x = 0; x < w; x++) {
				int i = (y * w + x) * 4;
				row[x] = (buf.get(i + 3) & 0xFF) << 24 | (buf.get(i) & 0xFF) << 16 | (buf.get(i + 1) & 0xFF) << 8 | (buf.get(i + 2) & 0xFF);
			}
			img.setRGB(0, y, w, 1, row, 0, w);
		}
		return img;
	}

	private static BufferedImage copy(BufferedImage image) {
		BufferedImage out = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
		out.getGraphics().drawImage(image, 0, 0, null);
		return out;
	}

	private static String hash(BufferedImage image) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			int[] pixels = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
			ByteBuffer bytes = ByteBuffer.allocate(pixels.length * 4 + 8).putInt(image.getWidth()).putInt(image.getHeight());
			for (int p : pixels) bytes.putInt(p);
			return HexFormat.of().formatHex(digest.digest(bytes.array())).substring(0, 16);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private void warn(String warning) {
		if (!warnings.contains(warning)) warnings.add(warning);
	}

	static double round(double d) {
		return Math.round(d * 10000) / 10000.0;
	}

}
