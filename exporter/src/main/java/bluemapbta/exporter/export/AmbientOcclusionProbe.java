package bluemapbta.exporter.export;

import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.world.pos.TilePos;

import java.util.ArrayList;
import java.util.List;

/** Finds out whether BTA shades a block's faces by their neighbors (ambient occlusion). Main thread only. */
final class AmbientOcclusionProbe {

	/** The edge neighbors of a block: shading corners without covering (and hiding) any face. */
	private static final int[][] EDGE_NEIGHBORS = {
			{1, 1, 0}, {-1, 1, 0}, {1, -1, 0}, {-1, -1, 0}, {1, 0, 1}, {-1, 0, 1},
			{1, 0, -1}, {-1, 0, -1}, {0, 1, 1}, {0, -1, 1}, {0, 1, -1}, {0, -1, -1}};
	private final FakeWorld aoAlone = new FakeWorld(), aoShaded = new FakeWorld();
	private final RecordingTessellator tess;

	AmbientOcclusionProbe(RecordingTessellator tess) {
		this.tess = tess;
	}

	/**
	 * Whether BTA shades the corners of this block's faces next to opaque blocks: drawn alone and with stone at its
	 * edges, with BTA's ambient occlusion on; shaded if any corner gets darker. (Most blocks are; light sources and
	 * some models aren't.) Two separate worlds, because BTA's lighting cache only resets when the world changes.
	 */
	boolean receivesAmbientOcclusion(Block<?> block, BlockModel<?> model, int meta) {
		int[] at = PackExporter.POSITIONS[0];
		aoAlone.clear();
		aoAlone.set(at[0], at[1], at[2], block, meta);
		aoShaded.clear();
		aoShaded.set(at[0], at[1], at[2], block, meta);
		for (int[] d : EDGE_NEIGHBORS) aoShaded.set(at[0] + d[0], at[1] + d[1], at[2] + d[2], Blocks.STONE, 0);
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
		BlockFaceExporter.drawModel(model, tess, in, new TilePos(at[0], at[1], at[2]));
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

}
