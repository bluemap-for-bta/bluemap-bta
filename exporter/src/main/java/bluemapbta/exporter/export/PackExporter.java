package bluemapbta.exporter.export;

import bluemapbta.exporter.ExporterMod;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.render.block.color.BlockColorDispatcher;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.BlockModelDispatcher;
import net.minecraft.client.render.block.model.BlockModelFluid;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.collection.NamespaceID;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Exports a BlueMap resource pack from the running client: every registered block (mods included) is rendered for
 * each metadata value into a {@link RecordingTessellator}, and the recorded faces become raw-face ({@code quads})
 * models of the BlueMap for BTA fork (see the fork's {@code docs/bta-resource-pack.md}).
 * <p>
 * The pack is written to {@code <instance>/bluemap-bta/bluemap-bta-resources-<hash>.zip}, the hash identifying the
 * pack's content (every file but the info file): the server re-renders its maps when the pack's name changes, so
 * an export that comes out the same (e.g. after adding a client-only mod) keeps the name and causes no re-render.
 * A pack is only built when no pack in the folder was made for this client's fingerprint (exporter version, mods,
 * block textures and settings, see {@link ExportFingerprint}) yet. Older packs are kept (switching back reuses one)
 * and pointed out to the player, who may delete them.
 * <p>
 * This class schedules the export (per block and meta value, then the queued work, in slices of the frame) and
 * assembles the pack's files; the parts are in {@link BlockMetaExporter} (one meta value), {@link BlockFaceExporter}
 * (models, tints, textures), {@link SavedFieldRules} (saved tile entity data, text, font), {@link HeldItemCatalog}
 * (held item looks), {@link NeighborShapes}, {@link FluidExporter} and {@link PackWriter} (the zip, on a background
 * thread).
 */
public final class PackExporter {

	/**
	 * Bump to force a re-export after changing what the exporter writes. Must match the fork's
	 * {@code BtaResourcePacks.PACK_FORMAT}: the server only uses packs of exactly this format.
	 */
	static final int PACK_FORMAT_VERSION = 46;
	/** Suffix of a block's id for its look in retro worlds (see {@link ExportSettings}): {@code block/door_dungeon_bronze.retro}. */
	static final String RETRO_SUFFIX = ".retro";
	static final String INFO_FILE = "bluemap-bta-extract.json";
	static final String NAMESPACE = "bluemap-bta";

	static final int META_VALUES = 256;
	/** Positions the blocks are rendered at; three, to detect and remove BTA's position-dependent plant offset. */
	static final int[][] POSITIONS = {{0, 64, 0}, {37, 70, -21}, {-58, 90, 113}};

	static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	/** The export in progress (from its start until its pack is written, it failed or it was abandoned), or null. */
	private static volatile PackExporter running;

	private final BlockModelDispatcher models = BlockModelDispatcher.getInstance();
	private final BlockColorDispatcher colors = BlockColorDispatcher.getInstance();
	private final Path packFolder;
	private final String fingerprint;
	private final int generation = TextureRegistry.reloadGeneration;
	private final long startTime = System.currentTimeMillis();
	final List<Block<?>> blocks;
	final List<String> warnings = new ArrayList<>();
	/** The pack's JSON files by zip path. */
	final Map<String, String> jsonFiles = new LinkedHashMap<>();
	/** The pack's images by zip path. */
	final Map<String, BufferedImage> images = new LinkedHashMap<>();
	int modelCount = 0;

	private final JsonObject blockColors = new JsonObject();
	private final JsonObject blockProperties = new JsonObject();
	private final Set<String> exportedKeys = new LinkedHashSet<>();
	private final List<String> skipped = new ArrayList<>();
	private final ExportTimings timings = new ExportTimings();

	// Scheduling state (main thread only, except the flags set by the writer thread)
	private int blockIndex = 0;
	private int meta = 0;
	private BlockExport current;
	/** The retro pass (after the neighbor shapes): blocks that asked whether the world is retro, drawn again. */
	private List<Block<?>> retroBlocks;
	private int retroIndex;
	private boolean retroPass;
	/** Per block: its normal export's output, to drop a retro export that comes out the same. */
	private final Map<Block<?>, String> normalOutput = new HashMap<>();
	private Deque<Runnable> copyWork;
	private int copyWorkTotal;
	private boolean writing;
	/** Set by the writer thread: the pack is written (or writing it failed), and how many older packs there are. */
	private volatile boolean finished, failed;
	private volatile int olderPackCount;

	private final NeighborShapes neighborShapes = new NeighborShapes(this);
	final BlockFaceExporter blockFaceExporter = new BlockFaceExporter(warnings, images);
	private final TileEntityCapture tileEntityCapture = new TileEntityCapture(images, warnings);
	private final SignText signText = new SignText(tileEntityCapture, images);
	private final FlagPixels flagPixels = new FlagPixels(tileEntityCapture);
	private final HeldItems heldItems = new HeldItems(tileEntityCapture);
	private final SavedFieldRules savedFieldRules = new SavedFieldRules(this, tileEntityCapture, signText, flagPixels, heldItems);
	private final HeldItemCatalog heldItemCatalog = new HeldItemCatalog(heldItems, savedFieldRules);
	private final BlockMetaExporter blockMetaExporter = new BlockMetaExporter(blockFaceExporter, tileEntityCapture, savedFieldRules, flagPixels, warnings);
	private final FluidExporter fluidExporter = new FluidExporter(blockFaceExporter, jsonFiles, blockColors, blockProperties);

	/** True from the start of an export until its pack is written, it failed or it was abandoned. */
	public static boolean isRunning() {
		return running != null;
	}

	private PackExporter(Path packFolder, String fingerprint) {
		running = this;
		this.packFolder = packFolder;
		this.fingerprint = fingerprint;
		this.blocks = new ArrayList<>(Blocks.blockMap.values());
		this.blocks.sort(Comparator.comparingInt(Block::id));
		ExportSettings.blocksAskedIfRetro.clear();
		TileEntityRecorder.setColorizerMarkerSource(ColorizerMarkers::argb);
	}

	/** Starts an export unless the existing pack is up to date; returns the running export, or null. */
	public static PackExporter start(Path packFolder) {
		String fingerprint = ExportFingerprint.compute();
		Path existing = findUpToDatePack(packFolder, fingerprint);
		if (existing != null) {
			ExporterMod.LOGGER.info("BlueMap for BTA: {} is up to date", existing);
			countAndLogOlderPacks(existing);
			return null;
		}
		ExporterMod.LOGGER.info("BlueMap for BTA: exporting the resource pack in the background ...");
		// BTA's fire model initialises this on first use, which takes most of a second: do it now, while the game
		// is still starting, not in the middle of the export
		Objects.requireNonNull(WorldEmpty.INSTANCE);
		return new PackExporter(packFolder, fingerprint);
	}

	/** The pack in the folder made for this fingerprint, or null. */
	private static Path findUpToDatePack(Path packFolder, String fingerprint) {
		if (!Files.isDirectory(packFolder)) return null;
		try (var files = Files.list(packFolder)) {
			return files.filter(f -> isPackName(f.getFileName().toString()))
					.filter(f -> fingerprint.equals(ExportFingerprint.read(f)))
					.findFirst().orElse(null);
		} catch (IOException e) {
			return null;
		}
	}

	private static boolean isPackName(String fileName) {
		return fileName.startsWith(PackWriter.PACK_PREFIX) && fileName.endsWith(PackWriter.PACK_SUFFIX);
	}

	/**
	 * True if the game reloaded its textures or models while this export was still recording; it must start over.
	 * Once the pack is being written everything it needs has been read, so a reload no longer matters.
	 */
	public boolean isOutdated() {
		return !writing && TextureRegistry.reloadGeneration != generation;
	}

	/** Ends this export without a pack (it failed, or is replaced by a new one). */
	public void abandon() {
		if (running == this) running = null;
	}

	/**
	 * Works on the export on the main thread (BTA's block renderers share state with the game's chunk rendering, so
	 * they can't run elsewhere) for about {@code budgetNanos}, then returns. Returns true once all blocks are done and
	 * the pack is being written (on a background thread: that part touches no game state).
	 */
	public boolean step(long budgetNanos) {
		if (writing) return true;
		timings.countFrame();
		long deadline = System.nanoTime() + budgetNanos;
		ExportSettings.apply();
		try {
			while (System.nanoTime() < deadline) {
				long t0 = System.nanoTime();
				ExportTimings.Phase phase = currentPhase();
				try {
					if (runNextUnit(phase)) return true;
				} finally {
					timings.addPhase(phase, System.nanoTime() - t0);
				}
			}
		} finally {
			ExportSettings.restore();
		}
		return false;
	}

	/** What the next unit of work is: the export's order of work, in one place. */
	private ExportTimings.Phase currentPhase() {
		if (blockIndex < blocks.size()) return current != null && !current.fieldWork.isEmpty() ? ExportTimings.Phase.SAVED_FIELDS : ExportTimings.Phase.BLOCKS;
		if (savedFieldRules.hasFontWork()) return ExportTimings.Phase.FONT;
		if (heldItemCatalog.hasWork()) return ExportTimings.Phase.ITEM_LOOKS;
		if (copyWork == null) return ExportTimings.Phase.NEIGHBOR_SHAPES; // and the retro pass, until the texture copies are queued
		return ExportTimings.Phase.TEXTURE_COPIES;
	}

	/** One unit of work; true once the pack is being written. */
	private boolean runNextUnit(ExportTimings.Phase phase) {
		switch (phase) {
			case BLOCKS, SAVED_FIELDS -> {
				Block<?> block = blocks.get(blockIndex);
				long t = System.nanoTime();
				try {
					exportNextMeta(block);
				} finally {
					timings.addBlock(block, System.nanoTime() - t);
				}
			}
			case FONT -> runFontWork();
			case ITEM_LOOKS -> runItemLookWork();
			case NEIGHBOR_SHAPES -> runShapesOrRetroPass();
			case TEXTURE_COPIES -> {
				Runnable copy = copyWork.poll();
				if (copy != null) {
					copy.run();
					return false;
				}
				copyOutAndStartWriter();
				return true;
			}
		}
		return false;
	}

	/** The font (for text on signs), one small recording per unit. */
	private void runFontWork() {
		Runnable font = savedFieldRules.pollFontWork();
		try {
			font.run();
		} catch (Throwable t) {
			addWarning("recording the font failed: " + t);
			savedFieldRules.clearFontWork();
		}
	}

	/** Item looks (for statues' held items), one recording per unit. */
	private void runItemLookWork() {
		Runnable item = heldItemCatalog.pollWork();
		try {
			item.run();
		} catch (Throwable t) {
			String warning = "recording an item look failed: " + t;
			if (addWarning(warning)) ExporterMod.LOGGER.warn("BlueMap for BTA: recording an item look failed", t);
		}
	}

	/**
	 * The blocks whose look depends on their neighbors (all blocks' models must be known), then the retro pass: blocks
	 * whose model asked whether the world is retro (in any pass so far), drawn again as in a retro world, under their
	 * id + ".retro", followed by their neighbor shapes. When both are done, the texture copies are queued.
	 */
	private void runShapesOrRetroPass() {
		if (neighborShapes.step()) return;
		if (retroBlocks == null) {
			retroBlocks = new ArrayList<>(ExportSettings.blocksAskedIfRetro);
			retroBlocks.removeIf(b -> !exportedKeys.contains(b.namespaceId().toString()) || models.getDispatch(b) instanceof BlockModelFluid);
			retroBlocks.sort(Comparator.comparingInt(Block::id));
			if (!retroBlocks.isEmpty()) {
				ExporterMod.LOGGER.info("BlueMap for BTA: {} blocks asked whether the world is retro; drawing them again: {}",
						retroBlocks.size(), retroBlocks.stream().map(b -> b.namespaceId().toString()).collect(Collectors.joining(", ")));
			}
		}
		if (retroIndex < retroBlocks.size()) {
			retroPass = true;
			ExportSettings.retroWorld = true;
			try {
				exportNextMeta(retroBlocks.get(retroIndex));
			} finally {
				ExportSettings.retroWorld = false;
				retroPass = false;
			}
			return;
		}
		// then copy the textures and colour maps out of the game, one at a time
		copyWork = queueCopyWork();
	}

	private boolean addWarning(String warning) {
		if (warnings.contains(warning)) return false;
		warnings.add(warning);
		return true;
	}

	/** How many other packs (other mods, textures or settings) are in the folder; known once the pack is written. */
	public int olderPackCount() {
		return olderPackCount;
	}

	/**
	 * Lists the other packs in the pack's folder (made for other mods, textures or settings): kept, so switching
	 * back reuses one, but the player may delete them. Returns how many there are.
	 */
	private static int countAndLogOlderPacks(Path current) {
		List<String> older = new ArrayList<>();
		try (var files = Files.list(current.toAbsolutePath().getParent())) {
			files.map(f -> f.getFileName().toString())
					.filter(PackExporter::isPackName)
					.filter(n -> !n.equals(current.getFileName().toString()))
					.sorted()
					.forEach(older::add);
		} catch (IOException e) {
			return 0;
		}
		if (!older.isEmpty()) {
			ExporterMod.LOGGER.info("BlueMap for BTA: older map resource packs in {} (other mods, textures or settings; " +
					"delete them if you no longer need them): {}", current.toAbsolutePath().getParent(), String.join(", ", older));
		}
		return older.size();
	}

	/** True once the pack file is written (or writing it failed, see {@link #hasFailed}). */
	public boolean isFinished() {
		return finished;
	}

	public boolean hasFailed() {
		return failed;
	}

	/** How far the export is (0-100), for the progress display. Weighted by roughly how long each part takes. */
	public int progressPercent() {
		if (writing) return 100;
		double main = (double) blockIndex / Math.max(blocks.size(), 1);
		double copy = copyWork == null ? 0 : 1 - (double) copyWork.size() / Math.max(copyWorkTotal, 1);
		return (int) Math.min(99, 20 * main + 75 * (blockIndex < blocks.size() ? 0 : neighborShapes.progress()) + 5 * copy);
	}

	/** One unit of work on a block: one metadata value, or the whole block for fluids and skipped blocks. */
	private void exportNextMeta(Block<?> block) {
		NamespaceID exportId = exportIdOf(block, retroPass);
		String key = exportId.toString();
		BlockModel<?> model = models.getDispatch(block);
		if (block == Blocks.AIR) {
			advanceToNextBlock();
			return;
		}
		// the ids become zip entry names
		if (!isSafeId(exportId)) {
			warnings.add(key + ": not a usable block id, skipped");
			if (!retroPass) skipped.add(key);
			advanceToNextBlock();
			return;
		}
		// blocks BTA draws nothing for (signs, flags, statues: their tile entity is drawn instead; moving pistons, upper
		// statue halves) get a model too: the tile entity's look, or empty
		if (model == null) {
			if (!retroPass) skipped.add(key); // the placeholder pack stays the fallback
			if (!retroPass) neighborShapes.recordMetaClasses(block, null);
			advanceToNextBlock();
			return;
		}
		if (model instanceof BlockModelFluid) {
			try {
				fluidExporter.export(block, model);
				neighborShapes.recordMetaClasses(block, null);
				exportedKeys.add(key);
				modelCount++;
			} catch (Throwable t) {
				warnings.add(key + ": " + t);
				skipped.add(key);
			}
			advanceToNextBlock();
			return;
		}

		try {
			if (current == null) current = startBlockExport(block, model, exportId);
			// saved-field recordings (layer 2) are queued and done one per step, so they don't add up to a hitch
			if (!current.fieldWork.isEmpty()) {
				try {
					current.fieldWork.poll().run();
				} catch (Throwable t) {
					warnings.add(key + ": recording saved fields failed: " + t);
					ExporterMod.LOGGER.warn("BlueMap for BTA: recording the saved fields of {} failed", key, t);
					current.fields = List.of();
					current.fieldWork.clear();
				}
				return;
			}
			if (meta < META_VALUES) {
				try {
					blockMetaExporter.export(current, block, model, meta);
				} catch (RuntimeException e) {
					// a meta value the block's model can't draw (e.g. a rotatable block's texture table only covers its
					// real states): it never occurs in the game; it gets meta 0's look instead of losing the block
					if (meta == 0) throw e;
					current.modelIndexByMeta[meta] = current.modelIndexByMeta[0];
					current.yRotationByMeta[meta] = current.yRotationByMeta[0];
					current.tintByMeta[meta] = current.tintByMeta[0];
					timings.addUndrawableMeta(key);
				}
				if (++meta < META_VALUES || !current.fieldWork.isEmpty()) return;
			}
			current.cullsIdentical = blockFaceExporter.cullsIdentical(block, model);
			if (!retroPass) neighborShapes.recordMetaClasses(block, current.lookClassByMeta());
			if (!neighborShapes.addIfDependent(block, model, current)) finishBlock(block, current, null);
		} catch (Throwable t) {
			warnings.add(key + ": " + t);
			if (!retroPass) skipped.add(key); // not written: the placeholder pack stays the fallback
			ExporterMod.LOGGER.warn("BlueMap for BTA: exporting {} failed", key, t);
		}
		advanceToNextBlock();
	}

	/** What the block draws a tile entity for (saved fields, held items, text, pixels), found out once per block. */
	private BlockExport startBlockExport(Block<?> block, BlockModel<?> model, NamespaceID exportId) {
		BlockExport export = new BlockExport(colors.getDispatch(block), exportId, retroPass);
		export.hasTileEntity = TileEntityCapture.hasRenderer(block);
		if (export.hasTileEntity) {
			export.fields = SavedFieldDefs.fields(block);
			export.attachments = HeldItems.attachments(block);
			export.text = SignText.text(block);
			export.pixels = FlagPixels.pixels(block);
		}
		if (!export.attachments.isEmpty()) heldItemCatalog.queueItemLooks();
		if (export.text != null) savedFieldRules.queueFont();
		return export;
	}

	/** True if the id can't climb out of the pack's folders as a zip entry name. */
	private static boolean isSafeId(NamespaceID id) {
		for (String part : new String[] {id.namespace(), id.value()}) {
			if (part.isEmpty() || part.contains("..") || part.contains("\\") || part.startsWith("/") || part.indexOf('\0') >= 0) return false;
		}
		return true;
	}

	private void advanceToNextBlock() {
		if (retroPass) retroIndex++;
		else blockIndex++;
		meta = 0;
		current = null;
	}

	/** Writes the block's blockstate, models, colours and properties; {@code variants} replaces the per-meta ones. */
	boolean finishBlock(Block<?> block, BlockExport export, JsonObject variantsOverride) {
		return finishBlock(block, export, variantsOverride, null, "");
	}

	/**
	 * As above; {@code blockStateOverride} (e.g. a multipart one) replaces the whole blockstate, and {@code more} (the
	 * neighbor table entry) counts when comparing a retro export with the normal one. False if this was a retro export
	 * that came out the same as the normal one: then nothing is written, and the map uses the normal look.
	 */
	boolean finishBlock(Block<?> block, BlockExport export, JsonObject variantsOverride, JsonObject blockStateOverride, String more) {
		if (blockStateOverride != null && variantsOverride == null) variantsOverride = new JsonObject();
		NamespaceID id = export.id;
		String key = id.toString();
		String modelBase = modelBase(id);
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
			SavedFieldRules.dropRedundantJoinedValues(export);
			blockState = SavedFieldRules.fieldBlockState(modelBase, export);
		}
		if (blockStateOverride != null) blockState = blockStateOverride;
		// the output without the block's own id, to compare the retro export with the normal one
		String output = GSON.toJson(blockState).replace(modelBase + "/", "<model>/") + "\n" + String.join("\n", export.models)
				+ "\n" + more.replace(key, "<id>");
		if (!export.retro) normalOutput.put(block, output);
		else if (output.equals(normalOutput.get(block))) return false;
		if (variantsOverride == null && !export.fields.isEmpty()) savedFieldRules.addTileEntityRule(key, export);
		if (variantsOverride == null && !export.attachments.isEmpty()) savedFieldRules.addAttachmentRules(key, export);
		if (variantsOverride == null && export.text != null) savedFieldRules.addTextRule(key, export);
		if (variantsOverride == null && export.pixels != null && !export.pixelSurfaces.isEmpty()) savedFieldRules.addPixelsRule(key, export);
		jsonFiles.put("assets/" + id.namespace() + "/blockstates/" + id.value() + ".json", GSON.toJson(blockState));
		for (int i = 0; i < export.models.size(); i++) {
			jsonFiles.put("assets/" + NAMESPACE + "/models/extracted/" + id.namespace() + "/" + id.value() + "/" + i + ".json",
					export.models.get(i));
		}
		modelCount += export.models.size();

		export.writeColors(key, blockColors, blockFaceExporter.colorizers);
		JsonObject props = new JsonObject();
		blockFaceExporter.addOcclusion(props, block);
		if (export.randomOffset) props.addProperty("randomOffset", true);
		if (export.cullsIdentical) props.addProperty("cullingIdentical", true);
		blockProperties.add(key, props);
		exportedKeys.add(key);
		return true;
	}

	static String modelBase(NamespaceID id) {
		return NAMESPACE + ":extracted/" + id.namespace() + "/" + id.value();
	}

	/** The id a block's export is written under: its own, or for its look in retro worlds its id + ".retro". */
	static NamespaceID exportIdOf(Block<?> block, boolean retro) {
		NamespaceID id = block.namespaceId();
		return retro ? new NamespaceID(id.namespace(), id.value() + RETRO_SUFFIX) : id;
	}

	/** The copy steps (each small): every used texture and tint overlay, then the colour maps. */
	private Deque<Runnable> queueCopyWork() {
		Deque<Runnable> work = new ArrayDeque<>();
		blockFaceExporter.addTextureWork(work);
		blockFaceExporter.colorizers.addColormapWork(work);
		copyWorkTotal = work.size();
		return work;
	}

	/** Copies what the pack needs from the game (main thread), then encodes and writes the zip on a background thread. */
	private void copyOutAndStartWriter() {
		writing = true;
		Map<String, String> texts = new LinkedHashMap<>();
		texts.put(INFO_FILE, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(infoFile()));
		texts.putAll(jsonFiles);
		texts.put("assets/minecraft/blockColors.json", GSON.toJson(blockColors));
		texts.put("assets/minecraft/blockProperties.json", GSON.toJson(blockProperties));
		JsonObject neighbors = neighborShapes.table();
		if (neighbors.size() > 0) texts.put("assets/minecraft/btaNeighbors.json", GSON.toJson(neighbors));
		savedFieldRules.writeRules(texts, heldItemCatalog.models);
		long renderMillis = System.currentTimeMillis() - startTime;
		String timing = timings.summary();
		timings.logSlowBlocks();
		neighborShapes.logSummary();
		int exported = exportedKeys.size();

		// not a daemon thread: the JVM waits for a pack that is being written, so closing the game doesn't leave half of one
		Thread writer = new Thread(() -> {
			try {
				PackWriter.Written written = PackWriter.write(packFolder, INFO_FILE, texts, images);
				Path zip = written.zip();
				if (written.sameAsExisting()) ExporterMod.LOGGER.info("BlueMap for BTA: the export came out the same as {}: the server " +
						"keeps using it without redrawing", zip.getFileName());
				ExporterMod.LOGGER.info("BlueMap for BTA: exported {} blocks ({} models, {} textures, {} skipped, {} warnings) to {} ({} ms rendering, {} ms total)",
						exported, modelCount, blockFaceExporter.usedIcons.size(), skipped.size(), warnings.size(), zip,
						renderMillis, System.currentTimeMillis() - startTime);
				ExporterMod.LOGGER.info("BlueMap for BTA: {}", timing);
				for (String warning : warnings) ExporterMod.LOGGER.warn("BlueMap for BTA export: {}", warning);
				olderPackCount = countAndLogOlderPacks(zip);
			} catch (Throwable t) {
				failed = true;
				ExporterMod.LOGGER.error("BlueMap for BTA: writing the resource pack failed", t);
			} finally {
				finished = true;
				abandon();
			}
		}, "BlueMap-BTA-PackWriter");
		writer.start();
	}

	/** The pack's info file: what it was made from and with. Not part of the content hash. */
	private JsonObject infoFile() {
		JsonObject info = new JsonObject();
		info.addProperty("format", PACK_FORMAT_VERSION);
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
		info.addProperty("textures", blockFaceExporter.usedIcons.size());
		info.add("exportedBlocks", GSON.toJsonTree(exportedKeys));
		info.add("skippedBlocks", GSON.toJsonTree(skipped));
		info.add("warnings", GSON.toJsonTree(warnings));
		return info;
	}

}
