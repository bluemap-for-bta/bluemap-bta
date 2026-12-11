package bluemapbta.exporter.export;

import bluemapbta.exporter.ExporterMod;
import net.minecraft.core.block.Block;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.TreeMap;

/** Where an export's main-thread time went, for the log. Main thread only. */
final class ExportTimings {

	/** The kinds of export work, in the order they run. */
	enum Phase {
		BLOCKS("blocks"), SAVED_FIELDS("saved tile entity data"), FONT("font"), ITEM_LOOKS("item looks"),
		NEIGHBOR_SHAPES("neighbor shapes"), TEXTURE_COPIES("texture copies");

		private final String label;

		Phase(String label) {
			this.label = label;
		}
	}

	private static final long SLOW_BLOCK_NANOS = 1_000_000_000L;
	private static final int SLOWEST_BLOCKS_LOGGED = 15;

	private final long[] phaseNanos = new long[Phase.values().length];
	/** Per block (first pass): total time and longest single step. */
	private final Map<Block<?>, long[]> blockNanos = new IdentityHashMap<>();
	/** Per block: meta values its model couldn't draw (given meta 0's look). */
	private final Map<String, Integer> undrawableMetas = new TreeMap<>();
	private int frames;

	void countFrame() {
		frames++;
	}

	void addPhase(Phase phase, long nanos) {
		phaseNanos[phase.ordinal()] += nanos;
	}

	void addBlock(Block<?> block, long nanos) {
		long[] total = blockNanos.computeIfAbsent(block, k -> new long[2]);
		total[0] += nanos;
		total[1] = Math.max(total[1], nanos);
	}

	void addUndrawableMeta(String blockKey) {
		undrawableMetas.merge(blockKey, 1, Integer::sum);
	}

	/** The total and per-phase line of the log. */
	String summary() {
		StringBuilder phases = new StringBuilder();
		long busy = 0;
		for (Phase phase : Phase.values()) {
			long nanos = phaseNanos[phase.ordinal()];
			busy += nanos;
			phases.append(phases.length() == 0 ? "" : ", ").append(phase.label).append(' ').append(nanos / 1_000_000).append(" ms");
		}
		return String.format("export work %d ms over %d frames (%s)", busy / 1_000_000, frames, phases);
	}

	void logSlowBlocks() {
		StringBuilder slowest = new StringBuilder();
		blockNanos.entrySet().stream()
				.filter(e -> e.getValue()[0] >= SLOW_BLOCK_NANOS)
				.sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
				.limit(SLOWEST_BLOCKS_LOGGED)
				.forEach(e -> slowest.append(slowest.length() == 0 ? "" : ", ").append(e.getKey().namespaceId()).append(' ')
						.append(e.getValue()[0] / 1_000_000).append(" ms (longest step ").append(e.getValue()[1] / 1_000_000).append(" ms)"));
		if (slowest.length() > 0) ExporterMod.LOGGER.info("BlueMap for BTA: slowest blocks: {}", slowest);
		if (!undrawableMetas.isEmpty()) {
			ExporterMod.LOGGER.info("BlueMap for BTA: meta values the block's model can't draw (not used in the game; drawn like meta 0): {}", undrawableMetas);
		}
	}

}
