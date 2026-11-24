package bluemapbta.client.export;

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
 * Main thread only.
 */
final class BlockEntityLooks {

	private final Map<String, BufferedImage> images;
	private final List<String> warnings;
	/** Pack texture key by recorded texture (name + GL id), null if it couldn't be read. */
	private final Map<String, String> textureKeys = new HashMap<>();
	private Entity holder;

	/**
	 * @param images   pack images by zip path; recorded textures are added here
	 * @param warnings export warnings
	 */
	BlockEntityLooks(Map<String, BufferedImage> images, List<String> warnings) {
		this.images = images;
		this.warnings = warnings;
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
		TileEntity te = block.entitySupplier.get();
		if (saved != null) te.readAdditionalData(saved); // BTA's own loader sets the fields
		te.tilePos = new TilePos(0, 0, 0);
		te.worldObj = WorldEmpty.INSTANCE;
		if (holder == null) holder = new EntityItem(WorldEmpty.INSTANCE);
		te.carriedBlock = new CarriedBlock(holder, block, meta, te); // getBlock()/getBlockMeta() read it first
		WorldClient world = mc.currentWorld;
		mc.currentWorld = WorldEmpty.INSTANCE; // some renderers (flags, statues) read it directly
		GLRenderer.pushFrame();
		BlockEntityRecorder.start();
		try {
			GLRenderer.modelM4f().identity();
			GLRenderer.setColor4f(1, 1, 1, 1);
			GLRenderer.enableState(State.CULL_FACE); // as in the world pass
			GLRenderer.disableState(State.BLEND);
			TileEntityRenderDispatcher.instance.renderTileEntity(GLRenderer.getTessellator(), te, 0, 0, 0, 0f);
			return BlockEntityRecorder.stop();
		} finally {
			if (BlockEntityRecorder.isActive()) BlockEntityRecorder.stop();
			GLRenderer.getTessellator().drawing = false;
			GLRenderer.popFrame();
			mc.currentWorld = world;
		}
	}

	/**
	 * The recorded quads as {@code quads} model entries (model units, texture units 0-16). Two-sided quads get a
	 * back face. Blended quads (overlays drawn with a GL blend mode BlueMap doesn't have) and text are left out:
	 * they come from saved data (layers 2 and 3).
	 */
	JsonArray toModelQuads(String key, List<BlockEntityRecorder.Quad> quads) {
		JsonArray out = new JsonArray();
		for (BlockEntityRecorder.Quad q : quads) {
			if (q.blend() || q.source().equals("font")) continue;
			String texture = textureKey(q);
			if (texture == null) continue;
			float[] uv = q.uv();
			if (q.texture().startsWith("atlas:")) {
				uv = atlasToIcon(q);
				if (uv == null) continue;
			}
			if ((q.argb() & 0xFFFFFF) != 0xFFFFFF) warn(key + ": tile entity colour " + Integer.toHexString(q.argb()) + " not exported");
			out.add(quad(q.xyz(), uv, texture, false));
			if (!q.cull()) out.add(quad(q.xyz(), uv, texture, true));
		}
		return out;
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

	private static JsonObject quad(float[] xyz, float[] uv, String texture, boolean reversed) {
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
		return quad;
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

	private static BufferedImage iconImage(String atlasName, IconCoordinate icon) {
		if (icon == null) return null;
		AtlasStitcher atlas = TextureRegistry.stitcherMap.get(atlasName.substring(6));
		BufferedImage color = atlas == null ? null : atlas.layerImageMap.get("color");
		if (color == null) return null;
		return copy(color.getSubimage(icon.iconX, icon.iconY, icon.width, icon.height));
	}

	/** A texture's pixels, read back from OpenGL: files (with texture packs applied) and generated textures alike. */
	private static BufferedImage readTexture(int glTexture) {
		if (glTexture < 0) return null;
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexture);
		int w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
		int h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
		if (w <= 0 || h <= 0 || (long) w * h > 4096 * 4096) return null;
		ByteBuffer buf = BufferUtils.createByteBuffer(w * h * 4);
		GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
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

	private static double round(double d) {
		return Math.round(d * 10000) / 10000.0;
	}

}
