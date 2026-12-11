package bluemapbta.exporter.export;

import bluemapbta.exporter.BlueMapClient;
import bluemapbta.exporter.export.BlockModels.Face;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.render.block.color.BlockColor;
import net.minecraft.client.render.block.color.BlockColorDispatcher;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.BlockModelDispatcher;
import net.minecraft.client.render.block.model.BlockModelFluid;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.collection.NamespaceID;
import net.minecraft.core.util.helper.Side;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
 * This class runs the export (per block and meta value, then the queued work) and writes the pack; the parts are in
 * {@link BlockModels} (models, tints, ambient occlusion, textures), {@link SavedFieldExport} (saved tile entity data,
 * text, font), {@link ItemLookExport} (held item looks), {@link NeighbourShapes} and {@link ExportFingerprint}.
 */
public final class PackExporter {

	/**
	 * Bump to force a re-export after changing what the exporter writes. Must match the fork's
	 * {@code BtaResourcePacks.PACK_FORMAT}: the server only uses packs of exactly this format.
	 */
	static final int FORMAT = 45;
	/** Suffix of a block's id for its look in retro worlds (see {@link ExportLook}): {@code block/door_dungeon_bronze.retro}. */
	static final String RETRO_SUFFIX = ".retro";
	/** Pack file names: {@code bluemap-bta-resources-<first 16 hex digits of the content hash>.zip}. */
	public static final String PACK_PREFIX = "bluemap-bta-resources-", PACK_SUFFIX = ".zip";
	private static final int HASH_LENGTH = 16;
	static final String INFO_FILE = "bluemap-bta-extract.json";
	static final String NAMESPACE = "bluemap-bta";

	static final int META_VALUES = 256;
	/** Positions the blocks are rendered at; three, to detect and remove BTA's position-dependent plant offset. */
	static final int[][] POSITIONS = {{0, 64, 0}, {37, 70, -21}, {-58, 90, 113}};

	static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private final BlockModelDispatcher models = BlockModelDispatcher.getInstance();
	private final BlockColorDispatcher colors = BlockColorDispatcher.getInstance();
	final List<String> warnings = new ArrayList<>();

	// Incremental export state (main thread only; see step)
	private final Path dataFolder;
	private volatile Path zip; // set once written
	private final String fingerprint;
	private final int generation = TextureRegistry.reloadGeneration;
	private final long startTime = System.currentTimeMillis();
	final List<Block<?>> blocks;
	private int blockIndex = 0;
	private int meta = 0;
	/** The retro pass (after the neighbour shapes): blocks that asked whether the world is retro, drawn again. */
	private List<Block<?>> retroBlocks;
	private int retroIndex;
	private boolean retroPass;
	/** Per block: its normal export's output, to drop a retro export that comes out the same. */
	private final Map<Block<?>, String> normalOutput = new HashMap<>();
	private BlockExport current;
	final Map<String, String> files = new LinkedHashMap<>(); // zip path -> JSON text
	private final JsonObject blockColors = new JsonObject();
	private final JsonObject blockProperties = new JsonObject();
	private final List<String> exportedKeys = new ArrayList<>();
	private final List<String> skipped = new ArrayList<>();
	int modelCount = 0;
	private boolean writing;
	/** Set by the writer thread: the pack is written (or writing it failed). */
	private volatile boolean written, failed;
	private Deque<Runnable> copyWork;
	private int copyWorkTotal;
	final Map<String, BufferedImage> images = new LinkedHashMap<>();
	private final NeighbourShapes shapes = new NeighbourShapes(this);
	final BlockModels blockModels = new BlockModels(warnings, images);
	private final BlockEntityLooks blockEntityLooks = new BlockEntityLooks(images, warnings);
	private final TextLooks textLooks = new TextLooks(blockEntityLooks, images);
	private final FlagLooks flagLooks = new FlagLooks(blockEntityLooks);
	private final HeldItemLooks heldItems = new HeldItemLooks(blockEntityLooks);
	private final SavedFieldExport savedFields = new SavedFieldExport(this, blockEntityLooks, textLooks, flagLooks, heldItems);
	private final ItemLookExport itemLooks = new ItemLookExport(heldItems, savedFields);

	/** The export in progress (from its start until its pack is written, it failed or it was abandoned), or null. */
	private static volatile PackExporter running;

	/** True from the start of an export until its pack is written, it failed or it was abandoned. */
	public static boolean isRunning() {
		return running != null;
	}

	private PackExporter(Path dataFolder, String fingerprint) {
		running = this;
		ExportLook.askedRetro.clear();
		this.dataFolder = dataFolder;
		this.fingerprint = fingerprint;
		this.blocks = new ArrayList<>(Blocks.blockMap.values());
		this.blocks.sort(Comparator.comparingInt(Block::id));
		BlockEntityRecorder.fallbackColors = BlockEntityLooks::marker;
	}

	/** Starts an export unless the existing pack is up to date; returns the running export, or null. */
	public static PackExporter start(Path dataFolder) {
		String fingerprint = ExportFingerprint.compute();
		Path existing = packFor(dataFolder, fingerprint);
		if (existing != null) {
			BlueMapClient.LOGGER.info("BlueMap for BTA: {} is up to date", existing);
			logOlderPacks(existing);
			return null;
		}
		BlueMapClient.LOGGER.info("BlueMap for BTA: exporting the resource pack in the background ...");
		// BTA's fire model initialises this on first use, which takes most of a second: do it now, while the game
		// is still starting, not in the middle of the export
		Objects.requireNonNull(WorldEmpty.INSTANCE);
		return new PackExporter(dataFolder, fingerprint);
	}

	/** The pack in the folder made for this fingerprint, or null. */
	private static Path packFor(Path dataFolder, String fingerprint) {
		if (!Files.isDirectory(dataFolder)) return null;
		try (var files = Files.list(dataFolder)) {
			return files.filter(f -> {
						String n = f.getFileName().toString();
						return n.startsWith(PACK_PREFIX) && n.endsWith(PACK_SUFFIX);
					})
					.filter(f -> fingerprint.equals(ExportFingerprint.read(f)))
					.findFirst().orElse(null);
		} catch (IOException e) {
			return null;
		}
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
	/** Time spent per phase (main thread), for the log: see {@link #PHASES}. */
	private final long[] phaseNanos = new long[6];
	/** Time spent per block (first pass) and its longest single step, for the slowest-blocks log line. */
	private final Map<String, long[]> blockNanos = new HashMap<>();
	/** Per block: meta values its model couldn't draw (given meta 0's look). */
	private final Map<String, Integer> undrawableMetas = new TreeMap<>();
	private static final String[] PHASES = {"blocks", "saved block entity data", "font", "item looks", "neighbour shapes", "texture copies"};
	private int steps;

	public boolean step(long budgetNanos) {
		if (writing) return true;
		steps++;
		long deadline = System.nanoTime() + budgetNanos;
		ExportLook.begin();
		try {
			while (System.nanoTime() < deadline) {
				long t0 = System.nanoTime();
				int phase = phase();
				try {
					if (stepOnce()) return true;
				} finally {
					phaseNanos[phase] += System.nanoTime() - t0;
				}
			}
		} finally {
			ExportLook.end();
		}
		return false;
	}

	private int phase() {
		if (blockIndex < blocks.size()) return current != null && !current.fieldWork.isEmpty() ? 1 : 0;
		if (savedFields.fontWork != null && !savedFields.fontWork.isEmpty()) return 2;
		if (itemLooks.work != null && !itemLooks.work.isEmpty()) return 3;
		if (copyWork == null) return 4; // neighbour shapes run until the texture copies are set up
		return 5;
	}

	/** One unit of work; true once the pack is being written. */
	private boolean stepOnce() {
		{
			if (blockIndex < blocks.size()) {
				Block<?> stepped = blocks.get(blockIndex);
				long t = System.nanoTime();
				try {
					stepBlock(stepped);
				} finally {
					long took = System.nanoTime() - t;
					long[] total = blockNanos.computeIfAbsent(stepped.namespaceId().toString(), k -> new long[2]);
					total[0] += took;
					total[1] = Math.max(total[1], took);
				}
				return false;
			}
			// the font (for text on signs)
			if (savedFields.fontWork != null && !savedFields.fontWork.isEmpty()) {
				Runnable font = savedFields.fontWork.poll();
				try {
					font.run();
				} catch (Throwable t) {
					String warning = "recording the font failed: " + t;
					if (!warnings.contains(warning)) warnings.add(warning);
					savedFields.fontWork.clear();
				}
				return false;
			}
			// item looks (for statues' held items), one recording per step
			if (itemLooks.work != null && !itemLooks.work.isEmpty()) {
				Runnable item = itemLooks.work.poll();
				try {
					item.run();
				} catch (Throwable t) {
					String warning = "recording an item look failed: " + t;
					if (!warnings.contains(warning)) {
						warnings.add(warning);
						BlueMapClient.LOGGER.warn("BlueMap for BTA: recording an item look failed", t);
					}
				}
				return false;
			}
			// second pass: blocks whose look depends on their neighbours (all blocks' models must be known)
			if (shapes.step()) return false;
			// retro pass: blocks whose model asked whether the world is retro (in any of the passes so far), drawn
			// again as in a retro world, under their id + ".retro"; then their neighbour shapes
			if (retroBlocks == null) {
				retroBlocks = new ArrayList<>(ExportLook.askedRetro);
				retroBlocks.removeIf(b -> !exportedKeys.contains(b.namespaceId().toString()) || models.getDispatch(b) instanceof BlockModelFluid);
				retroBlocks.sort(Comparator.comparingInt(Block::id));
				if (!retroBlocks.isEmpty()) BlueMapClient.LOGGER.info("BlueMap for BTA: {} blocks asked whether the world is retro; drawing them again: {}",
						retroBlocks.size(), retroBlocks.stream().map(b -> b.namespaceId().toString()).collect(java.util.stream.Collectors.joining(", ")));
			}
			if (retroIndex < retroBlocks.size()) {
				retroPass = true;
				ExportLook.retro = true;
				try {
					stepBlock(retroBlocks.get(retroIndex));
				} finally {
					ExportLook.retro = false;
					retroPass = false;
				}
				return false;
			}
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
					.filter(n -> n.startsWith(PACK_PREFIX) && n.endsWith(PACK_SUFFIX))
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
		NamespaceID exportId = exportId(block, retroPass);
		String key = exportId.toString();
		BlockModel<?> model = models.getDispatch(block);
		if (block == Blocks.AIR) {
			nextBlock();
			return;
		}
		// blocks BTA draws nothing for (signs, flags, statues: their tile entity is drawn instead; moving pistons, upper
		// statue halves) get a model too: the tile entity's look, or empty
		if (model == null) {
			if (!retroPass) skipped.add(key); // the placeholder pack stays the fallback
			if (!retroPass) shapes.recordMetaClasses(block, null);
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
				skipped.add(key);
			}
			nextBlock();
			return;
		}

		try {
			if (current == null) {
				current = new BlockExport(colors.getDispatch(block), exportId, retroPass);
				current.hasBlockEntity = BlockEntityLooks.hasRenderer(block);
				if (current.hasBlockEntity) current.fields = SavedFields.fields(block);
				if (current.hasBlockEntity) current.attachments = HeldItemLooks.attachments(block);
				if (!current.attachments.isEmpty()) itemLooks.queueItemLooks();
				if (current.hasBlockEntity) current.text = TextLooks.text(block);
				if (current.text != null) savedFields.queueFont();
				if (current.hasBlockEntity) current.pixels = FlagLooks.pixels(block);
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
				try {
					exportMeta(current, block, model, meta);
				} catch (RuntimeException e) {
					// a meta value the block's model can't draw (e.g. a rotatable block's texture table only covers its
					// real states): it never occurs in the game; it gets meta 0's look instead of losing the block
					if (meta == 0) throw e;
					current.modelIndexByMeta[meta] = current.modelIndexByMeta[0];
					current.yRotationByMeta[meta] = current.yRotationByMeta[0];
					current.tintByMeta[meta] = current.tintByMeta[0];
					undrawableMetas.merge(key, 1, Integer::sum);
				}
				if (++meta < META_VALUES || !current.fieldWork.isEmpty()) return;
			}
			current.cullsIdentical = blockModels.cullsIdentical(block, model);
			if (!retroPass) shapes.recordMetaClasses(block, current.lookClassByMeta());
			if (!shapes.addIfDependent(block, model, current)) finishBlock(block, current, null);
		} catch (Throwable t) {
			warnings.add(key + ": " + t);
			if (!retroPass) skipped.add(key); // not written: the placeholder pack stays the fallback
			BlueMapClient.LOGGER.warn("BlueMap for BTA: exporting {} failed", key, t);
		}
		nextBlock();
	}

	private void nextBlock() {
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
	 * neighbour table entry) counts when comparing a retro export with the normal one. False if this was a retro export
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
		if (variantsOverride == null && !export.fields.isEmpty()) blockState = SavedFieldExport.fieldBlockState(modelBase, export);
		if (blockStateOverride != null) blockState = blockStateOverride;
		// the output without the block's own id, to compare the retro export with the normal one
		String output = GSON.toJson(blockState).replace(modelBase + "/", "<model>/") + "\n" + String.join("\n", export.models)
				+ "\n" + more.replace(key, "<id>");
		if (!export.retro) normalOutput.put(block, output);
		else if (output.equals(normalOutput.get(block))) return false;
		if (variantsOverride == null && !export.fields.isEmpty()) savedFields.addBlockEntityRule(key, export);
		if (variantsOverride == null && !export.attachments.isEmpty()) savedFields.addAttachmentRules(key, export);
		if (variantsOverride == null && export.text != null) savedFields.addTextRule(key, export);
		if (variantsOverride == null && export.pixels != null && !export.pixelSurfaces.isEmpty()) savedFields.addPixelsRule(key, export);
		files.put("assets/" + id.namespace() + "/blockstates/" + id.value() + ".json", GSON.toJson(blockState));
		for (int i = 0; i < export.models.size(); i++) {
			files.put("assets/" + NAMESPACE + "/models/extracted/" + id.namespace() + "/" + id.value() + "/" + i + ".json",
					export.models.get(i));
		}
		modelCount += export.models.size();

		export.writeColors(key, blockColors);
		JsonObject props = new JsonObject();
		blockModels.addOcclusion(props, block);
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
	static NamespaceID exportId(Block<?> block, boolean retro) {
		NamespaceID id = block.namespaceId();
		return retro ? new NamespaceID(id.namespace(), id.value() + RETRO_SUFFIX) : id;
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
		info.addProperty("textures", blockModels.usedIcons.size());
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
		savedFields.writeRules(texts, itemLooks.models);
		long renderMillis = System.currentTimeMillis() - startTime;
		StringBuilder phases = new StringBuilder();
		long busy = 0;
		for (int i = 0; i < PHASES.length; i++) {
			busy += phaseNanos[i];
			phases.append(i == 0 ? "" : ", ").append(PHASES[i]).append(' ').append(phaseNanos[i] / 1_000_000).append(" ms");
		}
		String timing = String.format("export work %d ms over %d frames (%s)", busy / 1_000_000, steps, phases);
		StringBuilder slowest = new StringBuilder();
		blockNanos.entrySet().stream()
				.filter(e -> e.getValue()[0] >= 1_000_000_000L)
				.sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
				.limit(15)
				.forEach(e -> slowest.append(slowest.length() == 0 ? "" : ", ").append(e.getKey()).append(' ')
						.append(e.getValue()[0] / 1_000_000).append(" ms (longest step ").append(e.getValue()[1] / 1_000_000).append(" ms)"));
		if (slowest.length() > 0) BlueMapClient.LOGGER.info("BlueMap for BTA: slowest blocks: {}", slowest);
		if (!undrawableMetas.isEmpty())
			BlueMapClient.LOGGER.info("BlueMap for BTA: meta values the block's model can't draw (not used in the game; drawn like meta 0): {}", undrawableMetas);
		int exported = exportedKeys.size();

		Thread writer = new Thread(() -> {
			try {
				Files.createDirectories(dataFolder);
				Path tmp = dataFolder.resolve(PACK_PREFIX + "writing" + PACK_SUFFIX + ".tmp");
				Map<String, byte[]> digests = new TreeMap<>(); // entry name -> SHA-256 of its bytes (not the info file)
				try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp))) {
					for (Map.Entry<String, String> file : texts.entrySet()) {
						byte[] bytes = file.getValue().getBytes(StandardCharsets.UTF_8);
						putBytes(out, file.getKey(), bytes);
						if (!file.getKey().equals(INFO_FILE)) digests.put(file.getKey(), sha256(canonical(file.getKey(), bytes)));
					}
					for (Map.Entry<String, BufferedImage> image : images.entrySet()) {
						byte[] bytes = png(image.getValue());
						putBytes(out, image.getKey(), bytes);
						digests.put(image.getKey(), sha256(bytes));
					}
				}
				Path zip = dataFolder.resolve(PACK_PREFIX + contentHash(digests).substring(0, HASH_LENGTH) + PACK_SUFFIX);
				boolean same = Files.exists(zip);
				// an identical pack is replaced too: its info file then names this client's fingerprint, so the next
				// start finds it up to date
				Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
				this.zip = zip;
				if (same) BlueMapClient.LOGGER.info("BlueMap for BTA: the export came out the same as {}: the server " +
						"keeps using it without redrawing", zip.getFileName());
				BlueMapClient.LOGGER.info("BlueMap for BTA: exported {} blocks ({} models, {} textures, {} skipped, {} warnings) to {} ({} ms rendering, {} ms total)",
						exported, modelCount, blockModels.usedIcons.size(), skipped.size(), warnings.size(), zip,
						renderMillis, System.currentTimeMillis() - startTime);
				BlueMapClient.LOGGER.info("BlueMap for BTA: {}", timing);
				for (String warning : warnings) BlueMapClient.LOGGER.warn("BlueMap for BTA export: {}", warning);
				olderPacks = logOlderPacks(zip);
			} catch (Throwable t) {
				failed = true;
				BlueMapClient.LOGGER.error("BlueMap for BTA: writing the resource pack failed", t);
			} finally {
				written = true;
				abandon();
			}
		}, "BlueMap-BTA-PackWriter");
		writer.setDaemon(false);
		writer.start();
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Blocks


	final class BlockExport {
		final BlockColor blockColor;
		/** The id the export is written under (see {@link #exportId}), and whether it's the retro look. */
		final NamespaceID id;
		final boolean retro;
		final Map<String, Integer> modelIndex = new HashMap<>();
		/** Model index by exact render (see {@link BlockModels#renderKey}), to skip rebuilding identical meta values. */
		final Map<String, Integer> modelIndexByRender = new HashMap<>();
		/** Tile entity looks by recording (see {@link BlockEntityLooks#recordingHash}), and their look keys. */
		final Map<Long, JsonArray> blockEntityLookByRecording = new HashMap<>();
		final Map<JsonArray, String> blockEntityLookKeys = new IdentityHashMap<>();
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
		List<SavedFields.Field> fields = List.of();
		/** Per field: true if its values only add to the look (parts), false if they change it (whole models). */
		boolean[] additive;
		/** By base model (the default look's index): model index per combination of the changing fields' values. */
		final Map<Integer, Map<Map<String, String>, Integer>> fieldModels = new HashMap<>();
		/** Models attached by saved data (a statue's held item), and their transforms by base model and properties. */
		List<HeldItemLooks.Attachment> attachments = List.of();
		final Map<Integer, Map<Map<String, String>, double[]>> attachmentTransforms = new HashMap<>();
		/** Saved text drawn on the block (layer 3), its line maps by base model, and its colours by colour index. */
		TextLooks.TextDeclaration text;
		final Map<Integer, double[][]> textLines = new HashMap<>();
		final String[] textColors = new String[16], glowColors = new String[16];
		/** A pixel image drawn from saved data (flag pattern), and its surfaces by model index, then switch value. */
		FlagLooks.PixelsDeclaration pixels;
		final Map<Integer, JsonObject> pixelSurfaces = new HashMap<>();
		/** Queued saved-field recordings, one per export step. */
		final Deque<Runnable> fieldWork = new ArrayDeque<>();
		/** Field values ({@code property=value}) whose recording failed: left out, so the map shows the default. */
		final Set<String> failedValues = new HashSet<>();
		/** By base model: parts added for an additive field's value, per combination of the changing fields. */
		final Map<Integer, List<SavedFieldExport.FieldPart>> fieldParts = new HashMap<>();
		/** By base model: values of an additive field that also change the block's own look (see SavedFieldExport). */
		final Map<Integer, List<SavedFieldExport.BodySwap>> bodySwaps = new HashMap<>();

		/** Same model and same rotation: same look (for the neighbour table's meta classes). */
		int[] lookClassByMeta() {
			int[] classes = new int[META_VALUES];
			for (int m = 0; m < META_VALUES; m++) classes[m] = modelIndexByMeta[m] * 1024 + Math.round(yRotationByMeta[m] * 2);
			return classes;
		}

		BlockExport(BlockColor blockColor, NamespaceID id, boolean retro) {
			this.blockColor = blockColor;
			this.id = id;
			this.retro = retro;
		}

		void writeColors(String key, JsonObject blockColors) {
			String function = blockModels.colorFunction(blockColor);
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
				blockColors.addProperty(key, BlockModels.hex(first));
				return;
			}
			for (int meta = 0; meta < META_VALUES; meta++) {
				if (tintByMeta[meta] >= 0) blockColors.addProperty(key + "[meta=" + meta + "]", BlockModels.hex(tintByMeta[meta]));
			}
		}
	}


	private void exportMeta(BlockExport export, Block<?> block, BlockModel<?> model, int meta) {
		List<Face> faces = blockModels.render(block, model, meta, POSITIONS[0], false);
		int[] tints = new int[faces.size()];
		for (int i = 0; i < tints.length; i++) tints[i] = blockModels.faceTint(faces.get(i), export.blockColor, model, meta);

		// Most meta values of a block look the same: if this one renders exactly like an earlier one (faces, which
		// of them are tinted, particle texture, shading), reuse its model instead of building it again
		IconCoordinate particle = blockModels.particleTexture(model, meta, faces);
		boolean ao = blockModels.receivesAmbientOcclusion(block, model, meta);
		JsonArray blockEntityQuads = null;
		if (export.hasBlockEntity) {
			try {
				// meta values often record exactly the same (a multiblock preview of tens of thousands of faces looks
				// the same for every meta with the same facing): convert each distinct recording once
				List<BlockEntityRecorder.Quad> recorded = blockEntityLooks.record(block, meta, null);
				long hash = BlockEntityLooks.recordingHash(recorded);
				blockEntityQuads = export.blockEntityLookByRecording.get(hash);
				if (blockEntityQuads == null) {
					blockEntityQuads = blockEntityLooks.toModelQuads(block.namespaceId().toString(), recorded);
					export.blockEntityLookByRecording.put(hash, blockEntityQuads);
				}
			} catch (Throwable t) {
				export.hasBlockEntity = false;
				warnings.add(block.namespaceId() + ": recording its tile entity failed: " + t);
			}
		}
		String renderKey = BlockModels.renderKey(faces, tints, particle, ao) + (blockEntityQuads == null ? ""
				: "|te" + export.blockEntityLookKeys.computeIfAbsent(blockEntityQuads, BlockEntityLooks::lookKey));
		Integer known = export.modelIndexByRender.get(renderKey);
		if (known != null) {
			export.modelIndexByMeta[meta] = known;
			export.yRotationByMeta[meta] = export.yRotationByRender.getOrDefault(renderKey, 0f);
			export.tintByMeta[meta] = blockModels.recordedTint(block, meta, blockModels.blockTints(faces, tints, export.blockColor));
			return;
		}

		// BTA shifts some plants by a position-dependent offset. If the other positions give the same faces
		// shifted by the expected amounts, remove the offset and let BlueMap apply its own random offset.
		double[] offset = blockModels.positionOffset(block, model, meta, faces);
		if (offset != null) {
			faces = BlockModels.translate(faces, -offset[0], -offset[1], -offset[2]);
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

		int index = blockModels.modelIndex(export, block, model, meta, faces, true, tints, blockEntityQuads);
		export.modelIndexByMeta[meta] = index;
		if (faces.isEmpty() && blockEntityQuads != null && !blockEntityQuads.isEmpty())
			export.blockEntityLooks.add(Map.entry(blockEntityQuads, index));
		if (export.text != null && blockEntityQuads != null && !export.textLines.containsKey(index)) savedFields.queueTextLines(export, block, meta, index);
		// the pattern's surfaces for each look (a flag on a wall hangs differently from one on a pole)
		if (export.pixels != null && blockEntityQuads != null && !export.pixelSurfaces.containsKey(index)) {
			JsonObject surfaces = new JsonObject();
			export.pixelSurfaces.put(index, surfaces);
			for (boolean on : new boolean[] {true, false}) {
				export.fieldWork.add(() -> {
					com.mojang.nbt.tags.CompoundTag tag = new com.mojang.nbt.tags.CompoundTag();
					tag.putBoolean(export.pixels.switchKey(), on);
					surfaces.add(on ? "1" : "0", flagLooks.pixelSurfaces(block, meta, tag));
				});
			}
		}
		if (!export.fields.isEmpty() && blockEntityQuads != null && !export.fieldModels.containsKey(index)) {
			try {
				savedFields.recordFields(export, block, model, meta, faces, tints, index, blockEntityQuads);
			} catch (Throwable t) {
				warnings.add(block.namespaceId() + ": recording saved fields failed: " + t);
				BlueMapClient.LOGGER.warn("BlueMap for BTA: recording the saved fields of {} failed", block.namespaceId(), t);
				export.fields = List.of();
			}
		}
		export.modelIndexByRender.put(renderKey, index);
	}


	/** The copy steps (each small): every used texture and tint overlay, then the colour maps. */
	private Deque<Runnable> copyWork() {
		Deque<Runnable> work = new ArrayDeque<>();
		blockModels.addTextureWork(work);
		blockModels.addColormapWork(work);
		copyWorkTotal = work.size();
		return work;
	}

	/**
	 * Fluids go to BlueMap's liquid renderer, which shapes the surface from the neighbouring fluid levels (BTA keeps
	 * the level in the metadata) and hides faces between blocks of the same fluid. The textures are the ones BTA
	 * draws on the top (still) and sides (flowing) of a lone source block.
	 */
	private void exportFluid(Block<?> block, BlockModel<?> model) {
		List<Face> faces = blockModels.render(block, model, 0, POSITIONS[0], false);
		IconCoordinate still = null, flow = null;
		int tint = -1;
		BlockColor blockColor = colors.getDispatch(block);
		for (Face face : faces) {
			if (face.side() == Side.posY && still == null) still = face.icon();
			if (face.side() == Side.posX && flow == null) flow = face.icon();
			if (tint < 0) tint = blockModels.faceTint(face, blockColor, model, 0);
		}
		if (still == null) still = flow;
		if (flow == null) flow = still;
		if (still == null) throw new IllegalStateException("fluid draws no faces");
		blockModels.usedIcons.add(still);
		blockModels.usedIcons.add(flow);

		NamespaceID id = block.namespaceId();
		String modelPath = NAMESPACE + ":extracted/" + id.namespace() + "/" + id.value() + "/fluid";
		JsonObject textures = new JsonObject();
		boolean opaquePass = model.renderLayer() == 0;
		textures.addProperty("particle", blockModels.texturePath(still, opaquePass));
		textures.addProperty("still", blockModels.texturePath(still, opaquePass));
		textures.addProperty("flow", blockModels.texturePath(flow, opaquePass));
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
		String function = blockModels.colorFunction(blockColor);
		if (tint >= 0) blockColors.addProperty(key, function != null ? function : BlockModels.hex(tint));
		JsonObject props = new JsonObject();
		props.addProperty("fluid", fluidGroup(block));
		blockModels.addOcclusion(props, block);
		blockProperties.add(key, props);
	}

	/** Blocks of one fluid (still and flowing water) share a material; the group is named after its first block. */
	private final Map<Object, String> fluidGroups = new HashMap<>();
	private String fluidGroup(Block<?> block) {
		return fluidGroups.computeIfAbsent(block.getMaterial(), material -> block.namespaceId().toString());
	}


	// ---------------------------------------------------------------------------------------------------------------
	// Cache and output

	private static void putBytes(ZipOutputStream out, String name, byte[] bytes) throws IOException {
		out.putNextEntry(new ZipEntry(name));
		out.write(bytes);
		out.closeEntry();
	}

	private static byte[] png(BufferedImage image) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		ImageIO.write(image, "png", bytes);
		return bytes.toByteArray();
	}

	private static byte[] sha256(byte[] bytes) {
		try {
			return java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * A model's bytes for the content hash with its faces in a fixed order and each face starting at its smallest
	 * vertex: BTA's renderers emit the same faces in varying order and starting corner from one run to the next,
	 * which doesn't change what the map shows. Other files are hashed as they are.
	 */
	static byte[] canonical(String name, byte[] bytes) {
		if (!name.contains("/models/") || !name.endsWith(".json")) return bytes;
		try {
			JsonObject model = GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
			if (model == null || !model.has("quads") || !model.get("quads").isJsonArray()) return bytes;
			List<String> quads = new ArrayList<>();
			for (com.google.gson.JsonElement element : model.getAsJsonArray("quads")) {
				if (element.isJsonObject() && element.getAsJsonObject().has("vertices")) {
					JsonObject quad = element.getAsJsonObject().deepCopy();
					JsonArray vertices = quad.getAsJsonArray("vertices");
					List<String> corners = new ArrayList<>();
					for (com.google.gson.JsonElement v : vertices) corners.add(v.toString());
					int first = corners.indexOf(Collections.min(corners));
					JsonArray rotated = new JsonArray();
					for (int i = 0; i < corners.size(); i++) rotated.add(vertices.get((first + i) % corners.size()));
					quad.add("vertices", rotated);
					quads.add(quad.toString());
				} else {
					quads.add(element.toString());
				}
			}
			Collections.sort(quads);
			model.remove("quads");
			return (model + "\n" + String.join("\n", quads)).getBytes(StandardCharsets.UTF_8);
		} catch (RuntimeException e) {
			return bytes;
		}
	}

	/** One hash over the entries' names and hashes, in name order. */
	static String contentHash(Map<String, byte[]> digests) {
		try {
			java.security.MessageDigest all = java.security.MessageDigest.getInstance("SHA-256");
			for (Map.Entry<String, byte[]> e : new TreeMap<>(digests).entrySet()) {
				all.update(e.getKey().getBytes(StandardCharsets.UTF_8));
				all.update((byte) 0);
				all.update(e.getValue());
			}
			return java.util.HexFormat.of().formatHex(all.digest());
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}


}
