package bluemapbta.client.export;

import bluemapbta.client.BlueMapClient;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.block.color.BlockColor;
import net.minecraft.client.render.block.color.BlockColorCustom;
import net.minecraft.client.render.block.color.BlockColorDispatcher;
import net.minecraft.client.render.block.color.BlockColorLeavesOak;
import net.minecraft.client.render.block.color.BlockColorTallGrass;
import net.minecraft.client.render.block.color.BlockColorWater;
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
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.collection.NamespaceID;
import net.minecraft.core.util.helper.Side;
import net.minecraft.core.world.Dimension;
import net.minecraft.core.world.season.Season;
import net.minecraft.core.world.season.Seasons;
import net.minecraft.core.world.WorldSource;
import net.minecraft.core.world.pos.TilePos;
import net.minecraft.core.world.pos.TilePosc;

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
 * The pack is written to {@code <instance>/bluemap-bta/bluemap-bta-resources-<hash>.zip}, the hash identifying the
 * exporter version, mods, block textures and settings, and only built when there is no pack for them yet. Older
 * packs are kept (switching back reuses one) and pointed out to the player, who may delete them.
 */
public final class PackExporter {

	/** Bump to force a re-export after changing what the exporter writes. */
	private static final int FORMAT = 34;
	/** Pack file names: {@code bluemap-bta-resources-<first 16 hex digits of the fingerprint>.zip}. */
	public static final String PACK_PREFIX = "bluemap-bta-resources-", PACK_SUFFIX = ".zip";
	private static final int HASH_LENGTH = 16;
	private static final String INFO_FILE = "bluemap-bta-extract.json";
	static final String NAMESPACE = "bluemap-bta";

	static final int META_VALUES = 256;
	private static final int WHITE = 0xFFFFFF;
	/** Positions the blocks are rendered at; three, to detect and remove BTA's position-dependent plant offset. */
	static final int[][] POSITIONS = {{0, 64, 0}, {37, 70, -21}, {-58, 90, 113}};
	private static final double EPSILON = 1e-4;

	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private final AtlasStitcher atlas = TextureRegistry.worldAtlas;
	final RecordingTessellator tess = new RecordingTessellator();
	final FakeWorld world = new FakeWorld();
	private final BlockModelDispatcher models = BlockModelDispatcher.getInstance();
	private final BlockColorDispatcher colors = BlockColorDispatcher.getInstance();
	private final IconIndex icons;
	private final Set<IconCoordinate> atlasIcons = new HashSet<>(atlas.iconMap.values());

	/** Atlas icons whose colour layer is written as a texture. */
	private final Set<IconCoordinate> usedIcons = new LinkedHashSet<>();
	/** Icons whose tint mask only covers part of the texture: written a second time as a tinted overlay. */
	private final Set<IconCoordinate> overlayIcons = new LinkedHashSet<>();
	private final Map<IconCoordinate, MaskCoverage> maskCoverage = new HashMap<>();
	final List<String> warnings = new ArrayList<>();

	// Incremental export state (main thread only; see step)
	private final Path zip;
	private final String fingerprint;
	private final int generation = TextureRegistry.reloadGeneration;
	private final long startTime = System.currentTimeMillis();
	final List<Block<?>> blocks;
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
	/** Set by the writer thread: the pack is written (or writing it failed). */
	private volatile boolean written, failed;
	private Deque<Runnable> copyWork;
	private int copyWorkTotal;
	private final Map<String, BufferedImage> images = new LinkedHashMap<>();
	private final NeighbourShapes shapes = new NeighbourShapes(this);
	private final BlockEntityLooks blockEntityLooks = new BlockEntityLooks(images, warnings);

	private PackExporter(Path zip, String fingerprint) {
		this.zip = zip;
		this.fingerprint = fingerprint;
		this.icons = new IconIndex(atlas);
		this.blocks = new ArrayList<>(Blocks.blockMap.values());
		this.blocks.sort(Comparator.comparingInt(Block::id));
		BlockEntityRecorder.fallbackColors = BlockEntityLooks::marker;
	}

	/** Starts an export unless the existing pack is up to date; returns the running export, or null. */
	public static PackExporter start(Path dataFolder) {
		String fingerprint = fingerprint();
		Path zip = dataFolder.resolve(PACK_PREFIX + fingerprint.substring(0, HASH_LENGTH) + PACK_SUFFIX);
		if (fingerprint.equals(readFingerprint(zip))) {
			BlueMapClient.LOGGER.info("BlueMap for BTA: {} is up to date", zip);
			logOlderPacks(zip);
			return null;
		}
		BlueMapClient.LOGGER.info("BlueMap for BTA: exporting the resource pack in the background ...");
		// BTA's fire model initialises this on first use, which takes most of a second: do it now, while the game
		// is still starting, not in the middle of the export
		Objects.requireNonNull(WorldEmpty.INSTANCE);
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
	/** Time spent per phase (main thread), for the log: see {@link #PHASES}. */
	private final long[] phaseNanos = new long[6];
	private static final String[] PHASES = {"blocks", "saved block entity data", "font", "item looks", "neighbour shapes", "texture copies"};
	private int steps;

	public boolean step(long budgetNanos) {
		if (writing) return true;
		steps++;
		long deadline = System.nanoTime() + budgetNanos;
		while (System.nanoTime() < deadline) {
			long t0 = System.nanoTime();
			int phase = phase();
			try {
				if (stepOnce()) return true;
			} finally {
				phaseNanos[phase] += System.nanoTime() - t0;
			}
		}
		return false;
	}

	private int phase() {
		if (blockIndex < blocks.size()) return current != null && !current.fieldWork.isEmpty() ? 1 : 0;
		if (fontWork != null && !fontWork.isEmpty()) return 2;
		if (itemWork != null && !itemWork.isEmpty()) return 3;
		if (copyWork == null) return 4; // neighbour shapes run until the texture copies are set up
		return 5;
	}

	/** One unit of work; true once the pack is being written. */
	private boolean stepOnce() {
		{
			if (blockIndex < blocks.size()) {
				stepBlock(blocks.get(blockIndex));
				return false;
			}
			// the font (for text on signs)
			if (fontWork != null && !fontWork.isEmpty()) {
				Runnable font = fontWork.poll();
				try {
					font.run();
				} catch (Throwable t) {
					String warning = "recording the font failed: " + t;
					if (!warnings.contains(warning)) warnings.add(warning);
					fontWork.clear();
				}
				return false;
			}
			// item looks (for statues' held items), one recording per step
			if (itemWork != null && !itemWork.isEmpty()) {
				Runnable item = itemWork.poll();
				try {
					item.run();
				} catch (Throwable t) {
					String warning = "recording an item look failed: " + t;
					if (!warnings.contains(warning)) warnings.add(warning);
				}
				return false;
			}
			// second pass: blocks whose look depends on their neighbours (all blocks' models must be known)
			if (shapes.step()) return false;
			// then copy the textures and colour maps out of the game, one at a time
			if (copyWork == null) copyWork = copyWork();
			Runnable copy = copyWork.poll();
			if (copy != null) {
				copy.run();
				return false;
			}
			startWriting();
			return true;
		}
	}

	private volatile int olderPacks;

	/** After writing: how many older packs (other mods, textures or settings) are in the folder. */
	public int olderPacks() {
		return olderPacks;
	}

	/**
	 * Lists the other packs in the pack's folder (made for other mods, textures or settings): kept, so switching
	 * back reuses one, but the player may delete them. Returns how many there are.
	 */
	private static int logOlderPacks(Path current) {
		List<String> older = new ArrayList<>();
		try (var files = Files.list(current.toAbsolutePath().getParent())) {
			files.map(f -> f.getFileName().toString())
					.filter(n -> n.startsWith(PACK_PREFIX) && n.endsWith(PACK_SUFFIX) || n.equals("bta-extracted.zip"))
					.filter(n -> !n.equals(current.getFileName().toString()))
					.sorted()
					.forEach(older::add);
		} catch (IOException e) {
			return 0;
		}
		if (!older.isEmpty()) {
			BlueMapClient.LOGGER.info("BlueMap for BTA: older map resource packs in {} (other mods, textures or settings; " +
					"delete them if you no longer need them): {}", current.toAbsolutePath().getParent(), String.join(", ", older));
		}
		return older.size();
	}

	/** True once the pack file is written (or writing it failed, see {@link #hasFailed}). */
	public boolean isWritten() {
		return written;
	}

	public boolean hasFailed() {
		return failed;
	}

	/** How far the export is (0-100), for the progress display. Weighted by roughly how long each part takes. */
	public int progressPercent() {
		if (writing) return 100;
		double main = (double) blockIndex / Math.max(blocks.size(), 1);
		double copy = copyWork == null ? 0 : 1 - (double) copyWork.size() / Math.max(copyWorkTotal, 1);
		return (int) Math.min(99, 20 * main + 75 * (blockIndex < blocks.size() ? 0 : shapes.progress()) + 5 * copy);
	}

	/** One unit of work on a block: one metadata value, or the whole block for fluids and skipped blocks. */
	private void stepBlock(Block<?> block) {
		String key = block.namespaceId().toString();
		BlockModel<?> model = models.getDispatch(block);
		if (block == Blocks.AIR) {
			nextBlock();
			return;
		}
		// blocks BTA draws nothing for (signs, flags, statues: their tile entity is drawn instead; moving pistons, upper
		// statue halves) get a model too: the tile entity's look, or empty
		if (model == null) {
			skipped.add(key); // the placeholder pack stays the fallback
			shapes.recordMetaClasses(block, null);
			nextBlock();
			return;
		}
		if (model instanceof BlockModelFluid) {
			try {
				exportFluid(block, model);
				shapes.recordMetaClasses(block, null);
				exportedKeys.add(key);
				modelCount++;
			} catch (Throwable t) {
				warnings.add(key + ": " + t);
			}
			nextBlock();
			return;
		}

		try {
			if (current == null) {
				current = new BlockExport(colors.getDispatch(block));
				current.hasBlockEntity = BlockEntityLooks.hasRenderer(block);
				if (current.hasBlockEntity) current.fields = BlockEntityLooks.fields(block);
				if (current.hasBlockEntity) current.attachments = BlockEntityLooks.attachments(block);
				if (!current.attachments.isEmpty()) queueItemLooks();
				if (current.hasBlockEntity) current.text = BlockEntityLooks.text(block);
				if (current.text != null) queueFont();
				if (current.hasBlockEntity) current.pixels = BlockEntityLooks.pixels(block);
			}
			// saved-field recordings (layer 2) are queued and done one per step, so they don't add up to a hitch
			if (!current.fieldWork.isEmpty()) {
				try {
					current.fieldWork.poll().run();
				} catch (Throwable t) {
					warnings.add(key + ": recording saved fields failed: " + t);
					BlueMapClient.LOGGER.warn("BlueMap for BTA: recording the saved fields of {} failed", key, t);
					current.fields = List.of();
					current.fieldWork.clear();
				}
				return;
			}
			if (meta < META_VALUES) {
				exportMeta(current, block, model, meta);
				if (++meta < META_VALUES || !current.fieldWork.isEmpty()) return;
			}
			current.cullsIdentical = cullsIdentical(block, model);
			shapes.recordMetaClasses(block, current.lookClassByMeta());
			if (!shapes.addIfDependent(block, model, current)) finishBlock(block, current, null);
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

	/** Writes the block's blockstate, models, colours and properties; {@code variants} replaces the per-meta ones. */
	void finishBlock(Block<?> block, BlockExport export, JsonObject variantsOverride) {
		NamespaceID id = block.namespaceId();
		String key = id.toString();
		String modelBase = modelBase(block);
		JsonObject variants = variantsOverride != null ? variantsOverride : new JsonObject();
		for (int meta = 0; variantsOverride == null && meta < META_VALUES; meta++) {
			int index = export.modelIndexByMeta[meta];
			float y = export.yRotationByMeta[meta];
			if (meta > 0 && index == export.modelIndexByMeta[0] && y == export.yRotationByMeta[0]) continue;
			JsonObject variant = new JsonObject();
			variant.addProperty("model", modelBase + "/" + index);
			if (y != 0) variant.addProperty("y", y);
			variants.add(meta == 0 ? "" : "meta=" + meta, variant);
		}
		JsonObject blockState = new JsonObject();
		blockState.add("variants", variants);
		if (variantsOverride == null && !export.fields.isEmpty()) {
			blockState = fieldBlockState(modelBase, export);
			addBlockEntityRule(key, export);
		}
		if (variantsOverride == null && !export.attachments.isEmpty()) addAttachmentRules(key, export);
		if (variantsOverride == null && export.text != null) addTextRule(key, export);
		if (variantsOverride == null && export.pixels != null && export.pixelSurfaces.size() > 0) addPixelsRule(key, export);
		files.put("assets/" + id.namespace() + "/blockstates/" + id.value() + ".json", GSON.toJson(blockState));
		for (int i = 0; i < export.models.size(); i++) {
			files.put("assets/" + NAMESPACE + "/models/extracted/" + id.namespace() + "/" + id.value() + "/" + i + ".json",
					export.models.get(i));
		}
		modelCount += export.models.size();

		export.writeColors(key, blockColors);
		JsonObject props = new JsonObject();
		addOcclusion(props, block);
		if (export.randomOffset) props.addProperty("randomOffset", true);
		if (export.cullsIdentical) props.addProperty("cullingIdentical", true);
		blockProperties.add(key, props);
		exportedKeys.add(key);
	}

	static String modelBase(Block<?> block) {
		NamespaceID id = block.namespaceId();
		return NAMESPACE + ":extracted/" + id.namespace() + "/" + id.value();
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

		Map<String, String> texts = new LinkedHashMap<>();
		texts.put(INFO_FILE, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(info));
		texts.putAll(files);
		texts.put("assets/minecraft/blockColors.json", GSON.toJson(blockColors));
		texts.put("assets/minecraft/blockProperties.json", GSON.toJson(blockProperties));
		JsonObject neighbours = shapes.table();
		if (neighbours.size() > 0) texts.put("assets/minecraft/btaNeighbours.json", GSON.toJson(neighbours));
		for (Map.Entry<String, JsonArray> e : attachmentRules.entrySet()) {
			JsonObject rule = blockEntityRules.has(e.getKey()) ? blockEntityRules.getAsJsonObject(e.getKey()) : new JsonObject();
			for (var a : e.getValue()) if (!a.getAsJsonObject().has("type")) a.getAsJsonObject().add("models", itemModels);
			rule.add("attachments", e.getValue());
			blockEntityRules.add(e.getKey(), rule);
		}
		if (blockEntityRules.size() > 0) texts.put("assets/minecraft/btaBlockEntities.json", GSON.toJson(blockEntityRules));
		if (fontChars.size() > 0) {
			JsonObject font = new JsonObject();
			JsonArray pages = new JsonArray();
			for (String page : blockEntityLooks.fontPageKeys) pages.add(page);
			font.add("pages", pages);
			font.add("chatColors", BlockEntityLooks.chatColors());
			font.addProperty("outlinePage", BlockEntityLooks.FONT_OUTLINE_KEY);
			font.addProperty("white", WHITE_TEXTURE); // underlines and strikethroughs
			addWhiteTexture();
			font.add("chars", fontChars);
			texts.put("assets/minecraft/btaFont.json", GSON.toJson(font));
		}
		long renderMillis = System.currentTimeMillis() - startTime;
		StringBuilder phases = new StringBuilder();
		long busy = 0;
		for (int i = 0; i < PHASES.length; i++) {
			busy += phaseNanos[i];
			phases.append(i == 0 ? "" : ", ").append(PHASES[i]).append(' ').append(phaseNanos[i] / 1_000_000).append(" ms");
		}
		String timing = String.format("export work %d ms over %d frames (%s)", busy / 1_000_000, steps, phases);
		int exported = exportedKeys.size();

		Thread writer = new Thread(() -> {
			try {
				Files.createDirectories(zip.toAbsolutePath().getParent());
				Path tmp = zip.resolveSibling(zip.getFileName() + ".tmp");
				try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp))) {
					for (Map.Entry<String, String> file : texts.entrySet()) putText(out, file.getKey(), file.getValue());
					for (Map.Entry<String, BufferedImage> image : images.entrySet()) putImage(out, image.getKey(), image.getValue());
				}
				Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
				BlueMapClient.LOGGER.info("BlueMap for BTA: exported {} blocks ({} models, {} textures, {} skipped, {} warnings) to {} ({} ms rendering, {} ms total)",
						exported, modelCount, usedIcons.size(), skipped.size(), warnings.size(), zip,
						renderMillis, System.currentTimeMillis() - startTime);
				BlueMapClient.LOGGER.info("BlueMap for BTA: {}", timing);
				for (String warning : warnings) BlueMapClient.LOGGER.warn("BlueMap for BTA export: {}", warning);
				olderPacks = logOlderPacks(zip);
			} catch (Throwable t) {
				failed = true;
				BlueMapClient.LOGGER.error("BlueMap for BTA: writing the resource pack failed", t);
			} finally {
				written = true;
			}
		}, "BlueMap-BTA-PackWriter");
		writer.setDaemon(false);
		writer.start();
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Blocks

	/**
	 * A face as BlueMap will render it: corners in model units (0-16), texture UVs in texture units (0-16).
	 * {@code tinted}: BTA colours this face with the block's colour (see {@link #renderPrepared}).
	 */
	record Face(double[][] corners, IconCoordinate icon, double[][] uvs, int vertexColor, Side side, boolean tinted) {}

	final class BlockExport {
		final BlockColor blockColor;
		final Map<String, Integer> modelIndex = new HashMap<>();
		/** Model index by exact render (see {@link #renderKey}), to skip rebuilding identical meta values. */
		final Map<String, Integer> modelIndexByRender = new HashMap<>();
		final List<String> models = new ArrayList<>();
		final int[] modelIndexByMeta = new int[META_VALUES];
		/** Tint per metadata value (RGB), or -1 if none. */
		final int[] tintByMeta = new int[META_VALUES];
		boolean randomOffset;
		boolean cullsIdentical;
		/** Drawn (also) by a tile entity renderer: its recorded look is added to each meta's model. */
		boolean hasBlockEntity;
		/** Variant rotation around the vertical axis (degrees) per meta: the model is an earlier meta's look turned. */
		final float[] yRotationByMeta = new float[META_VALUES];
		final Map<String, Float> yRotationByRender = new HashMap<>();
		/** Tile-entity-only looks so far (model quads) with their model index, to find turned copies. */
		final List<Map.Entry<JsonArray, Integer>> blockEntityLooks = new ArrayList<>();

		/** Saved tile entity fields that change the look (layer 2); empty if none. */
		List<BlockEntityLooks.Field> fields = List.of();
		/** Per field: true if its values only add to the look (parts), false if they change it (whole models). */
		boolean[] additive;
		/** By base model (the default look's index): model index per combination of the changing fields' values. */
		final Map<Integer, Map<Map<String, String>, Integer>> fieldModels = new HashMap<>();
		/** Models attached by saved data (a statue's held item), and their transforms by base model and properties. */
		List<BlockEntityLooks.Attachment> attachments = List.of();
		final Map<Integer, Map<Map<String, String>, double[]>> attachmentTransforms = new HashMap<>();
		/** Saved text drawn on the block (layer 3), its line maps by base model, and its colours by colour index. */
		BlockEntityLooks.TextDeclaration text;
		final Map<Integer, double[][]> textLines = new HashMap<>();
		final String[] textColors = new String[16], glowColors = new String[16];
		/** A pixel image drawn from saved data (flag pattern), and its surfaces by switch value ("1"/"0"). */
		BlockEntityLooks.PixelsDeclaration pixels;
		final JsonObject pixelSurfaces = new JsonObject();
		/** Queued saved-field recordings, one per export step. */
		final Deque<Runnable> fieldWork = new ArrayDeque<>();
		/** Field values ({@code property=value}) whose recording failed: left out, so the map shows the default. */
		final Set<String> failedValues = new HashSet<>();
		/** By base model: parts added for an additive field's value, per combination of the changing fields. */
		final Map<Integer, List<FieldPart>> fieldParts = new HashMap<>();

		/** Same model and same rotation: same look (for the neighbour table's meta classes). */
		int[] lookClassByMeta() {
			int[] classes = new int[META_VALUES];
			for (int m = 0; m < META_VALUES; m++) classes[m] = modelIndexByMeta[m] * 1024 + Math.round(yRotationByMeta[m] * 2);
			return classes;
		}

		BlockExport(BlockColor blockColor) {
			this.blockColor = blockColor;
		}

		void writeColors(String key, JsonObject blockColors) {
			String function = colorFunction(blockColor);
			int first = -1;
			boolean uniform = true;
			for (int tint : tintByMeta) {
				if (tint < 0) continue;
				if (first < 0) first = tint;
				else if (tint != first) uniform = false;
			}
			if (first < 0) return;
			if (function != null) {
				blockColors.addProperty(key, function); // coloured by climate and season on the map
				return;
			}
			if (uniform) {
				blockColors.addProperty(key, hex(first));
				return;
			}
			for (int meta = 0; meta < META_VALUES; meta++) {
				if (tintByMeta[meta] >= 0) blockColors.addProperty(key + "[meta=" + meta + "]", hex(tintByMeta[meta]));
			}
		}
	}

	record FieldPart(Map<String, String> combination, String property, String value, String model) {}

	/**
	 * Part models (layer 2 additions such as armour or sign pictures) are often the same for several blocks (all stone
	 * statues wear the same armour): they are stored once, under {@code bluemap-bta:extracted/shared/<n>}.
	 */
	private final Map<String, String> sharedModels = new HashMap<>();

	private String sharedModel(JsonArray quads) {
		JsonObject model = new JsonObject();
		model.add("textures", new JsonObject());
		model.addProperty("ambientocclusion", false);
		model.add("quads", quads);
		String json = GSON.toJson(model);
		return sharedModels.computeIfAbsent(json, j -> {
			String path = NAMESPACE + ":extracted/shared/" + sharedModels.size();
			files.put("assets/" + NAMESPACE + "/models/extracted/shared/" + sharedModels.size() + ".json", j);
			modelCount++;
			return path;
		});
	}

	/**
	 * Layer 2: records the look for each value of the block's saved fields, for a meta value that got a new model.
	 * A field whose values only add quads to the default look (sign picture) becomes parts; a field that changes the
	 * look (statue pose, spawner mob) gets a whole model per value (and per combination of such fields). Additive
	 * parts are recorded for each combination of the changing fields (armour follows the pose).
	 */
	private void recordFields(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces,
							  int[] tints, int baseIndex, JsonArray baseQuads) {
		List<BlockEntityLooks.Field> fields = export.fields;
		Map<Map<String, String>, Integer> models = export.fieldModels.computeIfAbsent(baseIndex, k -> new LinkedHashMap<>());
		List<FieldPart> parts = export.fieldParts.computeIfAbsent(baseIndex, k -> new ArrayList<>());
		Deque<Runnable> work = export.fieldWork;
		if (export.additive == null) {
			// first: is each field additive? (one recording per value until one isn't)
			export.additive = new boolean[fields.size()];
			Arrays.fill(export.additive, true);
			for (int f = 0; f < fields.size(); f++) {
				int field = f;
				for (BlockEntityLooks.Value v : fields.get(f).values()) {
					if (v.text().equals(fields.get(f).defaultValue())) continue;
					work.add(() -> {
						if (!export.additive[field]) return;
						JsonArray with = recordValue(export, block, meta, only(fields.size(), field, v), fields.get(field).property() + "=" + v.text());
						if (with != null && BlockEntityLooks.added(baseQuads, with) == null) export.additive[field] = false;
					});
				}
			}
		}
		work.add(() -> {
			// combinations of the changing fields' values (null: default)
			List<BlockEntityLooks.Value[]> combinations = new ArrayList<>();
			combinations.add(new BlockEntityLooks.Value[fields.size()]);
			for (int f = 0; f < fields.size(); f++) {
				if (export.additive[f]) continue;
				List<BlockEntityLooks.Value[]> next = new ArrayList<>();
				for (BlockEntityLooks.Value[] c : combinations) {
					for (BlockEntityLooks.Value v : fields.get(f).values()) {
						BlockEntityLooks.Value[] d = c.clone();
						d[f] = v.text().equals(fields.get(f).defaultValue()) ? null : v;
						next.add(d);
					}
				}
				combinations = next;
			}
			for (BlockEntityLooks.Value[] c : combinations) work.add(() -> recordCombination(export, block, model, meta, faces, tints, baseIndex, baseQuads, c, models, parts));
		});
	}

	/** One combination of the changing fields: its model, then (queued) the additive fields' parts on top of it. */
	private void recordCombination(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces, int[] tints,
								   int baseIndex, JsonArray baseQuads, BlockEntityLooks.Value[] c,
								   Map<Map<String, String>, Integer> models, List<FieldPart> parts) {
		List<BlockEntityLooks.Field> fields = export.fields;
		Map<String, String> properties = new LinkedHashMap<>();
		boolean isDefault = true;
		for (int f = 0; f < fields.size(); f++) {
			if (export.additive[f]) continue;
			properties.put(fields.get(f).property(), c[f] == null ? fields.get(f).defaultValue() : c[f].text());
			isDefault &= c[f] == null;
		}
		JsonArray quads = isDefault ? baseQuads : recordValue(export, block, meta, Arrays.asList(c), properties.toString());
		if (quads == null) return;
		models.put(properties, isDefault ? baseIndex : modelIndex(export, block, model, meta, faces, false, tints, quads));
		for (BlockEntityLooks.Attachment attachment : export.attachments) {
			export.fieldWork.addFirst(() -> {
				List<BlockEntityLooks.Value> values = new ArrayList<>(Arrays.asList(c));
				values.add(attachment.probe());
				JsonArray with = recordValue(export, block, meta, values, attachment.path() + " probe");
				JsonArray added = with == null ? null : BlockEntityLooks.added(quads, with);
				if (probeQuads == null) probeQuads = blockEntityLooks.itemQuads(attachment.probeStack());
				double[] transform = added == null ? null : BlockEntityLooks.solveAffine(probeQuads, added);
				if (transform == null) {
					String warning = block.namespaceId() + ": no transform found for " + attachment.path() + " at " + properties;
					if (!warnings.contains(warning)) warnings.add(warning);
					return;
				}
				export.attachmentTransforms.computeIfAbsent(baseIndex, k -> new LinkedHashMap<>()).put(properties, transform);
			});
		}
		for (int f = 0; f < fields.size(); f++) {
			if (!export.additive[f]) continue;
			int field = f;
			for (BlockEntityLooks.Value v : fields.get(f).values()) {
				if (v.text().equals(fields.get(f).defaultValue())) continue;
				export.fieldWork.addFirst(() -> {
					BlockEntityLooks.Value[] d = c.clone();
					d[field] = v;
					JsonArray with = recordValue(export, block, meta, Arrays.asList(d), fields.get(field).property() + "=" + v.text());
					JsonArray added = with == null ? null : BlockEntityLooks.added(quads, with);
					if (added == null || added.isEmpty()) return;
					parts.add(new FieldPart(properties, fields.get(field).property(), v.text(), sharedModel(added)));
				});
			}
		}
	}

	/** Records the block with these saved values; null (and the value left out of the rules) if that fails. */
	private JsonArray recordValue(BlockExport export, Block<?> block, int meta, List<BlockEntityLooks.Value> values, String what) {
		try {
			return blockEntityLooks.recordWith(block, meta, values);
		} catch (Throwable t) {
			for (int f = 0; f < values.size() && f < export.fields.size(); f++) {
				if (values.get(f) != null) export.failedValues.add(export.fields.get(f).property() + "=" + values.get(f).text());
			}
			String warning = block.namespaceId() + ": recording " + what + " failed: " + t;
			if (!warnings.contains(warning)) warnings.add(warning);
			return null;
		}
	}

	private static List<BlockEntityLooks.Value> only(int size, int index, BlockEntityLooks.Value value) {
		BlockEntityLooks.Value[] values = new BlockEntityLooks.Value[size];
		values[index] = value;
		return Arrays.asList(values);
	}

	/**
	 * Joined values ({@code a/b}) that look exactly like {@code a/0} (the same parts everywhere) are left out: the map
	 * falls back to {@code a/0} for values it doesn't know, which draws the same (e.g. 256 jar data values per plant,
	 * of which only stack sizes differ).
	 */
	private static void dropRedundantJoinedValues(BlockExport export) {
		Map<String, Map<String, String>> partsByValue = new HashMap<>(); // property=value -> combination+meta -> model
		for (List<FieldPart> parts : export.fieldParts.values()) {
			for (FieldPart p : parts) {
				partsByValue.computeIfAbsent(p.property() + "=" + p.value(), k -> new HashMap<>()).put(p.combination().toString(), p.model());
			}
		}
		for (BlockEntityLooks.Field field : export.fields) {
			if (!field.path().contains("+")) continue;
			for (BlockEntityLooks.Value v : field.values()) {
				int slash = v.text().indexOf('/');
				if (slash < 0) continue;
				String zero = v.text().substring(0, slash) + "/0".repeat(field.path().split("\\+").length - 1);
				if (zero.equals(v.text())) continue;
				Map<String, String> mine = partsByValue.getOrDefault(field.property() + "=" + v.text(), Map.of());
				Map<String, String> base = partsByValue.get(field.property() + "=" + zero);
				if (base != null && mine.equals(base)) export.failedValues.add(field.property() + "=" + v.text());
			}
		}
		for (List<FieldPart> parts : export.fieldParts.values()) {
			parts.removeIf(p -> export.failedValues.contains(p.property() + "=" + p.value()));
		}
	}

	/** Blocks with saved fields: a multipart blockstate (the base look by meta and changing fields, plus parts). */
	private static JsonObject fieldBlockState(String modelBase, BlockExport export) {
		dropRedundantJoinedValues(export);
		Map<String, List<Integer>> groups = new LinkedHashMap<>();
		for (int meta = 0; meta < META_VALUES; meta++) {
			groups.computeIfAbsent(export.modelIndexByMeta[meta] + "|" + export.yRotationByMeta[meta], k -> new ArrayList<>()).add(meta);
		}
		JsonArray multipart = new JsonArray();
		for (Map.Entry<String, List<Integer>> group : groups.entrySet()) {
			int meta = group.getValue().get(0);
			int index = export.modelIndexByMeta[meta];
			float y = export.yRotationByMeta[meta];
			StringBuilder metas = new StringBuilder();
			for (int m : group.getValue()) metas.append(metas.length() == 0 ? "" : "|").append(m);
			Map<Map<String, String>, Integer> models = export.fieldModels.getOrDefault(index, Map.of(Map.of(), index));
			for (Map.Entry<Map<String, String>, Integer> model : models.entrySet()) {
				multipart.add(part(metas.toString(), model.getKey(), null, null, modelBase + "/" + model.getValue(), y));
			}
			for (FieldPart p : export.fieldParts.getOrDefault(index, List.of())) {
				multipart.add(part(metas.toString(), p.combination(), p.property(), p.value(), p.model(), y));
			}
		}
		JsonObject blockState = new JsonObject();
		blockState.add("multipart", multipart);
		return blockState;
	}

	private static JsonObject part(String metas, Map<String, String> properties, String property, String value, String model, float y) {
		JsonObject when = new JsonObject();
		when.addProperty("meta", metas);
		properties.forEach(when::addProperty);
		if (property != null) when.addProperty(property, value);
		JsonObject apply = new JsonObject();
		apply.addProperty("model", model);
		if (y != 0) apply.addProperty("y", y);
		JsonObject part = new JsonObject();
		part.add("when", when);
		part.add("apply", apply);
		return part;
	}

	/** {@code btaBlockEntities.json} entries: which saved fields the map reads, and the values the export recorded. */
	private final JsonObject blockEntityRules = new JsonObject();

	/** The stone block's look in the hand frame, to find hand transforms. */
	private JsonArray probeQuads;
	/** Item looks as statues hold them: model by {@code <item id>} or {@code <item id>/<damage>} (if that looks different). */
	private final JsonObject itemModels = new JsonObject();
	private Deque<Runnable> itemWork;
	/** Attachments by block, written into {@code btaBlockEntities.json} once the item looks are done. */
	private final Map<String, JsonArray> attachmentRules = new LinkedHashMap<>();

	/** BTA's default font for text on the map: glyphs by character code (see {@link BlockEntityLooks#fontChar}). */
	private final JsonObject fontChars = new JsonObject();
	private Deque<Runnable> fontWork;

	/** Queues recording the font (once per export), 256 characters per step. */
	private void queueFont() {
		if (fontWork != null) return;
		fontWork = new ArrayDeque<>();
		for (int start = 0; start < 0xFFFF; start += 256) {
			int from = start;
			fontWork.add(() -> {
				for (int c = from; c < Math.min(from + 256, 0xFFFF); c++) { // BTA's character table ends before 0xFFFF
					JsonArray glyph = blockEntityLooks.fontChar((char) c);
					if (glyph != null) fontChars.add(Integer.toString(c), glyph);
				}
			});
		}
		fontWork.add(() -> fontWork.addAll(blockEntityLooks.fontOutlineWork(fontChars))); // after all characters
	}

	/**
	 * Where the block's text lines sit for a base look: each line is recorded with an "A" and the glyph's corners
	 * matched to the font's (BTA centres a line at minus half its width, rounded up then halved as an integer). The
	 * text colours (by saved colour index, plain and glowing) are recorded once per block.
	 */
	private void queueTextLines(BlockExport export, Block<?> block, int meta, int index) {
		BlockEntityLooks.TextDeclaration text = export.text;
		double[][] lines = new double[text.lines().length][];
		export.textLines.put(index, lines);
		for (int k = 0; k < lines.length; k++) {
			int line = k;
			export.fieldWork.add(() -> {
				com.mojang.nbt.tags.CompoundTag tag = new com.mojang.nbt.tags.CompoundTag();
				tag.putString(text.lines()[line], "A");
				List<BlockEntityRecorder.Quad> glyphs = blockEntityLooks.recordText(block, meta, tag);
				JsonArray a = blockEntityLooks.fontChar('A');
				if (glyphs.size() != 1 || a == null || a.size() < 10) {
					warnings.add(block.namespaceId() + ": text line " + (line + 1) + " not found (" + glyphs.size() + " glyphs)");
					return;
				}
				double advance = a.get(0).getAsDouble();
				int penX = -((int) Math.ceil(advance) / 2);
				double[] x = {a.get(1).getAsDouble(), a.get(2).getAsDouble()}, y = {a.get(3).getAsDouble(), a.get(4).getAsDouble()};
				int[][] mesh = {{0, 1}, {1, 1}, {1, 0}, {0, 0}};
				List<double[]> from = new ArrayList<>(), to = new ArrayList<>();
				float[] p = glyphs.get(0).xyz();
				for (int c = 0; c < 4; c++) {
					from.add(new double[] {penX + x[mesh[c][0]], y[mesh[c][1]]});
					to.add(new double[] {p[c * 3], p[c * 3 + 1], p[c * 3 + 2]});
				}
				lines[line] = BlockEntityLooks.solveLine(from, to);
				if (lines[line] == null) warnings.add(block.namespaceId() + ": text line " + (line + 1) + " doesn't map to the sign");
			});
		}
		if (export.textColors[0] != null) return;
		for (int i = 0; i < 32; i++) {
			int color = i & 15;
			boolean glow = i >= 16;
			export.fieldWork.add(() -> {
				com.mojang.nbt.tags.CompoundTag tag = new com.mojang.nbt.tags.CompoundTag();
				tag.putString(text.lines()[0], "A");
				tag.putInt(text.colorKey(), color);
				tag.putBoolean(text.glowKey(), glow);
				List<BlockEntityRecorder.Quad> glyphs = blockEntityLooks.recordText(block, meta, tag);
				String hex = glyphs.isEmpty() ? "#000000" : String.format("#%06x", glyphs.get(0).argb() & 0xFFFFFF);
				(glow ? export.glowColors : export.textColors)[color] = hex;
			});
		}
	}

	/** A plain white texture (coloured per quad), e.g. for flag pattern pixels. */
	static final String WHITE_TEXTURE = NAMESPACE + ":block/te/white";

	private void addPixelsRule(String key, BlockExport export) {
		BlockEntityLooks.PixelsDeclaration pixels = export.pixels;
		JsonObject rule = new JsonObject();
		rule.addProperty("type", "pixels");
		rule.addProperty("path", pixels.key());
		rule.addProperty("width", pixels.width());
		rule.addProperty("height", pixels.height());
		rule.addProperty("bits", 2);
		rule.addProperty("paletteList", "Items");
		rule.addProperty("paletteSlotKey", "Slot");
		rule.addProperty("paletteIdKey", "id");
		rule.addProperty("paletteDamageKey", "Damage");
		rule.addProperty("paletteItem", net.minecraft.core.item.Items.DYE.id);
		rule.add("colors", BlockEntityLooks.flagColors());
		rule.addProperty("texture", WHITE_TEXTURE);
		rule.addProperty("switchPath", pixels.switchKey());
		rule.addProperty("switchDefault", "0"); // BTA reads a missing Flip as false
		rule.add("surfaces", export.pixelSurfaces);
		attachmentRules.computeIfAbsent(key, k -> new JsonArray()).add(rule);
		addWhiteTexture();
	}

	private void addWhiteTexture() {
		if (images.containsKey("assets/" + NAMESPACE + "/textures/block/te/white.png")) return;
		BufferedImage white = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) white.setRGB(x, y, 0xFFFFFFFF);
		images.put("assets/" + NAMESPACE + "/textures/block/te/white.png", white);
	}

	private void addTextRule(String key, BlockExport export) {
		BlockEntityLooks.TextDeclaration text = export.text;
		JsonArray transforms = new JsonArray();
		Set<String> done = new HashSet<>();
		for (int meta = 0; meta < META_VALUES; meta++) {
			int index = export.modelIndexByMeta[meta];
			float y = export.yRotationByMeta[meta];
			double[][] lines = export.textLines.get(index);
			if (lines == null || !done.add(index + "|" + y)) continue;
			StringBuilder metas = new StringBuilder();
			for (int m = 0; m < META_VALUES; m++) {
				if (export.modelIndexByMeta[m] == index && export.yRotationByMeta[m] == y) metas.append(metas.length() == 0 ? "" : "|").append(m);
			}
			JsonArray lineMaps = new JsonArray();
			for (double[] line : lines) {
				if (line == null) {
					lineMaps.add(com.google.gson.JsonNull.INSTANCE);
					continue;
				}
				JsonArray matrix = new JsonArray();
				for (float v : BlockEntityLooks.turnLine(line, y)) matrix.add(Math.round(v * 1e7) / 1e7);
				lineMaps.add(matrix);
			}
			JsonObject when = new JsonObject();
			when.addProperty("meta", metas.toString());
			JsonObject transform = new JsonObject();
			transform.add("when", when);
			transform.add("lines", lineMaps);
			transforms.add(transform);
		}
		if (transforms.isEmpty()) return;
		JsonObject rule = new JsonObject();
		rule.addProperty("type", "text");
		JsonArray lineKeys = new JsonArray();
		for (String line : text.lines()) lineKeys.add(line);
		rule.add("lines", lineKeys);
		rule.addProperty("colorPath", text.colorKey());
		rule.addProperty("glowPath", text.glowKey());
		// glowing sign text gets an outline with the Fancy text outline setting (the exporting player's choice)
		rule.addProperty("glowOutline", GameSettings.TEXT_OUTLINE_QUALITY.value == net.minecraft.client.option.enums.TextOutlineQuality.FANCY);
		JsonArray colors = new JsonArray(), glows = new JsonArray();
		for (int i = 0; i < 16; i++) {
			colors.add(export.textColors[i] == null ? "#000000" : export.textColors[i]);
			glows.add(export.glowColors[i] == null ? "#ffffff" : export.glowColors[i]);
		}
		rule.add("colors", colors);
		rule.add("glowColors", glows);
		rule.add("transforms", transforms);
		attachmentRules.computeIfAbsent(key, k -> new JsonArray()).add(rule);
	}

	/** Queues recording every item's look (once per export), damage 0-15, one recording per step. */
	private void queueItemLooks() {
		if (itemWork != null) return;
		itemWork = new ArrayDeque<>();
		for (net.minecraft.core.item.Item item : net.minecraft.core.item.Item.itemsList) {
			if (item == null) continue;
			String[] first = new String[1];
			for (int damage = 0; damage < 16; damage++) {
				int d = damage;
				itemWork.add(() -> {
					if (d > 0 && first[0] == null) return; // damage 0 failed: skip the item
					JsonArray quads = blockEntityLooks.itemQuads(new net.minecraft.core.item.ItemStack(item, 1, d));
					if (quads.isEmpty()) return;
					String look = BlockEntityLooks.lookKey(quads);
					if (d == 0) first[0] = look;
					else if (look.equals(first[0])) return;
					itemModels.addProperty(d == 0 ? Integer.toString(item.id) : item.id + "/" + d, sharedModel(quads));
				});
			}
		}
	}

	private void addAttachmentRules(String key, BlockExport export) {
		JsonArray attachments = new JsonArray();
		for (BlockEntityLooks.Attachment attachment : export.attachments) {
			JsonArray transforms = new JsonArray();
			Set<String> done = new HashSet<>();
			for (int meta = 0; meta < META_VALUES; meta++) {
				int index = export.modelIndexByMeta[meta];
				float y = export.yRotationByMeta[meta];
				if (!done.add(index + "|" + y)) continue;
				StringBuilder metas = new StringBuilder();
				for (int m = 0; m < META_VALUES; m++) {
					if (export.modelIndexByMeta[m] == index && export.yRotationByMeta[m] == y) metas.append(metas.length() == 0 ? "" : "|").append(m);
				}
				for (Map.Entry<Map<String, String>, double[]> t : export.attachmentTransforms.getOrDefault(index, Map.of()).entrySet()) {
					JsonObject when = new JsonObject();
					when.addProperty("meta", metas.toString());
					t.getKey().forEach(when::addProperty);
					JsonArray matrix = new JsonArray();
					for (float v : BlockEntityLooks.blockMatrix(t.getValue(), y)) matrix.add(Math.round(v * 1e6) / 1e6);
					JsonObject transform = new JsonObject();
					transform.add("when", when);
					transform.add("matrix", matrix);
					transforms.add(transform);
				}
			}
			if (transforms.isEmpty()) continue;
			JsonObject a = new JsonObject();
			a.addProperty("path", attachment.path());
			a.addProperty("variantPath", attachment.variantPath());
			a.add("transforms", transforms);
			attachments.add(a);
		}
		if (!attachments.isEmpty()) attachmentRules.computeIfAbsent(key, k -> new JsonArray()).addAll(attachments);
	}

	private void addBlockEntityRule(String key, BlockExport export) {
		JsonArray fields = new JsonArray();
		for (BlockEntityLooks.Field f : export.fields) {
			JsonObject field = new JsonObject();
			field.addProperty("property", f.property());
			field.addProperty("path", f.path());
			field.addProperty("default", f.defaultValue());
			JsonArray values = new JsonArray();
			for (BlockEntityLooks.Value v : f.values()) {
				if (!export.failedValues.contains(f.property() + "=" + v.text())) values.add(v.text());
			}
			field.add("values", values);
			fields.add(field);
		}
		JsonObject rule = new JsonObject();
		rule.add("fields", fields);
		blockEntityRules.add(key, rule);
	}

	private void exportMeta(BlockExport export, Block<?> block, BlockModel<?> model, int meta) {
		List<Face> faces = render(block, model, meta, POSITIONS[0], false);
		int[] tints = new int[faces.size()];
		for (int i = 0; i < tints.length; i++) tints[i] = faceTint(faces.get(i), export.blockColor, model, meta);

		// Most meta values of a block look the same: if this one renders exactly like an earlier one (faces, which
		// of them are tinted, particle texture, shading), reuse its model instead of building it again
		IconCoordinate particle = particleTexture(model, meta, faces);
		boolean ao = receivesAmbientOcclusion(block, model, meta);
		JsonArray blockEntityQuads = null;
		if (export.hasBlockEntity) {
			try {
				blockEntityQuads = blockEntityLooks.toModelQuads(block.namespaceId().toString(), blockEntityLooks.record(block, meta, null));
			} catch (Throwable t) {
				export.hasBlockEntity = false;
				warnings.add(block.namespaceId() + ": recording its tile entity failed: " + t);
			}
		}
		String renderKey = renderKey(faces, tints, particle, ao) + (blockEntityQuads == null ? "" : "|te" + BlockEntityLooks.lookKey(blockEntityQuads));
		Integer known = export.modelIndexByRender.get(renderKey);
		if (known != null) {
			export.modelIndexByMeta[meta] = known;
			export.yRotationByMeta[meta] = export.yRotationByRender.getOrDefault(renderKey, 0f);
			export.tintByMeta[meta] = recordedTint(block, meta, tints);
			return;
		}

		// BTA shifts some plants by a position-dependent offset. If the other positions give the same faces
		// shifted by the expected amounts, remove the offset and let BlueMap apply its own random offset.
		double[] offset = positionOffset(block, model, meta, faces);
		if (offset != null) {
			faces = translate(faces, -offset[0], -offset[1], -offset[2]);
			export.randomOffset = true;
		}

		// a look drawn only by a tile entity that is an earlier one turned (signs and statues turn in 22.5 degree
		// steps): reuse that model, turned by the variant (any angle; BlueMap applies it as a matrix)
		if (faces.isEmpty() && blockEntityQuads != null && !blockEntityQuads.isEmpty()) {
			for (Map.Entry<JsonArray, Integer> look : export.blockEntityLooks) {
				float y = BlockEntityLooks.turnedBy(look.getKey(), blockEntityQuads);
				if (Float.isNaN(y)) continue;
				export.modelIndexByMeta[meta] = look.getValue();
				export.yRotationByMeta[meta] = y;
				export.tintByMeta[meta] = -1;
				export.modelIndexByRender.put(renderKey, look.getValue());
				export.yRotationByRender.put(renderKey, y);
				return;
			}
		}

		int index = modelIndex(export, block, model, meta, faces, true, tints, blockEntityQuads);
		export.modelIndexByMeta[meta] = index;
		if (faces.isEmpty() && blockEntityQuads != null && !blockEntityQuads.isEmpty())
			export.blockEntityLooks.add(Map.entry(blockEntityQuads, index));
		if (export.text != null && blockEntityQuads != null && !export.textLines.containsKey(index)) queueTextLines(export, block, meta, index);
		if (export.pixels != null && blockEntityQuads != null && export.pixelSurfaces.size() == 0) {
			for (boolean on : new boolean[] {true, false}) {
				export.fieldWork.add(() -> {
					com.mojang.nbt.tags.CompoundTag tag = new com.mojang.nbt.tags.CompoundTag();
					tag.putBoolean(export.pixels.switchKey(), on);
					export.pixelSurfaces.add(on ? "1" : "0", blockEntityLooks.pixelSurfaces(block, meta, tag));
				});
			}
		}
		if (!export.fields.isEmpty() && blockEntityQuads != null && !export.fieldModels.containsKey(index)) {
			try {
				recordFields(export, block, model, meta, faces, tints, index, blockEntityQuads);
			} catch (Throwable t) {
				warnings.add(block.namespaceId() + ": recording saved fields failed: " + t);
				BlueMapClient.LOGGER.warn("BlueMap for BTA: recording the saved fields of {} failed", block.namespaceId(), t);
				export.fields = List.of();
			}
		}
		export.modelIndexByRender.put(renderKey, index);
	}

	/** Identifies a render exactly: corners, UVs, texture, vertex colour of each face, and the other model inputs. */
	private static String renderKey(List<Face> faces, int[] tints, IconCoordinate particle, boolean ao) {
		StringBuilder key = new StringBuilder(faces.size() * 64);
		key.append(ao).append('|').append(particle == null ? "-" : particle.namespaceId).append('|');
		for (int i = 0; i < faces.size(); i++) {
			Face f = faces.get(i);
			key.append(f.icon().namespaceId).append(tints[i] >= 0 ? '+' : '-').append(f.vertexColor()).append(':');
			for (int j = 0; j < 4; j++) {
				key.append(f.corners()[j][0]).append(',').append(f.corners()[j][1]).append(',').append(f.corners()[j][2])
						.append(',').append(f.uvs()[j][0]).append(',').append(f.uvs()[j][1]).append(';');
			}
		}
		return key.toString();
	}

	/** The meta value's tint (the first tinted face's); warns if faces have different tints, like {@link #modelIndex}. */
	private int recordedTint(Block<?> block, int meta, int[] tints) {
		int tint = -1;
		for (int faceTint : tints) {
			if (faceTint < 0) continue;
			if (tint >= 0 && tint != faceTint) {
				warnings.add(block.namespaceId() + " meta " + meta + ": several tint colours, using " + hex(tint));
			}
			if (tint < 0) tint = faceTint;
		}
		return tint;
	}

	/**
	 * Converts rendered faces to a model and returns its index in the block's model list (identical models are
	 * shared). With {@code recordTint}, the tint is stored as the meta value's tint.
	 */
	int modelIndex(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces, boolean recordTint) {
		return modelIndex(export, block, model, meta, faces, recordTint, null);
	}

	/** As above; {@code knownTints}: the faces' tints if already known (same order as {@code faces}). */
	int modelIndex(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces, boolean recordTint,
				   int[] knownTints) {
		return modelIndex(export, block, model, meta, faces, recordTint, knownTints, null);
	}

	/** As above; {@code extraQuads}: model quads to add (a tile entity's recorded look), or null. */
	int modelIndex(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces, boolean recordTint,
				   int[] knownTints, JsonArray extraQuads) {
		BlockColor blockColor = export.blockColor;
		Map<String, Integer> modelIndex = export.modelIndex;
		int light = Blocks.lightEmission[block.id()];
		{
			int[] tints = knownTints;
			if (tints == null) {
				tints = new int[faces.size()];
				for (int i = 0; i < tints.length; i++) tints[i] = faceTint(faces.get(i), blockColor, model, meta);
			}
			JsonArray quads = new JsonArray();
			for (int i = 0; i < faces.size(); i++) addQuads(quads, faces.get(i), tints[i] >= 0, light);
			if (extraQuads != null) quads.addAll(extraQuads);
			if (recordTint) export.tintByMeta[meta] = recordedTint(block, meta, tints);

			JsonObject modelJson = new JsonObject();
			JsonObject textures = new JsonObject();
			IconCoordinate particle = particleTexture(model, meta, faces);
			if (particle != null) textures.addProperty("particle", texturePath(particle));
			modelJson.add("textures", textures);
			if (!receivesAmbientOcclusion(block, model, meta)) modelJson.addProperty("ambientocclusion", false);
			modelJson.add("quads", quads);
			String text = GSON.toJson(modelJson);
			Integer index = modelIndex.get(text);
			if (index == null) {
				index = export.models.size();
				export.models.add(text);
				modelIndex.put(text, index);
			}
			return index;
		}
	}

	/**
	 * Tints of colorizer-based blocks (grass, leaves, water, ...): BTA loads its colormaps per dimension and season
	 * when a world loads, and the export may run at the title screen or in any world and season. So the summer
	 * overworld colormap is loaded here (the same file {@code Colorizer.setup} would pick) and sampled at the fake
	 * world's temperature and humidity; the game's own colorizers are never changed. It only decides which faces
	 * are tinted: the map colours these blocks with {@code @bta:} colours (climate and season).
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

	/** Colorizers some block is coloured with: their colour maps go into the pack. */
	private final Set<Colorizer> usedColorizers = new LinkedHashSet<>();

	/**
	 * The map's colour function for colorizer blocks ({@code @bta:<colorizer>[/<noise>]}): BlueMap colours them from
	 * the block's climate and the world's current season, like BTA. Null for other blocks (fixed colours).
	 */
	private String colorFunction(BlockColor blockColor) {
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
	private void addColormapWork(Deque<Runnable> work) {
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

	/** The copy steps (each small): every used texture and tint overlay, then the colour maps. */
	private Deque<Runnable> copyWork() {
		Deque<Runnable> work = new ArrayDeque<>();
		addTextureWork(work);
		addColormapWork(work);
		copyWorkTotal = work.size();
		return work;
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
		String function = colorFunction(blockColor);
		if (tint >= 0) blockColors.addProperty(key, function != null ? function : hex(tint));
		JsonObject props = new JsonObject();
		props.addProperty("fluid", fluidGroup(block));
		addOcclusion(props, block);
		blockProperties.add(key, props);
	}

	/** Blocks of one fluid (still and flowing water) share a material; the group is named after its first block. */
	private final Map<Object, String> fluidGroups = new HashMap<>();
	private String fluidGroup(Block<?> block) {
		return fluidGroups.computeIfAbsent(block.getMaterial(), material -> block.namespaceId().toString());
	}

	/**
	 * How strongly the block shades the corners of its neighbours' faces, BTA's own value (1 for opaque cubes, 0.8
	 * for leaves with Tree Shadows on, 0 for glass, ...): {@code occluding}, and {@code occlusionStrength} if partial.
	 */
	private void addOcclusion(JsonObject props, Block<?> block) {
		world.clear();
		world.set(POSITIONS[0][0], POSITIONS[0][1], POSITIONS[0][2], block, 0);
		float strength = block.getAmbientOcclusionStrength(world, new TilePos(POSITIONS[0][0], POSITIONS[0][1], POSITIONS[0][2]));
		props.addProperty("occluding", strength > 0);
		if (strength > 0 && strength < 1) props.addProperty("occlusionStrength", strength);
	}

	/** The edge neighbours of a block: shading corners without covering (and hiding) any face. */
	private static final int[][] EDGE_NEIGHBOURS = {
			{1, 1, 0}, {-1, 1, 0}, {1, -1, 0}, {-1, -1, 0}, {1, 0, 1}, {-1, 0, 1},
			{1, 0, -1}, {-1, 0, -1}, {0, 1, 1}, {0, -1, 1}, {0, 1, -1}, {0, -1, -1}};
	private final FakeWorld aoAlone = new FakeWorld(), aoShaded = new FakeWorld();

	/**
	 * Whether BTA shades the corners of this block's faces next to opaque blocks: drawn alone and with stone at its
	 * edges, with BTA's ambient occlusion on; shaded if any corner gets darker. (Most blocks are; light sources and
	 * some models aren't.) Two separate worlds, because BTA's lighting cache only resets when the world changes.
	 */
	private boolean receivesAmbientOcclusion(Block<?> block, BlockModel<?> model, int meta) {
		int[] at = POSITIONS[0];
		aoAlone.clear();
		aoAlone.set(at[0], at[1], at[2], block, meta);
		aoShaded.clear();
		aoShaded.set(at[0], at[1], at[2], block, meta);
		for (int[] d : EDGE_NEIGHBOURS) aoShaded.set(at[0] + d[0], at[1] + d[1], at[2] + d[2], Blocks.STONE, 0);
		Boolean setting = GameSettings.AMBIENT_OCCLUSION.value;
		GameSettings.AMBIENT_OCCLUSION.value = true;
		try {
			List<RecordingTessellator.Vertex> alone = renderVertices(model, aoAlone, at);
			List<RecordingTessellator.Vertex> shaded = renderVertices(model, aoShaded, at);
			if (alone.size() == shaded.size()) {
				for (int i = 0; i < alone.size(); i++) {
					if (brightness(shaded.get(i)) < brightness(alone.get(i)) - 0.01) return true;
				}
				return false;
			}
			return darkest(shaded) < darkest(alone) - 0.01;
		} catch (RuntimeException e) {
			return true;
		} finally {
			GameSettings.AMBIENT_OCCLUSION.value = setting;
		}
	}

	private List<RecordingTessellator.Vertex> renderVertices(BlockModel<?> model, FakeWorld in, int[] at) {
		tess.reset();
		model.render(tess, in, new TilePos(at[0], at[1], at[2]));
		return new ArrayList<>(tess.vertices());
	}

	/** A vertex's brightness (0-1): its shade times its colour's brightest channel. */
	private static double brightness(RecordingTessellator.Vertex v) {
		double shade = v.shade() < 0 ? 1 : (v.shade() & 0xFF) / 255.0;
		int c = v.color();
		int max = Math.max((c >> 16) & 0xFF, Math.max((c >> 8) & 0xFF, c & 0xFF));
		return shade * max / 255.0;
	}

	private static double darkest(List<RecordingTessellator.Vertex> vertices) {
		double min = 1;
		for (RecordingTessellator.Vertex v : vertices) min = Math.min(min, brightness(v));
		return min;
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
		return renderPrepared(model, at);
	}

	/** Renders the block at {@code at} in the world as it is set up (the block and any neighbours). */
	List<Face> renderPrepared(BlockModel<?> model, int[] at) {
		TilePos pos = new TilePos(at[0], at[1], at[2]);
		tess.reset();
		model.render(tess, world, pos);
		List<RecordingTessellator.Vertex> vertices = new ArrayList<>(tess.vertices());

		// Which faces BTA colours: draw again with a marker colour as the block's colour. (Asking the model is
		// unreliable, and at the title screen BTA's colorizers give white.) Faces a model colours by itself (e.g.
		// redstone power) show up as non-white in the normal render.
		List<RecordingTessellator.Vertex> marked = null;
		Block<?> block = model.block;
		if (colors.hasDispatch(block)) {
			BlockColor original = colors.getDispatch(block);
			colors.addDispatch(block, MARKER_COLOR);
			try {
				tess.reset();
				model.render(tess, world, pos);
				if (tess.vertices().size() == vertices.size()) marked = new ArrayList<>(tess.vertices());
			} finally {
				colors.addDispatch(block, original);
			}
		}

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

			int color = averageColor(q);
			boolean tinted = (color & WHITE) != WHITE || marked != null && isMarker(averageColor(marked.subList(i, i + 4)));
			faces.add(new Face(corners, icon, uvs, color, side(n), tinted));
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
			moved.add(new Face(corners, f.icon, f.uvs, f.vertexColor, f.side, f.tinted));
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
	 * The face's tint (RGB) or -1. Only faces BTA colours ({@link Face#tinted}) get one, and like BTA, only where the
	 * texture's tint mask allows.
	 * <ul>
	 * <li>Colorizer blocks (grass, leaves, water): the summer colour from {@link #summerColor}. The recorded colour
	 * isn't used: it is whatever season the game's colorizers are in right now, or white at the title screen.</li>
	 * <li>Other blocks: the recorded vertex colour (e.g. redstone power), else BTA's block colour.</li>
	 * </ul>
	 */
	private int faceTint(Face face, BlockColor blockColor, BlockModel<?> model, int meta) {
		if (mask(face.icon) == MaskCoverage.NONE) return -1;
		int vertex = face.vertexColor & WHITE;

		// BTA only colours water by climate with the Biome Water video setting on; the export follows the player's
		if (blockColor instanceof BlockColorWater && !GameSettings.BIOME_WATER.value) return -1;
		if (!face.tinted) return -1;
		if (blockColor instanceof BlockColorCustom custom) return summerColor(custom.colorizer);

		if (vertex != WHITE) return vertex;
		if (blockColor == null) return -1;
		TilePos pos = new TilePos(POSITIONS[0][0], POSITIONS[0][1], POSITIONS[0][2]);
		world.clear();
		world.set(pos.x(), pos.y(), pos.z(), model.block, meta);
		int color = blockColor.getWorldColor(world, pos, 0) & WHITE;
		return color == WHITE ? -1 : color;
	}

	/** A colour no block uses, given as the block's colour while finding out which faces BTA colours. */
	private static final int MARKER = 0xFE01FD;
	private static final BlockColor MARKER_COLOR = new BlockColor() {
		@Override public int getFallbackColor(int meta, int tintIndex) { return MARKER; }
		@Override public int getWorldColor(WorldSource source, TilePosc tilePos, int tintIndex) { return MARKER; }
	};

	/** The marker colour, possibly darkened by BTA's shading (old-style models multiply it in). */
	private static boolean isMarker(int rgb) {
		int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
		return r > 32 && g <= 4 && Math.abs(r - b) <= 4;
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
	private void addTextureWork(Deque<Runnable> work) {
		BufferedImage color = atlas.layerImageMap.get("color");
		BufferedImage mask = atlas.layerImageMap.get("maskColor");
		if (color == null) {
			warnings.add("BTA's block atlas has no colour layer; no textures written");
			return;
		}
		for (IconCoordinate icon : usedIcons) work.add(() -> {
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
		});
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
			// BTA's connected glass textures are a video setting; the export follows the player's choice
			digest.update(("connected glass " + GameSettings.CONNECTED_GLASS.value + "\n").getBytes(StandardCharsets.UTF_8));
			digest.update(("biome water " + GameSettings.BIOME_WATER.value + "\n").getBytes(StandardCharsets.UTF_8));
			// leaves shade their neighbours only with Tree Shadows on
			digest.update(("tree shadows " + GameSettings.TREE_SHADOWS.value + "\n").getBytes(StandardCharsets.UTF_8));
			digest.update(("text outline " + GameSettings.TEXT_OUTLINE_QUALITY.value + "\n").getBytes(StandardCharsets.UTF_8));
			// items in gold meshes are drawn flat or 3D by this setting
			digest.update(("items 3d " + GameSettings.ITEMS_3D.value + "\n").getBytes(StandardCharsets.UTF_8));
			// sign text is drawn with the player's font choice (by its key: the font object's text is a memory address)
			digest.update(("font " + GameSettings.FONT.value.getKey() + "\n").getBytes(StandardCharsets.UTF_8));
			// tile entity textures (signs, statues, ...) aren't in the block atlas: texture packs count by name
			for (TexturePack pack : Minecraft.getMinecraft().texturePackList.selectedTexturePacks())
				digest.update(("texture pack " + pack.fileName + "\n").getBytes(StandardCharsets.UTF_8));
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
