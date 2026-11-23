package bluemapbta.client.export;

import bluemapbta.client.BlueMapClient;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.render.block.color.BlockColor;
import net.minecraft.client.render.block.color.BlockColorCustom;
import net.minecraft.client.render.block.color.BlockColorDispatcher;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.BlockModelDispatcher;
import net.minecraft.client.render.block.model.BlockModelEmpty;
import net.minecraft.client.render.block.model.BlockModelFluid;
import net.minecraft.client.render.colorizer.ColorMap;
import net.minecraft.client.render.colorizer.Colorizer;
import net.minecraft.client.render.colorizer.Colorizers;
import net.minecraft.client.render.texturepack.TexturePack;
import net.minecraft.client.render.texture.stitcher.AtlasStitcher;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.collection.NamespaceID;
import net.minecraft.core.util.helper.Side;
import net.minecraft.core.world.Dimension;
import net.minecraft.core.world.season.Seasons;
import net.minecraft.core.world.pos.TilePos;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Exports a BlueMap resource pack from the running client: every registered block (mods included) is rendered for
 * each metadata value into a {@link RecordingTessellator}, and the recorded faces become raw-face ({@code quads})
 * models of the BlueMap for BTA fork (see the fork's {@code docs/bta-resource-pack.md}).
 * <p>
 * The pack is written to {@code <instance>/bluemap-bta/bta-extracted.zip} and only rebuilt when the mod list or the
 * loaded block textures change.
 */
public final class PackExporter {

	/** Bump to force a re-export after changing what the exporter writes. */
	private static final int FORMAT = 6;
	public static final String PACK_FILE = "bta-extracted.zip";
	private static final String INFO_FILE = "bluemap-bta-extract.json";
	private static final String NAMESPACE = "bluemap-bta";

	private static final int META_VALUES = 256;
	private static final int WHITE = 0xFFFFFF;
	/** Positions the blocks are rendered at; three, to detect and remove BTA's position-dependent plant offset. */
	private static final int[][] POSITIONS = {{0, 64, 0}, {37, 70, -21}, {-58, 90, 113}};
	private static final double EPSILON = 1e-4;

	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private final AtlasStitcher atlas = TextureRegistry.worldAtlas;
	private final RecordingTessellator tess = new RecordingTessellator();
	private final FakeWorld world = new FakeWorld();
	private final BlockModelDispatcher models = BlockModelDispatcher.getInstance();
	private final BlockColorDispatcher colors = BlockColorDispatcher.getInstance();
	private final IconIndex icons;
	private final Set<IconCoordinate> atlasIcons = new HashSet<>(atlas.iconMap.values());

	/** Atlas icons whose colour layer is written as a texture. */
	private final Set<IconCoordinate> usedIcons = new LinkedHashSet<>();
	/** Icons whose tint mask only covers part of the texture: written a second time as a tinted overlay. */
	private final Set<IconCoordinate> overlayIcons = new LinkedHashSet<>();
	private final Map<IconCoordinate, MaskCoverage> maskCoverage = new HashMap<>();
	private final List<String> warnings = new ArrayList<>();

	// Incremental export state (main thread only; see step)
	private final Path zip;
	private final String fingerprint;
	private final int generation = TextureRegistry.reloadGeneration;
	private final long startTime = System.currentTimeMillis();
	private final List<Block<?>> blocks;
	private int blockIndex = 0;
	private int meta = 0;
	private BlockExport current;
	private final Map<String, String> files = new LinkedHashMap<>(); // zip path -> JSON text
	private final JsonObject blockColors = new JsonObject();
	private final JsonObject blockProperties = new JsonObject();
	private final List<String> exportedKeys = new ArrayList<>();
	private final List<String> skipped = new ArrayList<>();
	private int modelCount = 0;
	private boolean writing;

	private PackExporter(Path zip, String fingerprint) {
		this.zip = zip;
		this.fingerprint = fingerprint;
		this.icons = new IconIndex(atlas);
		this.blocks = new ArrayList<>(Blocks.blockMap.values());
		this.blocks.sort(Comparator.comparingInt(Block::id));
	}

	/** Starts an export unless the existing pack is up to date; returns the running export, or null. */
	public static PackExporter start(Path dataFolder) {
		Path zip = dataFolder.resolve(PACK_FILE);
		String fingerprint = fingerprint();
		if (fingerprint.equals(readFingerprint(zip))) {
			BlueMapClient.LOGGER.info("BlueMap for BTA: {} is up to date", zip);
			return null;
		}
		BlueMapClient.LOGGER.info("BlueMap for BTA: exporting the resource pack in the background ...");
		return new PackExporter(zip, fingerprint);
	}

	/** True if the game reloaded its textures or models since this export started; it must start over. */
	public boolean isOutdated() {
		return TextureRegistry.reloadGeneration != generation;
	}

	/**
	 * Works on the export on the main thread (BTA's block renderers share state with the game's chunk rendering, so
	 * they can't run elsewhere) for about {@code budgetNanos}, then returns. Returns true once all blocks are done and
	 * the pack is being written (on a background thread: that part touches no game state).
	 */
	public boolean step(long budgetNanos) {
		if (writing) return true;
		long deadline = System.nanoTime() + budgetNanos;
		while (System.nanoTime() < deadline) {
			if (blockIndex >= blocks.size()) {
				startWriting();
				return true;
			}
			stepBlock(blocks.get(blockIndex));
		}
		return false;
	}

	/** One unit of work on a block: one metadata value, or the whole block for fluids and skipped blocks. */
	private void stepBlock(Block<?> block) {
		String key = block.namespaceId().toString();
		BlockModel<?> model = models.getDispatch(block);
		if (block == Blocks.AIR) {
			nextBlock();
			return;
		}
		if (model == null || model instanceof BlockModelEmpty) {
			skipped.add(key); // drawn elsewhere (tile entities); the placeholder pack stays the fallback
			nextBlock();
			return;
		}
		if (model instanceof BlockModelFluid) {
			try {
				exportFluid(block, model);
				exportedKeys.add(key);
				modelCount++;
			} catch (Throwable t) {
				warnings.add(key + ": " + t);
			}
			nextBlock();
			return;
		}

		try {
			if (current == null) current = new BlockExport(colors.getDispatch(block));
			exportMeta(current, block, model, meta);
			if (++meta < META_VALUES) return;
			current.cullsIdentical = cullsIdentical(block, model);
			finishBlock(block, current);
		} catch (Throwable t) {
			warnings.add(key + ": " + t);
		}
		nextBlock();
	}

	private void nextBlock() {
		blockIndex++;
		meta = 0;
		current = null;
	}

	private void finishBlock(Block<?> block, BlockExport export) {
		NamespaceID id = block.namespaceId();
		String key = id.toString();
		String modelBase = NAMESPACE + ":extracted/" + id.namespace() + "/" + id.value();
		JsonObject variants = new JsonObject();
		for (int meta = 0; meta < META_VALUES; meta++) {
			int index = export.modelIndexByMeta[meta];
			if (meta > 0 && index == export.modelIndexByMeta[0]) continue;
			JsonObject variant = new JsonObject();
			variant.addProperty("model", modelBase + "/" + index);
			variants.add(meta == 0 ? "" : "meta=" + meta, variant);
		}
		JsonObject blockState = new JsonObject();
		blockState.add("variants", variants);
		files.put("assets/" + id.namespace() + "/blockstates/" + id.value() + ".json", GSON.toJson(blockState));
		for (int i = 0; i < export.models.size(); i++) {
			files.put("assets/" + NAMESPACE + "/models/extracted/" + id.namespace() + "/" + id.value() + "/" + i + ".json",
					export.models.get(i));
		}
		modelCount += export.models.size();

		export.writeColors(key, blockColors);
		JsonObject props = new JsonObject();
		// BTA darkens corners next to solid blocks only (Block.solid(); not glass, leaves, slabs, ...)
		props.addProperty("occluding", block.solid());
		if (export.randomOffset) props.addProperty("randomOffset", true);
		if (export.cullsIdentical) props.addProperty("cullingIdentical", true);
		blockProperties.add(key, props);
		exportedKeys.add(key);
	}

	/** Copies what the pack needs from the game (main thread), then encodes and writes the zip on a background thread. */
	private void startWriting() {
		writing = true;
		JsonObject info = new JsonObject();
		info.addProperty("format", FORMAT);
		info.addProperty("fingerprint", fingerprint);
		JsonArray mods = new JsonArray();
		for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
			JsonObject m = new JsonObject();
			m.addProperty("id", mod.getMetadata().getId());
			m.addProperty("version", mod.getMetadata().getVersion().getFriendlyString());
			mods.add(m);
		}
		info.add("mods", mods);
		info.addProperty("models", modelCount);
		info.addProperty("textures", usedIcons.size());
		info.add("exportedBlocks", GSON.toJsonTree(exportedKeys));
		info.add("skippedBlocks", GSON.toJsonTree(skipped));
		info.add("warnings", GSON.toJsonTree(warnings));

		Map<String, BufferedImage> images = copyTextures();
		Map<String, String> texts = new LinkedHashMap<>();
		texts.put(INFO_FILE, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(info));
		texts.putAll(files);
		texts.put("assets/minecraft/blockColors.json", GSON.toJson(blockColors));
		texts.put("assets/minecraft/blockProperties.json", GSON.toJson(blockProperties));
		long renderMillis = System.currentTimeMillis() - startTime;
		int exported = exportedKeys.size();

		Thread writer = new Thread(() -> {
			try {
				Files.createDirectories(zip.toAbsolutePath().getParent());
				Path tmp = zip.resolveSibling(PACK_FILE + ".tmp");
				try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp))) {
					for (Map.Entry<String, String> file : texts.entrySet()) putText(out, file.getKey(), file.getValue());
					for (Map.Entry<String, BufferedImage> image : images.entrySet()) putImage(out, image.getKey(), image.getValue());
				}
				Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
				BlueMapClient.LOGGER.info("BlueMap for BTA: exported {} blocks ({} models, {} textures, {} skipped, {} warnings) to {} ({} ms rendering, {} ms total)",
						exported, modelCount, usedIcons.size(), skipped.size(), warnings.size(), zip,
						renderMillis, System.currentTimeMillis() - startTime);
				for (String warning : warnings) BlueMapClient.LOGGER.warn("BlueMap for BTA export: {}", warning);
			} catch (Throwable t) {
				BlueMapClient.LOGGER.error("BlueMap for BTA: writing the resource pack failed", t);
			}
		}, "BlueMap-BTA-PackWriter");
		writer.setDaemon(false);
		writer.start();
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Blocks

	/** A face as BlueMap will render it: corners in model units (0-16), texture UVs in texture units (0-16). */
	private record Face(double[][] corners, IconCoordinate icon, double[][] uvs, int vertexColor, Side side) {}

	private final class BlockExport {
		final BlockColor blockColor;
		final Map<String, Integer> modelIndex = new HashMap<>();
		final List<String> models = new ArrayList<>();
		final int[] modelIndexByMeta = new int[META_VALUES];
		/** Tint per metadata value (RGB), or -1 if none. */
		final int[] tintByMeta = new int[META_VALUES];
		boolean randomOffset;
		boolean cullsIdentical;

		BlockExport(BlockColor blockColor) {
			this.blockColor = blockColor;
		}

		void writeColors(String key, JsonObject blockColors) {
			int first = -1;
			boolean uniform = true;
			for (int tint : tintByMeta) {
				if (tint < 0) continue;
				if (first < 0) first = tint;
				else if (tint != first) uniform = false;
			}
			if (first < 0) return;
			if (uniform) {
				blockColors.addProperty(key, hex(first));
				return;
			}
			for (int meta = 0; meta < META_VALUES; meta++) {
				if (tintByMeta[meta] >= 0) blockColors.addProperty(key + "[meta=" + meta + "]", hex(tintByMeta[meta]));
			}
		}
	}

	private void exportMeta(BlockExport export, Block<?> block, BlockModel<?> model, int meta) {
		BlockColor blockColor = export.blockColor;
		Map<String, Integer> modelIndex = export.modelIndex;
		int light = Blocks.lightEmission[block.id()];
		{
			List<Face> faces = render(block, model, meta, POSITIONS[0], false);

			// BTA shifts some plants by a position-dependent offset. If the other positions give the same faces
			// shifted by the expected amounts, remove the offset and let BlueMap apply its own random offset.
			double[] offset = positionOffset(block, model, meta, faces);
			if (offset != null) {
				faces = translate(faces, -offset[0], -offset[1], -offset[2]);
				export.randomOffset = true;
			}

			int tint = -1;
			JsonArray quads = new JsonArray();
			for (Face face : faces) {
				int faceTint = faceTint(face, blockColor, model, meta);
				if (faceTint >= 0) {
					if (tint >= 0 && tint != faceTint) {
						warnings.add(block.namespaceId() + " meta " + meta + ": several tint colours, using " + hex(tint));
					}
					if (tint < 0) tint = faceTint;
				}
				addQuads(quads, face, faceTint >= 0, light);
			}
			export.tintByMeta[meta] = tint;

			JsonObject modelJson = new JsonObject();
			JsonObject textures = new JsonObject();
			IconCoordinate particle = particleTexture(model, meta, faces);
			if (particle != null) textures.addProperty("particle", texturePath(particle));
			modelJson.add("textures", textures);
			// BTA only shades the corners of a block's faces if its occlusion strength is above 0 (opaque cubes)
			if (!receivesAmbientOcclusion(block, meta)) modelJson.addProperty("ambientocclusion", false);
			modelJson.add("quads", quads);
			String text = GSON.toJson(modelJson);
			Integer index = modelIndex.get(text);
			if (index == null) {
				index = export.models.size();
				export.models.add(text);
				modelIndex.put(text, index);
			}
			export.modelIndexByMeta[meta] = index;
		}
	}

	/**
	 * Tints of colorizer-based blocks (grass, leaves, water, ...): BTA loads its colormaps per dimension and season
	 * when a world loads, and the export may run at the title screen or in any world and season. So the summer
	 * overworld colormap is loaded here (the same file {@code Colorizer.setup} would pick) and sampled at the fake
	 * world's temperature and humidity; the game's own colorizers are never changed. Phase 5: real colormaps.
	 */
	private final Map<Colorizer, Integer> summerColors = new HashMap<>();
	private int summerColor(Colorizer colorizer) {
		return summerColors.computeIfAbsent(colorizer, c -> {
			for (String file : List.of("overworld_summer", "default")) {
				String path = "/assets/minecraft/textures/colormap/" + c.name + "/" + file + ".png";
				TexturePack pack = Colorizers.findTexturePackWithFile(Colorizers.mc, path);
				if (pack == null) continue;
				ColorMap map = Colorizers.loadColorData(pack, path);
				if (map == null) continue;
				return map.getColor(FakeWorld.TEMPERATURE, FakeWorld.HUMIDITY) & WHITE;
			}
			warnings.add("no colormap for " + c.name);
			return -1;
		});
	}

	/**
	 * Fluids go to BlueMap's liquid renderer, which shapes the surface from the neighbouring fluid levels (BTA keeps
	 * the level in the metadata) and hides faces between blocks of the same fluid. The textures are the ones BTA
	 * draws on the top (still) and sides (flowing) of a lone source block.
	 */
	private void exportFluid(Block<?> block, BlockModel<?> model) {
		List<Face> faces = render(block, model, 0, POSITIONS[0], false);
		IconCoordinate still = null, flow = null;
		int tint = -1;
		BlockColor blockColor = colors.getDispatch(block);
		for (Face face : faces) {
			if (face.side == Side.posY && still == null) still = face.icon;
			if (face.side == Side.posX && flow == null) flow = face.icon;
			if (tint < 0) tint = faceTint(face, blockColor, model, 0);
		}
		if (still == null) still = flow;
		if (flow == null) flow = still;
		if (still == null) throw new IllegalStateException("fluid draws no faces");
		usedIcons.add(still);
		usedIcons.add(flow);

		NamespaceID id = block.namespaceId();
		String modelPath = NAMESPACE + ":extracted/" + id.namespace() + "/" + id.value() + "/fluid";
		JsonObject textures = new JsonObject();
		textures.addProperty("particle", texturePath(still));
		textures.addProperty("still", texturePath(still));
		textures.addProperty("flow", texturePath(flow));
		JsonObject modelJson = new JsonObject();
		modelJson.add("textures", textures);
		files.put("assets/" + NAMESPACE + "/models/extracted/" + id.namespace() + "/" + id.value() + "/fluid.json", GSON.toJson(modelJson));

		JsonObject variant = new JsonObject();
		variant.addProperty("renderer", "bluemap:liquid");
		variant.addProperty("model", modelPath);
		JsonObject variants = new JsonObject();
		variants.add("", variant);
		JsonObject blockState = new JsonObject();
		blockState.add("variants", variants);
		files.put("assets/" + id.namespace() + "/blockstates/" + id.value() + ".json", GSON.toJson(blockState));

		String key = id.toString();
		if (tint >= 0) blockColors.addProperty(key, hex(tint));
		JsonObject props = new JsonObject();
		props.addProperty("fluid", fluidGroup(block));
		props.addProperty("occluding", block.solid());
		blockProperties.add(key, props);
	}

	/** Blocks of one fluid (still and flowing water) share a material; the group is named after its first block. */
	private final Map<Object, String> fluidGroups = new HashMap<>();
	private String fluidGroup(Block<?> block) {
		return fluidGroups.computeIfAbsent(block.getMaterial(), material -> block.namespaceId().toString());
	}

	private boolean receivesAmbientOcclusion(Block<?> block, int meta) {
		world.clear();
		world.set(POSITIONS[0][0], POSITIONS[0][1], POSITIONS[0][2], block, meta);
		return block.getAmbientOcclusionStrength(world, new TilePos(POSITIONS[0][0], POSITIONS[0][1], POSITIONS[0][2])) > 0;
	}

	/** BTA's own particle texture for the block (deterministic, unlike the order BTA draws faces in). */
	private IconCoordinate particleTexture(BlockModel<?> model, int meta, List<Face> faces) {
		try {
			IconCoordinate particle = model.getParticleTexture(Side.TOP, meta);
			if (particle != null && atlasIcons.contains(particle)) {
				usedIcons.add(particle);
				return particle;
			}
		} catch (RuntimeException ignored) {}
		return faces.isEmpty() ? null : faces.get(0).icon();
	}

	/** Renders one block alone (surrounded by air) and returns its faces, relative to the block. */
	private List<Face> render(Block<?> block, BlockModel<?> model, int meta, int[] at, boolean sameBlockEast) {
		world.clear();
		world.set(at[0], at[1], at[2], block, meta);
		if (sameBlockEast) world.set(at[0] + 1, at[1], at[2], block, meta);
		tess.reset();
		model.render(tess, world, new TilePos(at[0], at[1], at[2]));

		List<RecordingTessellator.Vertex> vertices = tess.vertices();
		List<Face> faces = new ArrayList<>(vertices.size() / 4);
		for (int i = 0; i + 3 < vertices.size(); i += 4) {
			List<RecordingTessellator.Vertex> q = vertices.subList(i, i + 4);
			double cu = 0, cv = 0;
			for (RecordingTessellator.Vertex v : q) { cu += v.u() / 4; cv += v.v() / 4; }
			IconCoordinate icon = icons.find(cu, cv);
			if (icon == null) continue;

			double[][] corners = new double[4][];
			double[][] uvs = new double[4][];
			for (int j = 0; j < 4; j++) {
				RecordingTessellator.Vertex v = q.get(j);
				corners[j] = new double[] {(v.x() - at[0]) * 16, (v.y() - at[1]) * 16, (v.z() - at[2]) * 16};
				uvs[j] = new double[] {
						(v.u() - icon.getIconUMin()) / icon.getIconUSize() * 16,
						(v.v() - icon.getIconVMin()) / icon.getIconVSize() * 16
				};
			}

			// BlueMap shows a face from the side where its corners run counter-clockwise; BTA's normal is the truth.
			RecordingTessellator.Vertex first = q.get(0);
			double[] n = normal(corners);
			if (first.hasNormal() && n[0] * first.nx() + n[1] * first.ny() + n[2] * first.nz() < 0) {
				Collections.reverse(Arrays.asList(corners));
				Collections.reverse(Arrays.asList(uvs));
				n = normal(corners);
			}

			faces.add(new Face(corners, icon, uvs, averageColor(q), side(n)));
		}
		return faces;
	}

	/**
	 * Detects BTA's position-dependent offset: returns the offset (model units) of the render at the first position,
	 * or null if the block's faces don't move with the position.
	 */
	private double[] positionOffset(Block<?> block, BlockModel<?> model, int meta, List<Face> atFirst) {
		if (atFirst.isEmpty()) return null;
		double[] expected0 = btaOffset(POSITIONS[0]);
		for (int p = 1; p < POSITIONS.length; p++) {
			List<Face> other = render(block, model, meta, POSITIONS[p], false);
			double[] delta = translation(atFirst, other);
			if (delta == null) return null; // not a pure translation: leave as rendered
			if (Math.abs(delta[0]) < EPSILON && Math.abs(delta[1]) < EPSILON && Math.abs(delta[2]) < EPSILON) return null;

			double[] expected = btaOffset(POSITIONS[p]);
			if (Math.abs(delta[0] - (expected[0] - expected0[0])) > 0.01 ||
					Math.abs(delta[2] - (expected[2] - expected0[2])) > 0.01) {
				warnings.add(block.namespaceId() + " meta " + meta + ": moves with its position in an unknown way, exported as rendered");
				return null;
			}
		}
		// BTA's vertical offset only ever moves plants down (y factor unknown, measured): use the first pair
		List<Face> second = render(block, model, meta, POSITIONS[1], false);
		double[] delta = translation(atFirst, second);
		double[] expected1 = btaOffset(POSITIONS[1]);
		double dyUnit = expected1[1] - expected0[1];
		double yScale = Math.abs(dyUnit) < EPSILON || delta == null ? 0 : delta[1] / dyUnit;
		return new double[] {expected0[0], expected0[1] * yScale, expected0[2]};
	}

	/**
	 * BTA's plant offset in model units, the same hash as BTA's shifted block models. The y component is the
	 * unscaled factor (range -1..0); {@link #positionOffset} measures its scale.
	 */
	private static double[] btaOffset(int[] at) {
		long seed = (long) at[0] * 3129871L ^ (long) at[2] * 116129781L ^ (long) at[1];
		seed = seed * seed * 42317861L + seed * 11L;
		double dx = (((seed >> 16) & 15L) / 15.0 - 0.5) * 0.5;
		double dy = ((seed >> 20) & 15L) / 15.0 - 1.0;
		double dz = (((seed >> 24) & 15L) / 15.0 - 0.5) * 0.5;
		return new double[] {dx * 16, dy * 16, dz * 16};
	}

	/** If {@code b} equals {@code a} moved by one common vector (model units), returns that vector, else null. */
	private static double[] translation(List<Face> a, List<Face> b) {
		if (a.size() != b.size()) return null;
		if (a.isEmpty()) return new double[3];
		double[] d = {
				b.get(0).corners[0][0] - a.get(0).corners[0][0],
				b.get(0).corners[0][1] - a.get(0).corners[0][1],
				b.get(0).corners[0][2] - a.get(0).corners[0][2]
		};
		for (int i = 0; i < a.size(); i++) {
			Face fa = a.get(i), fb = b.get(i);
			if (fa.icon != fb.icon) return null;
			for (int j = 0; j < 4; j++) {
				for (int k = 0; k < 3; k++) {
					if (Math.abs(fb.corners[j][k] - fa.corners[j][k] - d[k]) > 0.01) return null;
				}
				if (Math.abs(fb.uvs[j][0] - fa.uvs[j][0]) > 0.01 || Math.abs(fb.uvs[j][1] - fa.uvs[j][1]) > 0.01) return null;
			}
		}
		return d;
	}

	private static List<Face> translate(List<Face> faces, double dx, double dy, double dz) {
		List<Face> moved = new ArrayList<>(faces.size());
		for (Face f : faces) {
			double[][] corners = new double[4][];
			for (int j = 0; j < 4; j++) corners[j] = new double[] {f.corners[j][0] + dx, f.corners[j][1] + dy, f.corners[j][2] + dz};
			moved.add(new Face(corners, f.icon, f.uvs, f.vertexColor, f.side));
		}
		return moved;
	}

	/** True if the block hides its east face against the same block, without being a full opaque cube. */
	private boolean cullsIdentical(Block<?> block, BlockModel<?> model) {
		if (block.isSolidRender()) return false; // culls everything anyway (decided from the model)
		long alone = render(block, model, 0, POSITIONS[0], false).stream().filter(f -> f.side == Side.EAST).count();
		long paired = render(block, model, 0, POSITIONS[0], true).stream().filter(f -> f.side == Side.EAST).count();
		return paired < alone;
	}

	/**
	 * The face's tint (RGB) or -1. Like BTA, a tint only applies where the texture's tint mask allows.
	 * <ul>
	 * <li>Colorizer blocks (grass, leaves, water): the summer colour from {@link #summerColor}, on the faces BTA
	 * colours (a non-white recorded vertex colour, or a colour index for that side). The recorded colour itself isn't
	 * used: it is whatever season the game's colorizers are in right now, or white at the title screen.</li>
	 * <li>Other blocks: the recorded vertex colour (e.g. redstone power), else BTA's block colour for that side.</li>
	 * </ul>
	 */
	private int faceTint(Face face, BlockColor blockColor, BlockModel<?> model, int meta) {
		if (mask(face.icon) == MaskCoverage.NONE) return -1;
		int vertex = face.vertexColor & WHITE;

		if (blockColor instanceof BlockColorCustom custom) {
			boolean coloured = vertex != WHITE || colorIndex(face, model, meta) >= 0;
			return coloured ? summerColor(custom.colorizer) : -1;
		}

		if (vertex != WHITE) return vertex;
		if (blockColor == null) return -1;
		int colorIndex = colorIndex(face, model, meta);
		if (colorIndex < 0) return -1;
		TilePos pos = new TilePos(POSITIONS[0][0], POSITIONS[0][1], POSITIONS[0][2]);
		int color = blockColor.getWorldColor(world, pos, colorIndex) & WHITE;
		return color == WHITE ? -1 : color;
	}

	/** The colour index BTA's model gives this side (-1: not coloured); leaves the block alone in the fake world. */
	private int colorIndex(Face face, BlockModel<?> model, int meta) {
		TilePos pos = new TilePos(POSITIONS[0][0], POSITIONS[0][1], POSITIONS[0][2]);
		world.clear();
		world.set(pos.x(), pos.y(), pos.z(), model.block, meta);
		return model.particleColorIndex(world, pos, face.side, meta);
	}

	/** Adds the face as one quad, or as an untinted base plus a tinted overlay where the tint mask is partial. */
	private void addQuads(JsonArray quads, Face face, boolean tinted, int light) {
		usedIcons.add(face.icon);
		if (tinted && mask(face.icon) == MaskCoverage.PARTIAL) {
			quads.add(quad(face, texturePath(face.icon), false, light));
			overlayIcons.add(face.icon);
			quads.add(quad(face, overlayPath(face.icon), true, light));
		} else {
			quads.add(quad(face, texturePath(face.icon), tinted, light));
		}
	}

	private JsonObject quad(Face face, String texture, boolean tinted, int light) {
		JsonObject quad = new JsonObject();
		JsonArray vertices = new JsonArray();
		for (int j = 0; j < 4; j++) {
			JsonArray v = new JsonArray();
			v.add(round(face.corners[j][0]));
			v.add(round(face.corners[j][1]));
			v.add(round(face.corners[j][2]));
			v.add(round(face.uvs[j][0]));
			v.add(round(face.uvs[j][1]));
			vertices.add(v);
		}
		quad.add("vertices", vertices);
		quad.addProperty("texture", texture);
		String cullface = cullface(face);
		if (cullface != null) quad.addProperty("cullface", cullface);
		if (tinted) quad.addProperty("tintindex", 0);
		if (light > 0) quad.addProperty("light", light);
		return quad;
	}

	/** Faces lying on the block boundary and facing out are hidden by a culling neighbour, as BTA does. */
	private static String cullface(Face face) {
		int axis;
		double plane;
		String name;
		if (face.side == Side.posX) { axis = 0; plane = 16; name = "east"; }
		else if (face.side == Side.negX) { axis = 0; plane = 0; name = "west"; }
		else if (face.side == Side.posY) { axis = 1; plane = 16; name = "up"; }
		else if (face.side == Side.negY) { axis = 1; plane = 0; name = "down"; }
		else if (face.side == Side.posZ) { axis = 2; plane = 16; name = "south"; }
		else { axis = 2; plane = 0; name = "north"; }
		for (double[] corner : face.corners) {
			if (Math.abs(corner[axis] - plane) > 0.01) return null;
		}
		return name;
	}

	private static double[] normal(double[][] c) {
		double e1x = c[1][0] - c[0][0], e1y = c[1][1] - c[0][1], e1z = c[1][2] - c[0][2];
		double e2x = c[2][0] - c[0][0], e2y = c[2][1] - c[0][1], e2z = c[2][2] - c[0][2];
		return new double[] {e1y * e2z - e1z * e2y, e1z * e2x - e1x * e2z, e1x * e2y - e1y * e2x};
	}

	private static Side side(double[] n) {
		double ax = Math.abs(n[0]), ay = Math.abs(n[1]), az = Math.abs(n[2]);
		if (ay >= ax && ay >= az) return n[1] >= 0 ? Side.posY : Side.negY;
		if (ax >= az) return n[0] >= 0 ? Side.posX : Side.negX;
		return n[2] >= 0 ? Side.posZ : Side.negZ;
	}

	private static int averageColor(List<RecordingTessellator.Vertex> q) {
		int r = 0, g = 0, b = 0;
		for (RecordingTessellator.Vertex v : q) {
			r += (v.color() >> 16) & 0xFF;
			g += (v.color() >> 8) & 0xFF;
			b += v.color() & 0xFF;
		}
		return (r / 4) << 16 | (g / 4) << 8 | (b / 4);
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Textures

	private enum MaskCoverage { NONE, PARTIAL, FULL }

	/** How much of the texture BTA tints: the {@code maskColor} atlas layer is white where the tint applies. */
	private MaskCoverage mask(IconCoordinate icon) {
		return maskCoverage.computeIfAbsent(icon, i -> {
			BufferedImage mask = atlas.layerImageMap.get("maskColor");
			if (mask == null) return MaskCoverage.FULL;
			int tinted = 0, total = i.width * i.height;
			for (int x = 0; x < i.width; x++) {
				for (int y = 0; y < i.height; y++) {
					if (isMasked(mask.getRGB(i.iconX + x, i.iconY + y))) tinted++;
				}
			}
			return tinted == 0 ? MaskCoverage.NONE : tinted == total ? MaskCoverage.FULL : MaskCoverage.PARTIAL;
		});
	}

	private static boolean isMasked(int argb) {
		return ((argb >> 16) & 0xFF) > 127;
	}

	private static String texturePath(IconCoordinate icon) {
		return icon.namespaceId.toString();
	}

	private static String overlayPath(IconCoordinate icon) {
		// under block/: BlueMap's block atlas only loads textures from there
		return NAMESPACE + ":block/tint_overlay/" + icon.namespaceId.namespace() + "/" + icon.namespaceId.value();
	}

	/** Copies every used texture (and tint overlay) out of the atlas, so the writer thread doesn't touch it. */
	private Map<String, BufferedImage> copyTextures() {
		Map<String, BufferedImage> images = new LinkedHashMap<>();
		BufferedImage color = atlas.layerImageMap.get("color");
		BufferedImage mask = atlas.layerImageMap.get("maskColor");
		if (color == null) {
			warnings.add("BTA's block atlas has no colour layer; no textures written");
			return images;
		}
		for (IconCoordinate icon : usedIcons) {
			NamespaceID id = icon.namespaceId;
			BufferedImage image = new BufferedImage(icon.width, icon.height, BufferedImage.TYPE_INT_ARGB);
			BufferedImage overlay = overlayIcons.contains(icon) && mask != null
					? new BufferedImage(icon.width, icon.height, BufferedImage.TYPE_INT_ARGB) : null;
			for (int x = 0; x < icon.width; x++) {
				for (int y = 0; y < icon.height; y++) {
					int argb = color.getRGB(icon.iconX + x, icon.iconY + y);
					image.setRGB(x, y, argb);
					if (overlay != null && isMasked(mask.getRGB(icon.iconX + x, icon.iconY + y))) overlay.setRGB(x, y, argb);
				}
			}
			images.put("assets/" + id.namespace() + "/textures/" + id.value() + ".png", image);
			if (overlay != null)
				images.put("assets/" + NAMESPACE + "/textures/block/tint_overlay/" + id.namespace() + "/" + id.value() + ".png", overlay);
		}
		return images;
	}

	/** Finds the atlas icon that contains a UV coordinate. */
	private static final class IconIndex {
		private static final int CELL = 16;
		private final Map<Long, List<IconCoordinate>> cells = new HashMap<>();
		private final int width, height;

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
			if (candidates == null) return null;
			for (IconCoordinate icon : candidates) {
				if (px >= icon.iconX && px < icon.iconX + icon.width && py >= icon.iconY && py < icon.iconY + icon.height)
					return icon;
			}
			return null;
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Cache and output

	/** Changes when the exporter, the mod list or the loaded block textures (e.g. a texture pack) change. */
	private static String fingerprint() {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update(("format " + FORMAT + "\n").getBytes(StandardCharsets.UTF_8));
			for (String mod : modList()) digest.update((mod + "\n").getBytes(StandardCharsets.UTF_8));
			BufferedImage color = TextureRegistry.worldAtlas.layerImageMap.get("color");
			if (color != null) {
				int[] row = new int[color.getWidth()];
				byte[] bytes = new byte[row.length * 4];
				for (int y = 0; y < color.getHeight(); y++) {
					color.getRGB(0, y, row.length, 1, row, 0, row.length);
					for (int x = 0; x < row.length; x++) {
						bytes[x * 4] = (byte) (row[x] >> 24);
						bytes[x * 4 + 1] = (byte) (row[x] >> 16);
						bytes[x * 4 + 2] = (byte) (row[x] >> 8);
						bytes[x * 4 + 3] = (byte) row[x];
					}
					digest.update(bytes);
				}
			}
			return HexFormat.of().formatHex(digest.digest());
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static List<String> modList() {
		List<String> mods = new ArrayList<>();
		for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
			mods.add(mod.getMetadata().getId() + " " + mod.getMetadata().getVersion().getFriendlyString());
		}
		Collections.sort(mods);
		return mods;
	}

	private static String readFingerprint(Path zip) {
		if (!Files.isRegularFile(zip)) return null;
		try (ZipFile file = new ZipFile(zip.toFile())) {
			ZipEntry entry = file.getEntry(INFO_FILE);
			if (entry == null) return null;
			try (Reader reader = new InputStreamReader(file.getInputStream(entry), StandardCharsets.UTF_8)) {
				JsonObject info = GSON.fromJson(reader, JsonObject.class);
				return info.has("fingerprint") ? info.get("fingerprint").getAsString() : null;
			}
		} catch (Exception e) {
			return null;
		}
	}

	private static void putText(ZipOutputStream out, String name, String text) throws IOException {
		out.putNextEntry(new ZipEntry(name));
		out.write(text.getBytes(StandardCharsets.UTF_8));
		out.closeEntry();
	}

	private static void putImage(ZipOutputStream out, String name, BufferedImage image) throws IOException {
		out.putNextEntry(new ZipEntry(name));
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		ImageIO.write(image, "png", bytes);
		bytes.writeTo(out);
		out.closeEntry();
	}

	private static double round(double d) {
		return Math.round(d * 1000) / 1000.0;
	}

	private static String hex(int rgb) {
		return String.format("#%06x", rgb & WHITE);
	}

}
