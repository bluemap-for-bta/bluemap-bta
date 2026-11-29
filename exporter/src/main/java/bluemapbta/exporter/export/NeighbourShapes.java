package bluemapbta.exporter.export;

import bluemapbta.exporter.BlueMapClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.generic.BlockModelGenericFenceThin;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.world.pos.TilePos;

import java.util.*;

/**
 * Blocks whose look depends on their neighbours (fences, redstone wire, snowy grass, connected glass, ...). BTA keeps
 * no connection state in the world: its models ask the world about the neighbours while drawing. So, generically:
 * <ol>
 * <li>Find the neighbour positions a block's model reads. Reads made to light the block or to hide faces against
 * a neighbour don't count: BlueMap does both itself.</li>
 * <li>At each of those positions, try every block state and sort them into groups by the picture they produce
 * (faces on the block's side towards that neighbour are ignored: whether they're hidden is BlueMap's culling).
 * The group of an empty position is group 0. Positions where everything looks the same are dropped.</li>
 * <li>Render every combination of groups; the table in {@code btaNeighbours.json} gives the model of each, and
 * lets the map renderer find the groups of the real neighbours. Large tables are then compacted exactly
 * ({@link NeighbourTable#factor}).</li>
 * </ol>
 * BTA's own redstone wire, which is in every pack, takes a shortcut instead of rendering its 1.7 million combinations:
 * see {@link Dependent#wireSides}. Mod blocks always get every combination rendered, as nothing can be assumed about them.
 * Runs after all blocks are exported (the candidates' looks must be known), in small steps on the main thread.
 */
final class NeighbourShapes {

	/** Lighting, ambient occlusion and face hiding: BTA reads the neighbours for these, BlueMap does them itself. */
	private static final Set<String> IGNORED_METHODS = Set.of(
			"shouldSideBeRendered", "cullSide", "getBlockBrightness", "getBrightness", "getLightIndex",
			"getAmbientOcclusionStrength", "getLightBrightness");
	private static final int[] AT = PackExporter.POSITIONS[0];
	private static final int UNRENDERED_METAS = 16;

	private record Candidate(Block<?> block, int meta) {}

	private final PackExporter exporter;
	/** Most neighbour combinations rendered for one block (redstone wire: about 1.7 million). */
	static final long MAX_COMBINATIONS = 4_000_000;
	/** Per block: model class (alone, by model index) per meta; null if BTA draws it elsewhere (fluids, tile entities). */
	private final Map<Block<?>, int[]> metaClasses = new HashMap<>();
	private final List<Dependent> dependents = new ArrayList<>();
	private final JsonObject table = new JsonObject();
	private List<Candidate> candidates;
	/** Per block (except air): the candidate index each meta value is represented by (see {@link #buildCandidates}). */
	private final Map<Block<?>, int[]> candidateByMeta = new LinkedHashMap<>();
	private int current;
	private long startNanos;
	private int variantCount;

	NeighbourShapes(PackExporter exporter) {
		this.exporter = exporter;
	}

	void recordMetaClasses(Block<?> block, int[] modelIndexByMeta) {
		metaClasses.put(block, modelIndexByMeta == null ? null : modelIndexByMeta.clone());
	}

	/** The neighbour table for {@code btaNeighbours.json}. */
	JsonObject table() {
		return table;
	}

	/**
	 * Checks whether the block's look depends on its neighbours; if so, it is kept for the second pass (which writes
	 * its blockstate) and true is returned.
	 */
	boolean addIfDependent(Block<?> block, BlockModel<?> model, PackExporter.BlockExport export) {
		if (isBtaNeighbourIndependent(block, model)) return false;
		int[] reps = representativeMetas(export.modelIndexByMeta);
		Set<List<Integer>> positions = new TreeSet<>(Comparator.comparing(Object::toString));
		FakeWorld world = exporter.blockModels.world;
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
				exporter.blockModels.tess.reset();
				try {
					BlockModels.render(model, exporter.blockModels.tess, world, new TilePos(AT[0], AT[1], AT[2]));
				} catch (Throwable ignored) {}
			}
		} finally {
			world.readListener = null;
		}
		if (positions.isEmpty()) return false;
		dependents.add(new Dependent(block, model, export, new ArrayList<>(positions), reps));
		return true;
	}

	/**
	 * BTA's own blocks whose model reads neighbours but whose look never depends on them, so the (slow) search is
	 * skipped: the ruby glass conduit picks its model from its meta alone ({@code BlockModelConduit.resolveState}); its
	 * reads come from the shared static-model drawing. It has 254 looks, so the search took about a minute of export
	 * work to find no position that matters (BTA 8.0.1). Exact BTA classes only: mod blocks always get the search.
	 */
	private static boolean isBtaNeighbourIndependent(Block<?> block, BlockModel<?> model) {
		return model.getClass() == net.minecraft.client.render.block.model.BlockModelConduit.class
				&& "minecraft".equals(block.namespaceId().namespace());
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
		Dependent dependent = dependents.get(current);
		long start = System.nanoTime();
		boolean done;
		ExportLook.retro = dependent.export.retro; // a block's retro look (see PackExporter's retro pass)
		try {
			done = dependent.step();
		} finally {
			ExportLook.retro = false;
		}
		dependent.nanos += System.nanoTime() - start;
		if (done) {
			current++;
			if (current == dependents.size()) {
				String slowest = dependents.stream().sorted(Comparator.comparingLong((Dependent d) -> -d.nanos)).limit(5)
						.map(d -> d.export.id + " " + d.nanos / 1_000_000 + " ms").collect(java.util.stream.Collectors.joining(", "));
				BlueMapClient.LOGGER.info("BlueMap for BTA: {} blocks depend on their neighbours ({} variants, {} ms; most work: {})",
						dependents.size(), variantCount, (System.nanoTime() - startNanos) / 1_000_000, slowest);
			}
		}
		return true;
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

	private final class Dependent {
		final Block<?> block;
		final BlockModel<?> model;
		final PackExporter.BlockExport export;
		final List<List<Integer>> positions;
		final int[] reps;
		final boolean btaWire;
		long nanos; // work time, for the log

		// grouping
		int position, candidate = -1;
		final List<int[]> groupOf = new ArrayList<>();             // per position: group per candidate
		final List<List<Candidate>> groupReps = new ArrayList<>(); // per position: representative per group
		Map<Long, Integer> signatures;

		// combinations
		List<Integer> kept;
		int[] groupCounts;
		int combination, rep, combinations;
		int[] modelTable; // model index per (rep, combination): rep * combinations + combination
		// BTA's wire: rendered combinations by (rep << 32 | combination), and those the refinement still needs
		Map<Long, Integer> rendered;
		Set<Long> missing;
		java.util.concurrent.CompletableFuture<NeighbourTable.Factored> factoring;
		NeighbourTable.Factored factored;

		Dependent(Block<?> block, BlockModel<?> model, PackExporter.BlockExport export, List<List<Integer>> positions, int[] reps) {
			this.block = block;
			this.model = model;
			this.export = export;
			this.positions = positions;
			this.reps = reps;
			this.btaWire = block == Blocks.WIRE_REDSTONE;
		}

		/** Roughly how far this block is (0-1): grouping takes nearly all the time. */
		double progress() {
			if (candidates == null || position >= positions.size()) return 1;
			return (position + Math.max(candidate, 0) / (double) candidates.size()) / positions.size();
		}

		/** One unit of work; true when the block is done. */
		boolean step() {
			if (position < positions.size()) {
				stepGrouping();
				return false;
			}
			if (kept == null) {
				keepPositionsThatMatter();
				if (kept.isEmpty()) {
					exporter.finishBlock(block, export, null); // only lighting or culling after all
					return true;
				}
				if (model instanceof BlockModelGenericFenceThin<?> && finishThinFence()) return true;
				if (btaWire && wireSides() != null) {
					rendered = new HashMap<>();
					missing = new LinkedHashSet<>();
				} else if ((long) combinations * reps.length > MAX_COMBINATIONS) {
					// each combination is rendered once: past the limit the export would take very long, so the block
					// is drawn alone (without its neighbours' influence) on the map
					String warning = block.namespaceId() + ": " + ((long) combinations * reps.length) + " neighbour combinations"
							+ " (over " + MAX_COMBINATIONS + "); drawn without its connections";
					if (!exporter.warnings.contains(warning)) exporter.warnings.add(warning);
					exporter.finishBlock(block, export, null);
					return true;
				}
			}
			if (rendered != null) return stepWire();
			if (rep < reps.length) {
				stepCombination();
				return false;
			}
			if (factoring == null) {
				// pure computation on the finished table, off the main thread (redstone-wire-sized tables take seconds)
				int[] table = modelTable, counts = groupCounts;
				int count = reps.length;
				factoring = java.util.concurrent.CompletableFuture.supplyAsync(() -> NeighbourTable.factor(table, count, counts));
				return false;
			}
			if (!factoring.isDone()) return false;
			try {
				factored = factoring.join();
			} catch (RuntimeException e) {
				factored = null; // the plain table still works
			}
			finish();
			return true;
		}

		/**
		 * BTA's redstone wire depends on its neighbours side by side: per side (below, level and above it) it is only
		 * not connected, flat or climbing, so the model is a function of those four states (and its power). The
		 * classes are found by {@link NeighbourTable#refine} from about 1,700 renders per power level instead of
		 * 104,976; checked against the fully rendered table of BTA 8.0.1 (all 1.7 million combinations match). The
		 * grouping still renders every power level: an unpowered wire reacts to powered and unpowered neighbours
		 * differently from a powered one.
		 * The clusters (indices into {@code kept}) by side, or null if the positions aren't the expected ones (then
		 * every combination is rendered).
		 */
		private int[][] wireSides() {
			Map<List<Integer>, List<Integer>> sides = new LinkedHashMap<>();
			for (int k = 0; k < kept.size(); k++) {
				List<Integer> p = positions.get(kept.get(k));
				if (Math.abs(p.get(0)) + Math.abs(p.get(2)) != 1 || Math.abs(p.get(1)) > 1) return null;
				sides.computeIfAbsent(List.of(p.get(0), p.get(2)), x -> new ArrayList<>()).add(k);
			}
			if (sides.size() != 4) return null;
			return sides.values().stream().map(l -> l.stream().mapToInt(Integer::intValue).toArray()).toArray(int[][]::new);
		}

		/** One step of the wire's shortcut: render one combination the refinement asked for, or run it again. */
		private boolean stepWire() {
			if (!missing.isEmpty()) {
				Iterator<Long> it = missing.iterator();
				long key = it.next();
				it.remove();
				rendered.put(key, renderCombination((int) (key >>> 32), (int) key));
				return false;
			}
			NeighbourTable.Factored result = NeighbourTable.refine(reps.length, groupCounts, wireSides(),
					(r, c) -> rendered.getOrDefault((long) r << 32 | c, -1), missing);
			if (result == null) return false;
			factored = result;
			finish();
			return true;
		}

		// the signature being built: one representative meta per step, so a block with many looks (e.g. conduit, 44)
		// doesn't render them all in one go
		long partial = 17;
		int partRep;
		boolean partFailed;

		private void stepGrouping() {
			List<Integer> p = positions.get(position);
			if (candidate < 0 && partRep == 0) {
				signatures = new HashMap<>();
				groupOf.add(new int[candidates.size()]);
				groupReps.add(new ArrayList<>(Collections.singletonList(null)));
			}
			Candidate c = candidate < 0 ? null : candidates.get(candidate);
			long hash = renderHash(p, c, reps[partRep]);
			if (hash == FAILED) partFailed = true;
			else partial = mix(partial, hash);
			if (++partRep < reps.length) return;

			long signature = partFailed ? FAILED : partial == FAILED ? FAILED + 1 : partial;
			partial = 17;
			partRep = 0;
			partFailed = false;
			if (c == null) {
				signatures.put(signature, 0); // empty neighbour: group 0
				candidate = 0;
				return;
			}
			Integer group = signature == FAILED ? Integer.valueOf(0) : signatures.get(signature);
			List<Candidate> reps = groupReps.get(position);
			if (group == null) {
				group = signatures.size();
				signatures.put(signature, group);
				reps.add(c);
			} else if (group > 0 && better(c, reps.get(group))) {
				reps.set(group, c);
			}
			groupOf.get(position)[candidate] = group;

			if (++candidate >= candidates.size()) {
				position++;
				candidate = -1;
			}
		}

		/**
		 * Prefer the block itself, then blocks that don't hide whole faces as a group's stand-in: when its
		 * combination is rendered, its neighbours are these stand-ins.
		 */
		private boolean better(Candidate c, Candidate current) {
			if (current.block == block) return false;
			if (c.block == block) return true;
			return current.block.isSolidRender() && !c.block.isSolidRender();
		}

		private void keepPositionsThatMatter() {
			kept = new ArrayList<>();
			for (int i = 0; i < positions.size(); i++) if (groupReps.get(i).size() > 1) kept.add(i);
			groupCounts = new int[kept.size()];
			long product = 1;
			for (int k = 0; k < kept.size(); k++) {
				groupCounts[k] = groupReps.get(kept.get(k)).size();
				product = Math.min(product * groupCounts[k], Integer.MAX_VALUE); // no overflow; the limit check catches it
			}
			combinations = (int) product;
		}

		private void stepCombination() {
			if (modelTable == null) modelTable = new int[reps.length * combinations];
			modelTable[rep * combinations + combination] = renderCombination(rep, combination);
			if (++combination >= combinations) {
				combination = 0;
				rep++;
			}
		}

		/** Renders the block at reps[rep] with the groups' stand-ins around it; its model index. */
		private int renderCombination(int rep, int combination) {
			int meta = reps[rep];
			FakeWorld world = exporter.blockModels.world;
			world.clear();
			world.set(AT[0], AT[1], AT[2], block, meta);
			int rest = combination;
			for (int k = 0; k < kept.size(); k++) {
				int group = rest % groupCounts[k];
				rest /= groupCounts[k];
				if (group == 0) continue;
				List<Integer> p = positions.get(kept.get(k));
				Candidate c = groupReps.get(kept.get(k)).get(group);
				world.set(AT[0] + p.get(0), AT[1] + p.get(1), AT[2] + p.get(2), c.block, c.meta);
			}
			List<BlockModels.Face> faces;
			try {
				faces = exporter.blockModels.renderPrepared(model, AT);
			} catch (Throwable t) {
				faces = null;
			}
			if (faces == null) return export.modelIndexByMeta[meta];
			return exporter.blockModels.modelIndex(export, block, model, meta, faces, false);
		}

		/**
		 * BTA's thin fences (panes: {@code BlockModelGenericFenceThin}) also depend on the blocks above and below,
		 * further than the positions reach: a straight piece gets a post when any pane of its vertical run isn't
		 * straight, and a side uses its "top" look unless the same block above connects that way too. So instead of
		 * every combination, the parts are written (post, and per side its top and side look) as a multipart
		 * blockstate, and the table entry is marked {@code thinFence}: the map renderer applies BTA's rule. False if
		 * the block doesn't look like one (then the usual combinations are rendered).
		 */
		private boolean finishThinFence() {
			if (kept.size() != 4) return false;
			if (Arrays.stream(export.modelIndexByMeta).anyMatch(c -> c != export.modelIndexByMeta[0])) return false;
			int[][] sides = {{0, 0, -1}, {1, 0, 0}, {0, 0, 1}, {-1, 0, 0}}; // north, east, south, west
			String[] names = {"north", "east", "south", "west"};
			Candidate[] connector = new Candidate[4];
			for (int d = 0; d < 4; d++) {
				for (int k : kept) {
					if (positions.get(k).equals(List.of(sides[d][0], sides[d][1], sides[d][2]))) connector[d] = groupReps.get(k).get(1);
				}
				if (connector[d] == null) return false;
			}
			int meta = reps[0];
			FakeWorld world = exporter.blockModels.world;
			List<List<BlockModels.Face>> renders = new ArrayList<>();
			// alone (just the post), connected on all sides (top looks), below the same, also connected (side looks)
			for (int config = 0; config < 3; config++) {
				world.clear();
				world.set(AT[0], AT[1], AT[2], block, meta);
				if (config == 2) world.set(AT[0], AT[1] + 1, AT[2], block, meta);
				for (int layer = 0; config > 0 && layer < config; layer++) {
					for (int d = 0; d < 4; d++) {
						world.set(AT[0] + sides[d][0], AT[1] + layer, AT[2] + sides[d][2], connector[d].block, connector[d].meta);
					}
				}
				try {
					renders.add(exporter.blockModels.renderPrepared(model, AT));
				} catch (Throwable t) {
					return false;
				}
			}
			List<BlockModels.Face> post = renders.get(0);
			if (post.isEmpty() || post.stream().anyMatch(f -> sideOf(f) >= 0)) return false;
			List<List<BlockModels.Face>> top = new ArrayList<>(), side = new ArrayList<>();
			for (int d = 0; d < 4; d++) {
				final int dd = d;
				top.add(renders.get(1).stream().filter(f -> sideOf(f) == dd).toList());
				side.add(renders.get(2).stream().filter(f -> sideOf(f) == dd).toList());
				if (top.get(d).isEmpty() || side.get(d).isEmpty()) return false;
			}

			String base = PackExporter.modelBase(export.id) + "/";
			JsonArray multipart = new JsonArray();
			multipart.add(part("post", "true", base + exporter.blockModels.modelIndex(export, block, model, meta, post, false)));
			for (int d = 0; d < 4; d++) {
				multipart.add(part(names[d], "top", base + exporter.blockModels.modelIndex(export, block, model, meta, top.get(d), false)));
				multipart.add(part(names[d], "side", base + exporter.blockModels.modelIndex(export, block, model, meta, side.get(d), false)));
			}
			JsonObject blockState = new JsonObject();
			blockState.add("multipart", multipart);

			JsonObject entry = new JsonObject();
			JsonArray pos = new JsonArray();
			JsonArray groups = new JsonArray();
			for (int k : kept) {
				JsonArray p = new JsonArray();
				positions.get(k).forEach(p::add);
				pos.add(p);
				groups.add(groupTable(groupOf.get(k)));
			}
			entry.add("positions", pos);
			entry.add("groups", groups);
			entry.addProperty("thinFence", true);
			if (exporter.finishBlock(block, export, null, blockState, entry.toString())) {
				table.add(export.id.toString(), entry);
				variantCount += multipart.size();
			}
			return true;
		}

		private static JsonObject part(String property, String value, String model) {
			JsonObject when = new JsonObject();
			when.addProperty(property, value);
			JsonObject apply = new JsonObject();
			apply.addProperty("model", model);
			JsonObject part = new JsonObject();
			part.add("when", when);
			part.add("apply", apply);
			return part;
		}

		/** Which side's piece a pane face belongs to (0-3: north, east, south, west), by its centre; -1 for the post. */
		private static int sideOf(BlockModels.Face face) {
			double x = 0, z = 0;
			for (double[] c : face.corners()) { x += c[0] / 4; z += c[2] / 4; }
			if (Math.abs(x - 8) <= 1.01 && Math.abs(z - 8) <= 1.01) return -1;
			if (Math.abs(x - 8) >= Math.abs(z - 8)) return x > 8 ? 1 : 3;
			return z > 8 ? 2 : 0;
		}

		private void finish() {
			// one variant per model the combinations use (m=<model index>); the rule in btaNeighbours.json maps each
			// combination to its model through a table, so the blockstate stays small however many combinations
			// there are (redstone wire: over a million)
			JsonObject variants = new JsonObject();
			int maxIndex = 0;
			int[] models = factored != null ? factored.table() : modelTable;
			for (int index : new TreeSet<>(Arrays.stream(models).boxed().toList())) {
				JsonObject variant = new JsonObject();
				variant.addProperty("model", PackExporter.modelBase(export.id) + "/" + index);
				variants.add("m=" + index, variant);
				maxIndex = Math.max(maxIndex, index);
			}
			// fallback for states the table can't resolve: the block alone
			JsonObject fallback = new JsonObject();
			fallback.addProperty("model", PackExporter.modelBase(export.id) + "/" + export.modelIndexByMeta[0]);
			variants.add("", fallback);

			JsonObject entry = new JsonObject();
			JsonArray pos = new JsonArray();
			JsonArray groups = new JsonArray();
			for (int k : kept) {
				JsonArray p = new JsonArray();
				positions.get(k).forEach(p::add);
				pos.add(p);
				groups.add(groupTable(groupOf.get(k)));
			}
			entry.add("positions", pos);
			boolean oneClass = Arrays.stream(export.modelIndexByMeta).allMatch(c -> c == export.modelIndexByMeta[0]);
			if (!oneClass) {
				JsonArray classes = new JsonArray();
				for (int c : export.modelIndexByMeta) classes.add(c);
				entry.add("metaClasses", classes);
			}
			entry.add("groups", groups);
			JsonArray tableClasses = new JsonArray();
			for (int r : reps) tableClasses.add(export.modelIndexByMeta[r]);
			entry.add("tableClasses", tableClasses);
			JsonArray counts = new JsonArray();
			for (int c : groupCounts) counts.add(c);
			entry.add("groupCounts", counts);
			if (factored != null) {
				JsonArray clusters = new JsonArray();
				for (int i = 0; i < factored.clusters().length; i++) {
					JsonObject cluster = new JsonObject();
					JsonArray at = new JsonArray();
					for (int k : factored.clusters()[i]) at.add(k);
					cluster.add("positions", at);
					cluster.addProperty("classCount", factored.classCounts()[i]);
					JsonArray byRep = new JsonArray();
					for (int[][] classOf : factored.classOf()) {
						JsonArray classes = new JsonArray();
						for (int c : classOf[i]) classes.add(c);
						byRep.add(classes);
					}
					cluster.add("classes", byRep);
					clusters.add(cluster);
				}
				entry.add("clusters", clusters);
			}
			entry.add("table", encodeTable(models, maxIndex));
			if (exporter.finishBlock(block, export, variants, null, entry.toString())) {
				table.add(export.id.toString(), entry);
				variantCount += variants.size() - 1;
			}
		}

		/** The table as base64: unsigned 16-bit little-endian values, or 32-bit ({@code "bits": 32}) for larger indices. */
		private static JsonObject encodeTable(int[] values, int max) {
			int bytes = max <= 0xFFFF ? 2 : 4;
			java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(values.length * bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
			for (int v : values) {
				if (bytes == 2) buffer.putShort((short) v);
				else buffer.putInt(v);
			}
			JsonObject out = new JsonObject();
			out.addProperty("bits", bytes * 8);
			out.addProperty("data", Base64.getEncoder().encodeToString(buffer.array()));
			return out;
		}

		/** {block: group} if all its meta values are in one group, {block: [group per meta]} otherwise; group 0 omitted. */
		private JsonObject groupTable(int[] groupByCandidate) {
			JsonObject out = new JsonObject();
			for (Map.Entry<Block<?>, int[]> entry : candidateByMeta.entrySet()) {
				Block<?> b = entry.getKey();
				int[] candidateOfMeta = entry.getValue();
				int[] byMeta = new int[PackExporter.META_VALUES];
				boolean uniform = true, any = false;
				for (int meta = 0; meta < byMeta.length; meta++) {
					byMeta[meta] = groupByCandidate[candidateOfMeta[meta]];
					if (byMeta[meta] != byMeta[0]) uniform = false;
					if (byMeta[meta] != 0) any = true;
				}
				if (!any) continue;
				String key = b.namespaceId().toString();
				if (uniform) {
					out.addProperty(key, byMeta[0]);
				} else {
					int length = byMeta.length;
					while (length > 1 && byMeta[length - 1] == 0) length--;
					JsonArray array = new JsonArray();
					for (int meta = 0; meta < length; meta++) array.add(byMeta[meta]);
					out.add(key, array);
				}
			}
			return out;
		}

		/**
		 * A fingerprint of what the block looks like at {@code meta} with candidate {@code c} (null: nothing) at
		 * {@code p}: positions and texture coordinates of its faces, in any order, except faces on its side towards
		 * {@code p}. {@link #FAILED} if rendering fails.
		 */
		private long renderHash(List<Integer> p, Candidate c, int meta) {
			FakeWorld world = exporter.blockModels.world;
			RecordingTessellator tess = exporter.blockModels.tess;
			{
				world.clear();
				world.set(AT[0], AT[1], AT[2], block, meta);
				if (c != null) world.set(AT[0] + p.get(0), AT[1] + p.get(1), AT[2] + p.get(2), c.block, c.meta);
				tess.reset();
				try {
					BlockModels.render(model, tess, world, new TilePos(AT[0], AT[1], AT[2]));
				} catch (Throwable t) {
					return FAILED;
				}
				List<RecordingTessellator.Vertex> v = tess.vertices();
				long faces = 0; // sum of face hashes: the order BTA draws faces in doesn't matter
				int count = 0;
				for (int i = 0; i + 3 < v.size(); i += 4) {
					if (onSideTowards(v.subList(i, i + 4), p)) continue;
					long h = 0x9E3779B97F4A7C15L;
					for (int j = 0; j < 4; j++) {
						RecordingTessellator.Vertex x = v.get(i + j);
						h = mix(h, Math.round((x.x() - AT[0]) * 256));
						h = mix(h, Math.round((x.y() - AT[1]) * 256));
						h = mix(h, Math.round((x.z() - AT[2]) * 256));
						h = mix(h, Math.round(x.u() * 65536));
						h = mix(h, Math.round(x.v() * 65536));
					}
					faces += h;
					count++;
				}
				long out = mix(mix(17, faces), count);
				return out == FAILED ? FAILED + 1 : out;
			}
		}
	}

	private static final long FAILED = Long.MIN_VALUE;

	private static long mix(long h, long value) {
		h ^= value + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2);
		h *= 0xBF58476D1CE4E5B9L;
		return h ^ (h >>> 31);
	}

	/** True if all four corners lie on the block's side towards a face-adjacent position. */
	private static boolean onSideTowards(List<RecordingTessellator.Vertex> quad, List<Integer> p) {
		int axis = -1, nonZero = 0;
		for (int k = 0; k < 3; k++) if (p.get(k) != 0) { axis = k; nonZero++; }
		if (nonZero != 1) return false;
		double plane = p.get(axis) > 0 ? 1 : 0;
		for (RecordingTessellator.Vertex x : quad) {
			double c = axis == 0 ? x.x() - AT[0] : axis == 1 ? x.y() - AT[1] : x.z() - AT[2];
			if (Math.abs(c - plane) > 1e-4) return false;
		}
		return true;
	}

}
