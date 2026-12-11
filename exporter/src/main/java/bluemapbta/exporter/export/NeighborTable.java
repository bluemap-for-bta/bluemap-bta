package bluemapbta.exporter.export;

import java.util.*;
import java.util.function.BiFunction;

/**
 * Compacts a neighbor block's model table: the positions are split into clusters, and each cluster's groups are
 * replaced by a class, so that the model only depends on the classes. Redstone wire, for example, reads 12 positions,
 * but they form four sides (below, level and above), each of which is only "not connected", "flat" or "climbing":
 * 81 combinations instead of 104,976. Pure computation on the finished table (no game state), so it can run off the
 * main thread.
 * <p>
 * The table is indexed {@code rep * combinations + combination}, the combination being the groups in mixed radix
 * (first position least significant), as in {@code btaNeighbors.json}. A cluster's assignment is the groups of its
 * positions in mixed radix the same way; the compact table is indexed {@code rep * product(classCounts) + classes in
 * mixed radix} (first cluster least significant).
 */
final class NeighborTable {

	private NeighborTable() {}

	/**
	 * Clusters (indices into the positions), the class of each of their assignments by rep ({@code classByAssignment[rep][cluster]
	 * [assignment]}: the wire's unpowered look tells powered and unpowered neighbors apart, its powered looks don't),
	 * the most classes a cluster has in any rep, and the compact table (entries a rep can't reach repeat its first).
	 */
	record FactoredTable(int[][] clusters, int[][][] classByAssignment, int[] classCounts, int[] table) {}

	/**
	 * Exact factoring of a fully rendered table: starts with one cluster per position and merges clusters while that
	 * makes the table smaller. The result is checked against every entry of {@code table}; null if nothing is gained
	 * (or the check fails, which would need a hash collision).
	 */
	static FactoredTable factor(int[] table, int reps, int[] groupCounts) {
		int n = groupCounts.length;
		if (n < 2) return null;
		int combinations = product(groupCounts, all(n));
		List<int[]> clusters = new ArrayList<>();
		List<int[][]> classes = new ArrayList<>();
		for (int p = 0; p < n; p++) {
			int[] cluster = {p};
			clusters.add(cluster);
			classes.add(classes(table, groupCounts, combinations, cluster));
		}
		Map<String, int[][]> joint = new HashMap<>();
		while (clusters.size() > 1) {
			int bestI = -1, bestJ = -1;
			double bestGain = 1;
			int[][] bestClasses = null;
			for (int i = 0; i < clusters.size(); i++) {
				for (int j = i + 1; j < clusters.size(); j++) {
					int[] merged = merge(clusters.get(i), clusters.get(j));
					int[][] c = joint.computeIfAbsent(Arrays.toString(merged), k -> classes(table, groupCounts, combinations, merged));
					double gain = (double) count(classes.get(i)) * count(classes.get(j)) / count(c);
					if (gain > bestGain) {
						bestGain = gain;
						bestI = i;
						bestJ = j;
						bestClasses = c;
					}
				}
			}
			if (bestI < 0) break;
			int[] merged = merge(clusters.get(bestI), clusters.get(bestJ));
			clusters.remove(bestJ);
			classes.remove(bestJ);
			clusters.set(bestI, merged);
			classes.set(bestI, bestClasses);
		}
		int[][] c = clusters.toArray(int[][]::new);
		int[][][] k = new int[reps][c.length][];
		int[] counts = new int[c.length];
		long compact = 1;
		for (int i = 0; i < c.length; i++) {
			for (int r = 0; r < reps; r++) k[r][i] = classes.get(i)[r];
			counts[i] = count(classes.get(i));
			compact *= counts[i];
		}
		if (compact >= combinations) return null;
		int[] out = new int[(int) (reps * compact)];
		Arrays.fill(out, -1);
		for (int t = 0; t < table.length; t++) {
			int at = compactIndex(t / combinations, t % combinations, (int) compact, groupCounts, c, k[t / combinations], counts);
			if (out[at] == -1) out[at] = table[t];
			else if (out[at] != table[t]) return null;
		}
		for (int r = 0; r < reps; r++) {
			for (int i = 0; i < compact; i++) if (out[r * (int) compact + i] == -1) out[r * (int) compact + i] = out[r * (int) compact];
		}
		return new FactoredTable(c, k, counts, out);
	}

	/**
	 * The classes of the cluster's assignments, per rep: equal exactly when the model is the same for all groups of
	 * the other positions (numbered by first appearance).
	 */
	private static int[][] classes(int[] table, int[] groupCounts, int combinations, int[] cluster) {
		int[] strides = strides(groupCounts);
		int assignments = product(groupCounts, cluster);
		int reps = table.length / combinations;
		long[] hash = new long[reps * assignments];
		Arrays.fill(hash, 17);
		// for a fixed assignment the other positions' groups (and the rep) come in the same order as t grows, so the
		// hashes compare the same contexts
		for (int t = 0; t < table.length; t++) {
			int combination = t % combinations;
			int a = 0, stride = 1;
			for (int p : cluster) {
				a += (combination / strides[p] % groupCounts[p]) * stride;
				stride *= groupCounts[p];
			}
			int at = t / combinations * assignments + a;
			hash[at] = mix(hash[at], table[t]);
		}
		int[][] out = new int[reps][assignments];
		for (int r = 0; r < reps; r++) {
			Map<Long, Integer> number = new HashMap<>();
			for (int a = 0; a < assignments; a++) out[r][a] = number.computeIfAbsent(hash[r * assignments + a], h -> number.size());
		}
		return out;
	}

	/** Where a combination's model goes in the compact table. */
	static int compactIndex(int rep, int combination, int compact, int[] groupCounts, int[][] clusters, int[][] classByAssignment, int[] classCounts) {
		int[] strides = strides(groupCounts);
		int index = 0, stride = 1;
		for (int i = 0; i < clusters.length; i++) {
			int a = 0, s = 1;
			for (int p : clusters[i]) {
				a += (combination / strides[p] % groupCounts[p]) * s;
				s *= groupCounts[p];
			}
			index += classByAssignment[i][a] * stride;
			stride *= classCounts[i];
		}
		return rep * compact + index;
	}

	static int[] strides(int[] groupCounts) {
		int[] strides = new int[groupCounts.length];
		int stride = 1;
		for (int p = 0; p < groupCounts.length; p++) {
			strides[p] = stride;
			stride *= groupCounts[p];
		}
		return strides;
	}

	static int product(int[] groupCounts, int[] positions) {
		int product = 1;
		for (int p : positions) product *= groupCounts[p];
		return product;
	}

	/** The combination with each cluster at the given assignment (cluster assignments in mixed radix). */
	static int combination(int[] groupCounts, int[][] clusters, int[] assignments) {
		int[] strides = strides(groupCounts);
		int combination = 0;
		for (int i = 0; i < clusters.length; i++) {
			int a = assignments[i];
			for (int p : clusters[i]) {
				combination += (a % groupCounts[p]) * strides[p];
				a /= groupCounts[p];
			}
		}
		return combination;
	}

	/** The most classes in any rep. */
	private static int count(int[][] classByAssignment) {
		int max = -1;
		for (int[] rep : classByAssignment) for (int c : rep) max = Math.max(max, c);
		return max + 1;
	}

	private static int[] all(int n) {
		int[] out = new int[n];
		for (int i = 0; i < n; i++) out[i] = i;
		return out;
	}

	private static int[] merge(int[] a, int[] b) {
		int[] out = Arrays.copyOf(a, a.length + b.length);
		System.arraycopy(b, 0, out, a.length, b.length);
		Arrays.sort(out);
		return out;
	}

	private static long mix(long h, long value) {
		h ^= value + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2);
		h *= 0xBF58476D1CE4E5B9L;
		return h ^ (h >>> 31);
	}

	/**
	 * Refinement for blocks whose clusters are known (BTA's redstone wire: one per side), so that only a few
	 * combinations need rendering: each cluster's classes are found against every combination of the other clusters'
	 * class representatives, repeated until no cluster gains a class, then the product of the representatives is
	 * rendered. {@code model} returns a combination's model, or -1 if it isn't rendered yet (it is then added to
	 * {@code missing} and the result is null: render those and call again). Only valid for blocks known to depend on
	 * each cluster through its class alone; checked for BTA's wire against its full table.
	 */
	static FactoredTable refine(int reps, int[] groupCounts, int[][] clusters, BiFunction<Integer, Integer, Integer> model,
						   Set<Long> missing) {
		int k = clusters.length;
		List<int[][]> perRep = new ArrayList<>();
		for (int rep = 0; rep < reps; rep++) {
			int[][] classByAssignment = new int[k][];
			List<List<Integer>> representatives = new ArrayList<>();
			for (int i = 0; i < k; i++) {
				classByAssignment[i] = new int[product(groupCounts, clusters[i])];
				representatives.add(new ArrayList<>(List.of(0)));
			}
			boolean changed = true;
			while (changed) {
				changed = false;
				for (int i = 0; i < k; i++) {
					List<int[]> contexts = contexts(representatives, i);
					Map<List<Integer>, Integer> number = new HashMap<>();
					List<Integer> reps2 = new ArrayList<>();
					for (int a = 0; a < classByAssignment[i].length; a++) {
						List<Integer> signature = new ArrayList<>(contexts.size());
						for (int[] context : contexts) {
							context[i] = a;
							int combination = combination(groupCounts, clusters, context);
							int m = model.apply(rep, combination);
							if (m < 0) missing.add((long) rep << 32 | combination);
							signature.add(m);
						}
						Integer c = number.get(signature);
						if (c == null) {
							c = number.size();
							number.put(signature, c);
							reps2.add(a);
						}
						classByAssignment[i][a] = c;
					}
					if (!missing.isEmpty()) return null;
					if (reps2.size() != representatives.get(i).size()) changed = true;
					representatives.set(i, reps2);
				}
			}
			perRep.add(classByAssignment);
		}
		int[] counts = new int[k];
		for (int[][] classByAssignment : perRep) {
			for (int i = 0; i < k; i++) for (int c : classByAssignment[i]) counts[i] = Math.max(counts[i], c + 1);
		}
		int compact = 1;
		for (int c : counts) compact *= c;
		int[] table = new int[reps * compact];
		int[] context = new int[k];
		for (int rep = 0; rep < reps; rep++) {
			// the first assignment of each class (-1: no such class in this rep)
			int[][] first = new int[k][];
			for (int i = 0; i < k; i++) {
				first[i] = new int[counts[i]];
				Arrays.fill(first[i], -1);
				int[] classByAssignment = perRep.get(rep)[i];
				for (int a = classByAssignment.length - 1; a >= 0; a--) first[i][classByAssignment[a]] = a;
			}
			for (int index = 0; index < compact; index++) {
				int rest = index;
				boolean reachable = true;
				for (int i = 0; i < k; i++) {
					context[i] = first[i][rest % counts[i]];
					rest /= counts[i];
					if (context[i] < 0) reachable = false;
				}
				if (!reachable) continue; // filled below
				int combination = combination(groupCounts, clusters, context);
				int m = model.apply(rep, combination);
				if (m < 0) missing.add((long) rep << 32 | combination);
				table[rep * compact + index] = m;
			}
			for (int index = 0; index < compact; index++) {
				int rest = index;
				for (int i = 0; i < k; i++) {
					if (first[i][rest % counts[i]] < 0) table[rep * compact + index] = table[rep * compact];
					rest /= counts[i];
				}
			}
		}
		if (!missing.isEmpty()) return null;
		return new FactoredTable(clusters, perRep.toArray(int[][][]::new), counts, table);
	}

	/** Every combination of the other clusters' representatives (cluster {@code skip}'s entry is set by the caller). */
	private static List<int[]> contexts(List<List<Integer>> representatives, int skip) {
		List<int[]> out = new ArrayList<>();
		out.add(new int[representatives.size()]);
		for (int i = 0; i < representatives.size(); i++) {
			if (i == skip) continue;
			List<int[]> next = new ArrayList<>();
			for (int[] c : out) {
				for (int r : representatives.get(i)) {
					int[] d = c.clone();
					d[i] = r;
					next.add(d);
				}
			}
			out = next;
		}
		return out;
	}
}
