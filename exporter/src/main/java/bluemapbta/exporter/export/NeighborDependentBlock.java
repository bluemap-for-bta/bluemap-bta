package bluemapbta.exporter.export;

import bluemapbta.exporter.export.NeighborShapes.Candidate;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.generic.BlockModelGenericFenceThin;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.world.pos.TilePos;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * One block whose look depends on its neighbors, in the second pass of {@link NeighborShapes}: first the positions
 * are grouped (what each kind of neighbor there does to the picture), then every combination of groups is rendered
 * (or, for BTA's redstone wire and thin fences, a shortcut is taken), and the table entry and blockstate are written.
 * One small unit of work per {@link #step}, so a block with a million combinations doesn't hold up the game.
 */
final class NeighborDependentBlock {
	private static final int[] AT = PackExporter.POSITIONS[0];
	private static final long FAILED = Long.MIN_VALUE;

	private final NeighborShapes shapes;
	private final PackExporter exporter;
	private final Block<?> block;
	private final BlockModel<?> model;
	final BlockExport export;
	/** Neighbor positions the block's model reads, as offsets. */
	private final List<List<Integer>> positions;
	/** One meta value per distinct look of the block. */
	private final int[] reps;
	private final boolean btaWire;
	long nanos; // work time, for the log

	// grouping
	private int position, candidate = -1;
	private final List<int[]> groupOf = new ArrayList<>();                 // per position: group per candidate
	private final List<List<Candidate>> groupStandIns = new ArrayList<>(); // per position: stand-in per group
	private Map<Long, Integer> signatures;
	// the signature being built: one representative meta per step, so a block with many looks (e.g. conduit, 44)
	// doesn't render them all in one go
	private long signatureHash = 17;
	private int signatureMetaIndex;
	private boolean signatureFailed;

	// combinations
	private List<Integer> kept;
	private int[] groupCounts;
	private int combination, rep, combinations;
	private int[] modelTable; // model index per (rep, combination): rep * combinations + combination
	// BTA's wire: rendered combinations by (rep << 32 | combination), and those the refinement still needs
	private Map<Long, Integer> rendered;
	private Set<Long> missing;
	private CompletableFuture<NeighborTable.FactoredTable> factoring;
	private NeighborTable.FactoredTable factored;

	NeighborDependentBlock(NeighborShapes shapes, Block<?> block, BlockModel<?> model, BlockExport export, List<List<Integer>> positions, int[] reps) {
		this.shapes = shapes;
		this.exporter = shapes.exporter;
		this.block = block;
		this.model = model;
		this.export = export;
		this.positions = positions;
		this.reps = reps;
		this.btaWire = block == Blocks.WIRE_REDSTONE;
	}

	/** Roughly how far this block is (0-1): grouping takes nearly all the time. */
	double progress() {
		if (shapes.candidates == null || position >= positions.size()) return 1;
		return (position + Math.max(candidate, 0) / (double) shapes.candidates.size()) / positions.size();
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
			} else if ((long) combinations * reps.length > NeighborShapes.MAX_COMBINATIONS) {
				// each combination is rendered once: past the limit the export would take very long, so the block
				// is drawn alone (without its neighbors' influence) on the map
				String warning = block.namespaceId() + ": " + ((long) combinations * reps.length) + " neighbor combinations"
						+ " (over " + NeighborShapes.MAX_COMBINATIONS + "); drawn without its connections";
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
			factoring = CompletableFuture.supplyAsync(() -> NeighborTable.factor(table, count, counts));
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
	 * BTA's redstone wire depends on its neighbors side by side: per side (below, level and above it) it is only
	 * not connected, flat or climbing, so the model is a function of those four states (and its power). The
	 * classes are found by {@link NeighborTable#refine} from about 1,700 renders per power level instead of
	 * 104,976; checked against the fully rendered table of BTA 8.0.1 (all 1.7 million combinations match). The
	 * grouping still renders every power level: an unpowered wire reacts to powered and unpowered neighbors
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
		NeighborTable.FactoredTable result = NeighborTable.refine(reps.length, groupCounts, wireSides(),
				(r, c) -> rendered.getOrDefault((long) r << 32 | c, -1), missing);
		if (result == null) return false;
		factored = result;
		finish();
		return true;
	}

	private void stepGrouping() {
		List<Integer> p = positions.get(position);
		if (candidate < 0 && signatureMetaIndex == 0) {
			signatures = new HashMap<>();
			groupOf.add(new int[shapes.candidates.size()]);
			groupStandIns.add(new ArrayList<>(Collections.singletonList(null)));
		}
		Candidate c = candidate < 0 ? null : shapes.candidates.get(candidate);
		long hash = renderHash(p, c, reps[signatureMetaIndex]);
		if (hash == FAILED) signatureFailed = true;
		else signatureHash = mix(signatureHash, hash);
		if (++signatureMetaIndex < reps.length) return;

		long signature = signatureFailed ? FAILED : signatureHash == FAILED ? FAILED + 1 : signatureHash;
		signatureHash = 17;
		signatureMetaIndex = 0;
		signatureFailed = false;
		if (c == null) {
			signatures.put(signature, 0); // empty neighbor: group 0
			candidate = 0;
			return;
		}
		Integer group = signature == FAILED ? Integer.valueOf(0) : signatures.get(signature);
		List<Candidate> standIns = groupStandIns.get(position);
		if (group == null) {
			group = signatures.size();
			signatures.put(signature, group);
			standIns.add(c);
		} else if (group > 0 && isBetterStandIn(c, standIns.get(group))) {
			standIns.set(group, c);
		}
		groupOf.get(position)[candidate] = group;

		if (++candidate >= shapes.candidates.size()) {
			position++;
			candidate = -1;
		}
	}

	/**
	 * Prefer the block itself, then blocks that don't hide whole faces as a group's stand-in: when its
	 * combination is rendered, its neighbors are these stand-ins.
	 */
	private boolean isBetterStandIn(Candidate c, Candidate current) {
		if (current.block() == block) return false;
		if (c.block() == block) return true;
		return current.block().isSolidRender() && !c.block().isSolidRender();
	}

	private void keepPositionsThatMatter() {
		kept = new ArrayList<>();
		for (int i = 0; i < positions.size(); i++) if (groupStandIns.get(i).size() > 1) kept.add(i);
		groupCounts = new int[kept.size()];
		long product = 1;
		for (int k = 0; k < kept.size(); k++) {
			groupCounts[k] = groupStandIns.get(kept.get(k)).size();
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
		FakeWorld world = exporter.blockFaceExporter.world;
		world.clear();
		world.set(AT[0], AT[1], AT[2], block, meta);
		int rest = combination;
		for (int k = 0; k < kept.size(); k++) {
			int group = rest % groupCounts[k];
			rest /= groupCounts[k];
			if (group == 0) continue;
			List<Integer> p = positions.get(kept.get(k));
			Candidate c = groupStandIns.get(kept.get(k)).get(group);
			world.set(AT[0] + p.get(0), AT[1] + p.get(1), AT[2] + p.get(2), c.block(), c.meta());
		}
		List<BlockFaceExporter.Face> faces;
		try {
			faces = exporter.blockFaceExporter.renderFacesInPreparedWorld(model, AT);
		} catch (Throwable t) {
			faces = null;
		}
		if (faces == null) return export.modelIndexByMeta[meta];
		return exporter.blockFaceExporter.modelIndex(export, block, model, meta, faces);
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
				if (positions.get(k).equals(List.of(sides[d][0], sides[d][1], sides[d][2]))) connector[d] = groupStandIns.get(k).get(1);
			}
			if (connector[d] == null) return false;
		}
		int meta = reps[0];
		FakeWorld world = exporter.blockFaceExporter.world;
		List<List<BlockFaceExporter.Face>> renders = new ArrayList<>();
		// alone (just the post), connected on all sides (top looks), below the same, also connected (side looks)
		for (int config = 0; config < 3; config++) {
			world.clear();
			world.set(AT[0], AT[1], AT[2], block, meta);
			if (config == 2) world.set(AT[0], AT[1] + 1, AT[2], block, meta);
			for (int layer = 0; config > 0 && layer < config; layer++) {
				for (int d = 0; d < 4; d++) {
					world.set(AT[0] + sides[d][0], AT[1] + layer, AT[2] + sides[d][2], connector[d].block(), connector[d].meta());
				}
			}
			try {
				renders.add(exporter.blockFaceExporter.renderFacesInPreparedWorld(model, AT));
			} catch (Throwable t) {
				return false;
			}
		}
		List<BlockFaceExporter.Face> post = renders.get(0);
		if (post.isEmpty() || post.stream().anyMatch(f -> sideOf(f) >= 0)) return false;
		List<List<BlockFaceExporter.Face>> top = new ArrayList<>(), side = new ArrayList<>();
		for (int d = 0; d < 4; d++) {
			final int dd = d;
			top.add(renders.get(1).stream().filter(f -> sideOf(f) == dd).toList());
			side.add(renders.get(2).stream().filter(f -> sideOf(f) == dd).toList());
			if (top.get(d).isEmpty() || side.get(d).isEmpty()) return false;
		}

		String base = PackExporter.modelBase(export.id) + "/";
		JsonArray multipart = new JsonArray();
		multipart.add(part("post", "true", base + exporter.blockFaceExporter.modelIndex(export, block, model, meta, post)));
		for (int d = 0; d < 4; d++) {
			multipart.add(part(names[d], "top", base + exporter.blockFaceExporter.modelIndex(export, block, model, meta, top.get(d))));
			multipart.add(part(names[d], "side", base + exporter.blockFaceExporter.modelIndex(export, block, model, meta, side.get(d))));
		}
		JsonObject blockState = new JsonObject();
		blockState.add("multipart", multipart);

		JsonObject entry = new JsonObject();
		entry.add("positions", positionsJson());
		entry.add("groups", groupsJson());
		entry.addProperty("thinFence", true);
		if (exporter.finishBlock(block, export, null, blockState, entry.toString())) {
			shapes.addTableEntry(export.id.toString(), entry, multipart.size());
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
	private static int sideOf(BlockFaceExporter.Face face) {
		double x = 0, z = 0;
		for (double[] c : face.corners()) { x += c[0] / 4; z += c[2] / 4; }
		if (Math.abs(x - 8) <= 1.01 && Math.abs(z - 8) <= 1.01) return -1;
		if (Math.abs(x - 8) >= Math.abs(z - 8)) return x > 8 ? 1 : 3;
		return z > 8 ? 2 : 0;
	}

	private void finish() {
		// one variant per model the combinations use (m=<model index>); the rule in btaNeighbors.json maps each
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
		entry.add("positions", positionsJson());
		boolean oneClass = Arrays.stream(export.modelIndexByMeta).allMatch(c -> c == export.modelIndexByMeta[0]);
		if (!oneClass) {
			JsonArray classes = new JsonArray();
			for (int c : export.modelIndexByMeta) classes.add(c);
			entry.add("metaClasses", classes);
		}
		entry.add("groups", groupsJson());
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
				for (int[][] classByAssignment : factored.classByAssignment()) {
					JsonArray classes = new JsonArray();
					for (int c : classByAssignment[i]) classes.add(c);
					byRep.add(classes);
				}
				cluster.add("classes", byRep);
				clusters.add(cluster);
			}
			entry.add("clusters", clusters);
		}
		entry.add("table", encodeTable(models, maxIndex));
		if (exporter.finishBlock(block, export, variants, null, entry.toString())) {
			shapes.addTableEntry(export.id.toString(), entry, variants.size() - 1);
		}
	}

	/** The kept positions as {@code [dx, dy, dz]} arrays. */
	private JsonArray positionsJson() {
		JsonArray out = new JsonArray();
		for (int k : kept) {
			JsonArray p = new JsonArray();
			positions.get(k).forEach(p::add);
			out.add(p);
		}
		return out;
	}

	/** Per kept position: the group of each block (see {@link #groupTable}). */
	private JsonArray groupsJson() {
		JsonArray out = new JsonArray();
		for (int k : kept) out.add(groupTable(groupOf.get(k)));
		return out;
	}

	/** The table as base64: unsigned 16-bit little-endian values, or 32-bit ({@code "bits": 32}) for larger indices. */
	private static JsonObject encodeTable(int[] values, int max) {
		int bytes = max <= 0xFFFF ? 2 : 4;
		ByteBuffer buffer = ByteBuffer.allocate(values.length * bytes).order(ByteOrder.LITTLE_ENDIAN);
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
		for (Map.Entry<Block<?>, int[]> entry : shapes.candidateByMeta.entrySet()) {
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
		FakeWorld world = exporter.blockFaceExporter.world;
		RecordingTessellator tess = exporter.blockFaceExporter.tess;
		world.clear();
		world.set(AT[0], AT[1], AT[2], block, meta);
		if (c != null) world.set(AT[0] + p.get(0), AT[1] + p.get(1), AT[2] + p.get(2), c.block(), c.meta());
		tess.reset();
		try {
			BlockFaceExporter.drawModel(model, tess, world, new TilePos(AT[0], AT[1], AT[2]));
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
