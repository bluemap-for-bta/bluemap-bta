package bluemapbta.client.export;

import bluemapbta.client.BlueMapClient;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.render.TileEntityRenderDispatcher;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.texture.Texture;
import net.minecraft.client.render.tileentity.TileEntityRenderer;
import net.minecraft.client.world.WorldClient;
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.block.entity.TileEntity;
import net.minecraft.core.block.motion.CarriedBlock;
import net.minecraft.core.world.pos.TilePos;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * SPIKE (Phase 5, block entities, layer 1): records what each tile entity renderer draws for its block's default
 * tile entity, meta 0-15, and writes the quads as JSON plus software-rendered previews to
 * {@code bluemap-bta/te-spike-out/}. Runs once when {@code bluemap-bta/te-spike} exists. Not part of the export.
 */
public final class BlockEntitySpike {

	private BlockEntitySpike() {}

	public static void run(Minecraft mc, Path out) throws IOException {
		Files.createDirectories(out);
		Map<Integer, BufferedImage> pixels = new HashMap<>();
		Map<Integer, String> textureNames = new HashMap<>();
		JsonObject all = new JsonObject();
		List<String> summary = new ArrayList<>();
		List<Block<?>> blocks = new ArrayList<>(Blocks.blockMap.values());
		blocks.sort(Comparator.comparingInt(Block::id));
		for (Block<?> block : blocks) {
			if (block.entitySupplier == null) continue;
			String key = block.namespaceId().toString();
			Map<String, Integer> seen = new LinkedHashMap<>();
			JsonObject byMeta = new JsonObject();
			for (int meta = 0; meta < 16; meta++) {
				long t0 = System.nanoTime();
				List<BlockEntityRecorder.Quad> quads;
				String error = null;
				try {
					quads = record(mc, block, meta);
				} catch (Throwable t) {
					quads = BlockEntityRecorder.stop();
					error = t.toString();
					BlueMapClient.LOGGER.warn("te-spike {} meta {}", key, meta, t);
				}
				long micros = (System.nanoTime() - t0) / 1000;
				String sig = signature(quads);
				Integer same = seen.putIfAbsent(sig, meta);
				JsonObject o = new JsonObject();
				o.addProperty("micros", micros);
				if (error != null) o.addProperty("error", error);
				if (!BlockEntityRecorder.notes().isEmpty()) o.add("notes", new GsonBuilder().create().toJsonTree(BlockEntityRecorder.notes()));
				if (same != null) {
					o.addProperty("sameAs", same);
				} else {
					o.add("quads", toJson(quads));
					if (!quads.isEmpty()) {
						for (BlockEntityRecorder.Quad q : quads) {
							pixels.computeIfAbsent(q.glTexture(), BlockEntitySpike::readTexture);
							textureNames.putIfAbsent(q.glTexture(), q.texture());
						}
						String file = key.replace(':', '_').replace('/', '_') + "_" + meta + ".png";
						ImageIO.write(Preview.render(quads, pixels), "png", out.resolve(file).toFile());
					}
				}
				byMeta.add(String.valueOf(meta), o);
				if (same == null) {
					summary.add(String.format("%-40s meta %2d: %4d quads %6d us  textures %s%s%s", key, meta, quads.size(), micros,
							textures(quads), bounds(quads), error != null ? "  ERROR " + error : ""));
				}
			}
			if (block.entitySupplier.get() instanceof net.minecraft.core.block.entity.TileEntitySign) {
				String[][] variants = {{"text", "Hello, BlueMap", "§4red §lbold", "line three", "15 characters.."}, {"picture"}, {"glowing", "Glow", "", "", ""}};
				for (String[] variant : variants) {
					com.mojang.nbt.tags.CompoundTag tag = new com.mojang.nbt.tags.CompoundTag();
					for (int i = 1; i < variant.length; i++) tag.putString("Text" + i, variant[i]);
					if (variant[0].equals("picture")) tag.putInt("Picture", 6);
					if (variant[0].equals("glowing")) {
						tag.putBoolean("Glowing", true);
						tag.putInt("Color", 4);
					}
					List<BlockEntityRecorder.Quad> quads;
					try {
						quads = record(mc, block, block.namespaceId().toString().contains("wall") ? 3 : 0, tag);
					} catch (Throwable t) {
						BlueMapClient.LOGGER.warn("te-spike {} {}", key, variant[0], t);
						continue;
					}
					for (BlockEntityRecorder.Quad q : quads) {
						pixels.computeIfAbsent(q.glTexture(), BlockEntitySpike::readTexture);
						textureNames.putIfAbsent(q.glTexture(), q.texture());
					}
					JsonObject o = new JsonObject();
					if (!BlockEntityRecorder.notes().isEmpty()) o.add("notes", new GsonBuilder().create().toJsonTree(BlockEntityRecorder.notes()));
					o.add("quads", toJson(quads));
					byMeta.add(variant[0], o);
					ImageIO.write(Preview.render(quads, pixels), "png", out.resolve(key.replace(':', '_').replace('/', '_') + "_" + variant[0] + ".png").toFile());
					summary.add(String.format("%-40s %-8s: %4d quads  textures %s%s  notes %s", key, variant[0], quads.size(), textures(quads), bounds(quads), BlockEntityRecorder.notes()));
				}
			}
			all.add(key, byMeta);
		}
		Files.writeString(out.resolve("recordings.json"), new GsonBuilder().setPrettyPrinting().create().toJson(all));
		Files.writeString(out.resolve("summary.txt"), String.join("\n", summary) + "\n");
		for (Map.Entry<Integer, BufferedImage> e : pixels.entrySet()) {
			if (e.getValue() == null) continue;
			String name = textureNames.get(e.getKey()).replaceAll("[^A-Za-z0-9._-]", "_");
			ImageIO.write(e.getValue(), "png", out.resolve("tex_" + name + ".png").toFile());
		}
		BlueMapClient.LOGGER.info("te-spike: wrote {}", out);
	}

	private static List<BlockEntityRecorder.Quad> record(Minecraft mc, Block<?> block, int meta) {
		return record(mc, block, meta, null);
	}

	private static List<BlockEntityRecorder.Quad> record(Minecraft mc, Block<?> block, int meta, com.mojang.nbt.tags.CompoundTag saved) {
		TileEntity te = block.entitySupplier.get();
		if (saved != null) te.readAdditionalData(saved); // layer 2: BTA's own loader sets the fields
		TileEntityRenderer<TileEntity> renderer = TileEntityRenderDispatcher.instance.getRenderer(te);
		if (renderer == null) {
			BlockEntityRecorder.start();
			BlockEntityRecorder.note("no renderer (" + te.getClass().getSimpleName() + ")");
			return BlockEntityRecorder.stop();
		}
		te.tilePos = new TilePos(0, 0, 0);
		te.worldObj = WorldEmpty.INSTANCE;
		if (holder == null) holder = new net.minecraft.core.entity.EntityItem(WorldEmpty.INSTANCE);
		te.carriedBlock = new CarriedBlock(holder, block, meta, te); // getBlock()/getBlockMeta() read it first
		WorldClient world = mc.currentWorld;
		mc.currentWorld = WorldEmpty.INSTANCE; // flags and statues read it directly
		GLRenderer.pushFrame();
		BlockEntityRecorder.start();
		try {
			GLRenderer.modelM4f().identity();
			GLRenderer.enableState(net.minecraft.client.render.renderer.State.CULL_FACE); // as in the world pass
			GLRenderer.disableState(net.minecraft.client.render.renderer.State.BLEND);
			GLRenderer.setColor4f(1, 1, 1, 1);
			TileEntityRenderDispatcher.instance.renderTileEntity(GLRenderer.getTessellator(), te, 0, 0, 0, 0f);
		} finally {
			List<BlockEntityRecorder.Quad> quads = BlockEntityRecorder.stop();
			GLRenderer.getTessellator().drawing = false;
			GLRenderer.popFrame();
			mc.currentWorld = world;
			recorded = quads;
		}
		return recorded;
	}

	private static List<BlockEntityRecorder.Quad> recorded;
	private static net.minecraft.core.entity.Entity holder;

	private static String signature(List<BlockEntityRecorder.Quad> quads) {
		StringBuilder sb = new StringBuilder();
		for (BlockEntityRecorder.Quad q : quads) {
			sb.append(q.texture()).append(Arrays.toString(q.xyz())).append(Arrays.toString(q.uv())).append(q.argb()).append(';');
		}
		return sb.toString();
	}

	private static String textures(List<BlockEntityRecorder.Quad> quads) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (BlockEntityRecorder.Quad q : quads) counts.merge(q.texture() + (q.cull() ? "" : "(2-sided)") + (q.blend() ? "(blend)" : ""), 1, Integer::sum);
		return counts.toString();
	}

	private static String bounds(List<BlockEntityRecorder.Quad> quads) {
		if (quads.isEmpty()) return "";
		float[] min = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE}, max = {-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
		for (BlockEntityRecorder.Quad q : quads) {
			for (int i = 0; i < 12; i++) {
				min[i % 3] = Math.min(min[i % 3], q.xyz()[i]);
				max[i % 3] = Math.max(max[i % 3], q.xyz()[i]);
			}
		}
		return String.format(Locale.ROOT, "  bounds (%.3f %.3f %.3f)-(%.3f %.3f %.3f)", min[0], min[1], min[2], max[0], max[1], max[2]);
	}

	private static JsonArray toJson(List<BlockEntityRecorder.Quad> quads) {
		JsonArray a = new JsonArray();
		for (BlockEntityRecorder.Quad q : quads) {
			JsonObject o = new JsonObject();
			o.addProperty("texture", q.texture());
			JsonArray v = new JsonArray();
			for (int c = 0; c < 4; c++) {
				JsonArray p = new JsonArray();
				for (int i = 0; i < 3; i++) p.add(Math.round(q.xyz()[c * 3 + i] * 10000) / 10000.0);
				for (int i = 0; i < 2; i++) p.add(Math.round(q.uv()[c * 2 + i] * 100000) / 100000.0);
				v.add(p);
			}
			o.add("vertices", v);
			o.addProperty("color", String.format("%08x", q.argb()));
			if (!q.cull()) o.addProperty("doubleSided", true);
			if (q.blend()) o.addProperty("blend", true);
			o.addProperty("source", q.source());
			a.add(o);
		}
		return a;
	}

	/** The texture's pixels, read back from OpenGL (works for files, atlases and generated textures alike). */
	static BufferedImage readTexture(int texture) {
		if (texture < 0) return null;
		try {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
			int w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
			int h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
			if (w <= 0 || h <= 0) return null;
			ByteBuffer buf = BufferUtils.createByteBuffer(w * h * 4);
			GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
			BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
			for (int y = 0; y < h; y++) {
				for (int x = 0; x < w; x++) {
					int i = (y * w + x) * 4;
					img.setRGB(x, y, (buf.get(i + 3) & 0xFF) << 24 | (buf.get(i) & 0xFF) << 16 | (buf.get(i + 1) & 0xFF) << 8 | (buf.get(i + 2) & 0xFF));
				}
			}
			return img;
		} catch (Throwable t) {
			BlueMapClient.LOGGER.warn("te-spike: can't read texture {}", texture, t);
			return null;
		}
	}

	/** A tiny software renderer: three views (front, side-above, top) of the quads in a 1x1x1 block frame. */
	static final class Preview {
		private static final int VIEW = 256;

		static BufferedImage render(List<BlockEntityRecorder.Quad> quads, Map<Integer, BufferedImage> pixels) {
			BufferedImage img = new BufferedImage(VIEW * 3, VIEW, BufferedImage.TYPE_INT_ARGB);
			double[][] views = {{0, 0}, {Math.toRadians(-35), Math.toRadians(30)}, {0, Math.toRadians(90)}};
			for (int v = 0; v < views.length; v++) {
				float[] z = new float[VIEW * VIEW];
				Arrays.fill(z, Float.NEGATIVE_INFINITY);
				int ox = v * VIEW;
				for (int y = 0; y < VIEW; y++) for (int x = 0; x < VIEW; x++) {
					boolean edge = x == 0 || y == 0;
					img.setRGB(ox + x, y, edge ? 0xFF000000 : ((x / 16 + y / 16) % 2 == 0 ? 0xFF303040 : 0xFF383848));
				}
				for (BlockEntityRecorder.Quad q : quads) {
					double[][] s = new double[4][];
					for (int c = 0; c < 4; c++) s[c] = project(q.xyz()[c * 3], q.xyz()[c * 3 + 1], q.xyz()[c * 3 + 2], views[v][0], views[v][1]);
					BufferedImage tex = pixels.get(q.glTexture());
					triangle(img, z, ox, s, q, tex, 0, 1, 2);
					triangle(img, z, ox, s, q, tex, 0, 2, 3);
				}
			}
			return img;
		}

		/** Block space (-0.5..1.5 around the block) to screen; returns {sx, sy, depth}. */
		private static double[] project(double x, double y, double z, double yaw, double pitch) {
			x -= 0.5; y -= 0.5; z -= 0.5;
			double cx = Math.cos(yaw), sx = Math.sin(yaw);
			double rx = x * cx - z * sx, rz = x * sx + z * cx;
			double cp = Math.cos(pitch), sp = Math.sin(pitch);
			double ry = y * cp - rz * sp, rz2 = y * sp + rz * cp;
			double scale = VIEW / 2.0;
			return new double[] {VIEW / 2.0 + rx * scale, VIEW / 2.0 - ry * scale, rz2};
		}

		private static void triangle(BufferedImage img, float[] zbuf, int ox, double[][] s, BlockEntityRecorder.Quad q, BufferedImage tex, int a, int b, int c) {
			double area = (s[b][0] - s[a][0]) * (s[c][1] - s[a][1]) - (s[c][0] - s[a][0]) * (s[b][1] - s[a][1]);
			if (Math.abs(area) < 1e-9) return;
			boolean front = area < 0;
			if (!front && q.cull()) return;
			int minX = (int) Math.max(0, Math.floor(Math.min(s[a][0], Math.min(s[b][0], s[c][0]))));
			int maxX = (int) Math.min(VIEW - 1, Math.ceil(Math.max(s[a][0], Math.max(s[b][0], s[c][0]))));
			int minY = (int) Math.max(0, Math.floor(Math.min(s[a][1], Math.min(s[b][1], s[c][1]))));
			int maxY = (int) Math.min(VIEW - 1, Math.ceil(Math.max(s[a][1], Math.max(s[b][1], s[c][1]))));
			float[] uv = q.uv();
			for (int y = minY; y <= maxY; y++) for (int x = minX; x <= maxX; x++) {
				double px = x + 0.5, py = y + 0.5;
				double w0 = ((s[b][0] - px) * (s[c][1] - py) - (s[c][0] - px) * (s[b][1] - py)) / area;
				double w1 = ((s[c][0] - px) * (s[a][1] - py) - (s[a][0] - px) * (s[c][1] - py)) / area;
				double w2 = 1 - w0 - w1;
				if (w0 < 0 || w1 < 0 || w2 < 0) continue;
				float depth = (float) (w0 * s[a][2] + w1 * s[b][2] + w2 * s[c][2]);
				int zi = y * VIEW + x;
				if (depth < zbuf[zi] - 1e-5f) continue;
				int argb = 0xFFFF00FF;
				if (tex != null) {
					double u = w0 * uv[a * 2] + w1 * uv[b * 2] + w2 * uv[c * 2];
					double v = w0 * uv[a * 2 + 1] + w1 * uv[b * 2 + 1] + w2 * uv[c * 2 + 1];
					int tx = Math.floorMod((int) Math.floor(u * tex.getWidth()), tex.getWidth());
					int ty = Math.floorMod((int) Math.floor(v * tex.getHeight()), tex.getHeight());
					argb = tex.getRGB(tx, ty);
				}
				argb = tint(argb, q.argb());
				if ((argb >>> 24) < 26) continue;
				if (!front) argb = darken(argb);
				zbuf[zi] = depth;
				img.setRGB(ox + x, y, argb | 0xFF000000);
			}
		}

		private static int tint(int a, int b) {
			int out = 0;
			for (int shift = 0; shift < 32; shift += 8) out |= (((a >>> shift) & 0xFF) * ((b >>> shift) & 0xFF) / 255) << shift;
			return out;
		}

		private static int darken(int argb) {
			return (argb & 0xFF000000) | (((argb >> 16) & 0xFF) * 6 / 10) << 16 | (((argb >> 8) & 0xFF) * 6 / 10) << 8 | ((argb & 0xFF) * 6 / 10);
		}
	}

}
