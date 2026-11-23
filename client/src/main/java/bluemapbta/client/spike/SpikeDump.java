package bluemapbta.client.spike;

import bluemapbta.client.BlueMapClient;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.BlockModelDispatcher;
import net.minecraft.client.render.texture.stitcher.AtlasStitcher;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.collection.NamespaceID;
import net.minecraft.core.world.pos.TilePos;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Phase 4 spike: renders every registered block (metadata 0-255) into a {@link RecordingTessellator} inside a
 * {@link FakeWorld}, maps the recorded atlas UVs back to source textures, and writes everything to
 * {@code bluemap-bta/spike.zip}. The output is analysed on the VM to decide whether recording renderers can
 * replace hand-written models.
 */
public final class SpikeDump {

	private static final int X = 0, Y = 64, Z = 0;
	private static final int META_VALUES = 256;
	/** Neighbour variants are only rendered for the low metadata values, which is where block states live. */
	private static final int VARIANT_META_VALUES = 16;
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private SpikeDump() {}

	public static void run(Path dataFolder) throws IOException {
		long start = System.currentTimeMillis();
		AtlasStitcher atlas = TextureRegistry.worldAtlas;
		IconIndex icons = new IconIndex(atlas);

		RecordingTessellator tess = new RecordingTessellator();
		FakeWorld world = new FakeWorld();
		BlockModelDispatcher dispatcher = BlockModelDispatcher.getInstance();
		TilePos pos = new TilePos(X, Y, Z);

		JsonArray blocksJson = new JsonArray();
		Set<IconCoordinate> usedIcons = new LinkedHashSet<>();
		int renders = 0, errors = 0;

		List<Block<?>> blocks = new ArrayList<>(Blocks.blockMap.values());
		blocks.sort(Comparator.comparingInt(Block::id));
		for (Block<?> block : blocks) {
			JsonObject b = new JsonObject();
			b.addProperty("id", block.id());
			b.addProperty("key", block.namespaceId().toString());
			b.addProperty("solidRender", block.isSolidRender());
			b.addProperty("translucent", Blocks.translucent[block.id()]);
			b.addProperty("lightEmission", Blocks.lightEmission[block.id()]);

			BlockModel<?> model;
			try {
				model = dispatcher.getDispatch(block);
			} catch (Throwable t) {
				b.addProperty("modelError", describe(t));
				blocksJson.add(b);
				errors++;
				continue;
			}
			b.addProperty("model", model == null ? "null" : model.getClass().getName());
			if (model != null) {
				try { b.addProperty("renderLayer", model.renderLayer()); } catch (Throwable ignored) {}
			}

			// Identical results for different metadata values are stored once.
			JsonArray results = new JsonArray();
			Map<String, JsonObject> byContent = new LinkedHashMap<>();
			for (String variant : List.of("alone", "ring", "column")) {
				int metas = variant.equals("alone") ? META_VALUES : VARIANT_META_VALUES;
				for (int meta = 0; meta < metas; meta++) {
					world.clear();
					world.set(X, Y, Z, block, meta);
					if (variant.equals("ring")) {
						world.set(X + 1, Y, Z, block, meta);
						world.set(X - 1, Y, Z, block, meta);
						world.set(X, Y, Z + 1, block, meta);
						world.set(X, Y, Z - 1, block, meta);
					} else if (variant.equals("column")) {
						world.set(X, Y + 1, Z, block, meta);
						world.set(X, Y - 1, Z, block, meta);
					}

					tess.reset();
					String content;
					JsonObject body = new JsonObject();
					renders++;
					try {
						boolean drawn = model != null && model.render(tess, world, pos);
						body.addProperty("drawn", drawn);
						body.addProperty("mode", String.valueOf(tess.mode()));
						body.add("quads", quads(tess.vertices(), icons, usedIcons));
					} catch (Throwable t) {
						body.addProperty("error", describe(t));
						errors++;
					}
					content = variant + "|" + GSON.toJson(body);
					JsonObject r = byContent.get(content);
					if (r == null) {
						r = body.deepCopy();
						r.addProperty("variant", variant);
						r.add("metas", new JsonArray());
						byContent.put(content, r);
						results.add(r);
					}
					r.getAsJsonArray("metas").add(meta);
				}
			}
			b.add("renders", results);
			blocksJson.add(b);
		}

		JsonObject info = new JsonObject();
		info.addProperty("format", 1);
		info.addProperty("atlasWidth", atlas.getAtlasWidth());
		info.addProperty("atlasHeight", atlas.getAtlasHeight());
		info.add("atlasLayers", GSON.toJsonTree(atlas.idToLayerMap));
		info.addProperty("icons", atlas.iconMap.size());
		info.addProperty("blocks", blocks.size());
		info.addProperty("renders", renders);
		info.addProperty("errors", errors);
		info.addProperty("unmatchedUvQuads", icons.unmatched);
		JsonArray mods = new JsonArray();
		for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
			mods.add(mod.getMetadata().getId() + " " + mod.getMetadata().getVersion().getFriendlyString());
		}
		info.add("mods", mods);

		Path zip = dataFolder.resolve("spike.zip");
		Files.createDirectories(dataFolder);
		Path tmp = dataFolder.resolve("spike.zip.tmp");
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp))) {
			putText(out, "blocks.json", GSON.toJson(blocksJson));
			putText(out, "info.json", new GsonBuilder().setPrettyPrinting().create().toJson(info));
			writeTextures(out, atlas, usedIcons);
		}
		Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

		BlueMapClient.LOGGER.info("BlueMap for BTA spike: {} blocks, {} renders, {} errors, {} textures, written to {} in {} ms",
				blocks.size(), renders, errors, usedIcons.size(), zip, System.currentTimeMillis() - start);
	}

	private static JsonArray quads(List<RecordingTessellator.Vertex> vertices, IconIndex icons, Set<IconCoordinate> usedIcons) {
		JsonArray quads = new JsonArray();
		for (int i = 0; i + 3 < vertices.size(); i += 4) {
			List<RecordingTessellator.Vertex> q = vertices.subList(i, i + 4);
			double cu = 0, cv = 0;
			for (RecordingTessellator.Vertex vx : q) { cu += vx.u() / 4; cv += vx.v() / 4; }
			IconCoordinate icon = icons.find(cu, cv);

			JsonObject quad = new JsonObject();
			if (icon != null) {
				quad.addProperty("tex", icon.namespaceId.toString());
				usedIcons.add(icon);
			}
			JsonArray verts = new JsonArray();
			for (RecordingTessellator.Vertex vx : q) {
				JsonArray a = new JsonArray();
				a.add(round(vx.x() - X));
				a.add(round(vx.y() - Y));
				a.add(round(vx.z() - Z));
				if (icon != null) {
					a.add(round((vx.u() - icon.getIconUMin()) / icon.getIconUSize() * 16));
					a.add(round((vx.v() - icon.getIconVMin()) / icon.getIconVSize() * 16));
				} else {
					a.add(vx.u());
					a.add(vx.v());
				}
				a.add(String.format("%08x", vx.color()));
				verts.add(a);
			}
			quad.add("v", verts);
			RecordingTessellator.Vertex first = q.get(0);
			if (first.hasNormal()) {
				JsonArray n = new JsonArray();
				n.add(first.nx()); n.add(first.ny()); n.add(first.nz());
				quad.add("n", n);
			}
			if (first.shade() != -1) quad.addProperty("shade", first.shade());
			quads.add(quad);
		}
		if (vertices.size() % 4 != 0) {
			JsonObject leftover = new JsonObject();
			leftover.addProperty("leftoverVertices", vertices.size() % 4);
			quads.add(leftover);
		}
		return quads;
	}

	private static double round(double d) {
		return Math.round(d * 10000) / 10000.0;
	}

	private static String describe(Throwable t) {
		StringWriter sw = new StringWriter();
		t.printStackTrace(new PrintWriter(sw));
		String[] lines = sw.toString().split("\n");
		return String.join("\n", Arrays.copyOf(lines, Math.min(lines.length, 8)));
	}

	private static void putText(ZipOutputStream out, String name, String text) throws IOException {
		out.putNextEntry(new ZipEntry(name));
		out.write(text.getBytes(StandardCharsets.UTF_8));
		out.closeEntry();
	}

	/** Each used icon, cropped from every atlas layer (colour, and any extra layers such as emissive maps). */
	private static void writeTextures(ZipOutputStream out, AtlasStitcher atlas, Set<IconCoordinate> icons) throws IOException {
		for (Map.Entry<String, BufferedImage> layer : atlas.layerImageMap.entrySet()) {
			BufferedImage image = layer.getValue();
			if (image == null) continue;
			for (IconCoordinate icon : icons) {
				if (icon.iconX + icon.width > image.getWidth() || icon.iconY + icon.height > image.getHeight()) continue;
				BufferedImage crop = image.getSubimage(icon.iconX, icon.iconY, icon.width, icon.height);
				NamespaceID id = icon.namespaceId;
				out.putNextEntry(new ZipEntry("textures/" + layer.getKey() + "/" + id.namespace() + "/" + id.value() + ".png"));
				ByteArrayOutputStream bytes = new ByteArrayOutputStream();
				ImageIO.write(crop, "png", bytes);
				bytes.writeTo(out);
				out.closeEntry();
			}
		}
	}

	/** Finds the atlas icon that contains a UV coordinate. */
	private static final class IconIndex {
		private static final int CELL = 16;
		private final Map<Long, List<IconCoordinate>> cells = new HashMap<>();
		private final int width, height;
		int unmatched;

		IconIndex(AtlasStitcher atlas) {
			width = atlas.getAtlasWidth();
			height = atlas.getAtlasHeight();
			for (IconCoordinate icon : atlas.iconMap.values()) {
				for (int cx = icon.iconX / CELL; cx <= (icon.iconX + icon.width - 1) / CELL; cx++) {
					for (int cy = icon.iconY / CELL; cy <= (icon.iconY + icon.height - 1) / CELL; cy++) {
						cells.computeIfAbsent((long) cx << 32 | cy, k -> new ArrayList<>(1)).add(icon);
					}
				}
			}
		}

		IconCoordinate find(double u, double v) {
			int px = (int) Math.floor(u * width), py = (int) Math.floor(v * height);
			List<IconCoordinate> candidates = cells.get((long) (px / CELL) << 32 | (py / CELL));
			if (candidates != null) {
				for (IconCoordinate icon : candidates) {
					if (px >= icon.iconX && px < icon.iconX + icon.width && py >= icon.iconY && py < icon.iconY + icon.height)
						return icon;
				}
			}
			unmatched++;
			return null;
		}
	}

}
