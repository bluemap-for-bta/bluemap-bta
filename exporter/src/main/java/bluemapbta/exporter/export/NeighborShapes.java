package bluemapbta.exporter.export;

import bluemapbta.exporter.ExporterMod;
import com.google.gson.JsonObject;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.BlockModelConduit;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.world.pos.TilePos;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Blocks whose look depends on their neighbors (fences, redstone wire, snowy grass, connected glass, ...). BTA keeps
 * no connection state in the world: its models ask the world about the neighbors while drawing. So, generically:
 * <ol>
 * <li>Find the neighbor positions a block's model reads. Reads made to light the block or to hide faces against
 * a neighbor don't count: BlueMap does both itself.</li>
 * <li>At each of those positions, try every block state and sort them into groups by the picture they produce
 * (faces on the block's side towards that neighbor are ignored: whether they're hidden is BlueMap's culling).
 * The group of an empty position is group 0. Positions where everything looks the same are dropped.</li>
 * <li>Render every combination of groups; the table in {@code btaNeighbors.json} gives the model of each, and
 * lets the map renderer find the groups of the real neighbors. Large tables are then compacted exactly
 * ({@link NeighborTable#factor}).</li>
 * </ol>
 * BTA's own redstone wire, which is in every pack, takes a shortcut instead of rendering its 1.7 million combinations:
 * see {@link NeighborDependentBlock#wireSides}. Mod blocks always get every combination rendered, as nothing can be assumed about them.
 * Runs after all blocks are exported (the candidates' looks must be known), in small steps on the main thread.
 */
final class NeighborShapes {

	/** Lighting, ambient occlusion and face hiding: BTA reads the neighbors for these, BlueMap does them itself. */
	private static final Set<String> IGNORED_METHODS = Set.of(
			"shouldSideBeRendered", "cullSide", "getBlockBrightness", "getBrightness", "getLightIndex",
			"getAmbientOcclusionStrength", "getLightBrightness");
	private static final int[] AT = PackExporter.POSITIONS[0];
	private static final int UNRENDERED_METAS = 16;

	record Candidate(Block<?> block, int meta) {}

	final PackExporter exporter;
	/** Most neighbor combinations rendered for one block (redstone wire: about 1.7 million). */
	static final long MAX_COMBINATIONS = 4_000_000;
	/** Per block: model class (alone, by model index) per meta; null if BTA draws it elsewhere (fluids, tile entities). */
	private final Map<Block<?>, int[]> metaClasses = new HashMap<>();
	private final List<NeighborDependentBlock> dependents = new ArrayList<>();
	private final JsonObject table = new JsonObject();
	/** One meta value per distinct look of each block (see {@link #buildCandidates}); null until the second pass starts. */
	List<Candidate> candidates;
	/** Per block (except air): the candidate index each meta value is represented by (see {@link #buildCandidates}). */
	final Map<Block<?>, int[]> candidateByMeta = new LinkedHashMap<>();
	private int current;
	private long startNanos;
	private int variantCount;

	NeighborShapes(PackExporter exporter) {
		this.exporter = exporter;
	}

	void recordMetaClasses(Block<?> block, int[] modelIndexByMeta) {
		metaClasses.put(block, modelIndexByMeta == null ? null : modelIndexByMeta.clone());
	}

	/** The neighbor table for {@code btaNeighbors.json}. */
	JsonObject table() {
		return table;
	}

	/**
	 * Checks whether the block's look depends on its neighbors; if so, it is kept for the second pass (which writes
	 * its blockstate) and true is returned.
	 */
	boolean addIfDependent(Block<?> block, BlockModel<?> model, BlockExport export) {
		if (isBtaNeighborIndependent(block, model)) return false;
		int[] reps = representativeMetas(export.modelIndexByMeta);
		Set<List<Integer>> positions = new TreeSet<>(Comparator.comparing(Object::toString));
		FakeWorld world = exporter.blockFaceExporter.world;
		world.readListener = pos -> {
			int dx = pos.x() - AT[0], dy = pos.y() - AT[1], dz = pos.z() - AT[2];
			if (dx == 0 && dy == 0 && dz == 0) return;
			boolean ignored = StackWalker.getInstance().walk(frames -> frames.anyMatch(f ->
					f.getClassName().endsWith("LightingCache") || IGNORED_METHODS.contains(f.getMethodName())));
			if (!ignored) positions.add(List.of(dx, dy, dz));
		};
		try {
			for (int meta : reps) {
				world.clear();
				world.set(AT[0], AT[1], AT[2], block, meta);
				exporter.blockFaceExporter.tess.reset();
				try {
					BlockFaceExporter.drawModel(model, exporter.blockFaceExporter.tess, world, new TilePos(AT[0], AT[1], AT[2]));
				} catch (Throwable ignored) {}
			}
		} finally {
			world.readListener = null;
		}
		if (positions.isEmpty()) return false;
		dependents.add(new NeighborDependentBlock(this, block, model, export, new ArrayList<>(positions), reps));
		return true;
	}

	/**
	 * BTA's own blocks whose model reads neighbors but whose look never depends on them, so the (slow) search is
	 * skipped: the ruby glass conduit picks its model from its meta alone ({@code BlockModelConduit.resolveState}); its
	 * reads come from the shared static-model drawing. It has 254 looks, so the search took about a minute of export
	 * work to find no position that matters (BTA 8.0.1). Exact BTA classes only: mod blocks always get the search.
	 */
	private static boolean isBtaNeighborIndependent(Block<?> block, BlockModel<?> model) {
		return model.getClass() == BlockModelConduit.class
				&& "minecraft".equals(block.namespaceId().namespace());
	}

	/** Adds a block's rule to the table, counting its variants for the log. */
	void addTableEntry(String blockId, JsonObject entry, int variants) {
		table.add(blockId, entry);
		variantCount += variants;
	}

	/** How far the second pass is (0-1), for the progress display. */
	double progress() {
		if (dependents.isEmpty() || current >= dependents.size()) return 1;
		return (current + dependents.get(current).progress()) / dependents.size();
	}

	/** Does one small unit of the second pass; false once everything is done. */
	boolean step() {
		if (current >= dependents.size()) return false;
		if (candidates == null) {
			startNanos = System.nanoTime();
			candidates = buildCandidates();
		}
		NeighborDependentBlock dependent = dependents.get(current);
		long start = System.nanoTime();
		boolean done;
		ExportSettings.retroWorld = dependent.export.retro; // a block's retro look (see PackExporter's retro pass)
		try {
			done = dependent.step();
		} finally {
			ExportSettings.retroWorld = false;
		}
		dependent.nanos += System.nanoTime() - start;
		if (done) current++;
		return true;
	}

	/** Logs what the second pass did (once, at the end of the export: the retro pass adds blocks to it). */
	void logSummary() {
		if (dependents.isEmpty()) return;
		String slowest = dependents.stream().sorted(Comparator.comparingLong((NeighborDependentBlock d) -> -d.nanos)).limit(5)
				.map(d -> d.export.id + " " + d.nanos / 1_000_000 + " ms").collect(Collectors.joining(", "));
		ExporterMod.LOGGER.info("BlueMap for BTA: {} blocks depend on their neighbors ({} variants, {} ms; most work: {})",
				dependents.size(), variantCount, (System.nanoTime() - startNanos) / 1_000_000, slowest);
	}

	/** One meta value per distinct look of each block; blocks BTA draws elsewhere: their first 16 meta values. */
	private List<Candidate> buildCandidates() {
		List<Candidate> list = new ArrayList<>();
		for (Block<?> block : exporter.blocks) {
			if (block == Blocks.AIR) continue;
			int[] classes = metaClasses.get(block);
			int[] byMeta = new int[PackExporter.META_VALUES];
			if (classes == null) {
				int first = list.size();
				for (int meta = 0; meta < UNRENDERED_METAS; meta++) list.add(new Candidate(block, meta));
				// meta values past those tried count as meta 0
				for (int meta = 0; meta < byMeta.length; meta++) byMeta[meta] = first + (meta < UNRENDERED_METAS ? meta : 0);
			} else {
				Map<Integer, Integer> candidateOfClass = new HashMap<>();
				for (int meta : representativeMetas(classes)) {
					candidateOfClass.put(classes[meta], list.size());
					list.add(new Candidate(block, meta));
				}
				for (int meta = 0; meta < byMeta.length; meta++) byMeta[meta] = candidateOfClass.get(classes[meta]);
			}
			candidateByMeta.put(block, byMeta);
		}
		return list;
	}

	/** The first meta value of each distinct class. */
	private static int[] representativeMetas(int[] classes) {
		Map<Integer, Integer> first = new LinkedHashMap<>();
		for (int meta = 0; meta < classes.length; meta++) first.putIfAbsent(classes[meta], meta);
		return first.values().stream().mapToInt(Integer::intValue).toArray();
	}

}
