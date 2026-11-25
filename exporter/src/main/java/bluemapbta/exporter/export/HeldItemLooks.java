package bluemapbta.exporter.export;

import com.google.gson.JsonArray;
import net.minecraft.client.Minecraft;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.State;
import net.minecraft.client.world.WorldClient;
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.entity.TileEntity;

import java.util.*;

/**
 * Models attached by saved data at a transform, i.e. the item a statue holds: which saved values select the model,
 * recording an item's look in the hand's frame, and solving the transform that places it on the block. Main thread only.
 */
final class HeldItemLooks {

	private final BlockEntityLooks looks;

	HeldItemLooks(BlockEntityLooks looks) {
		this.looks = looks;
	}

	/**
	 * Records an item as a statue holds it, in the hand's own frame (the statue applies the hand's transform before
	 * this call: {@code TileEntityRendererStatue.renderHeldItem}).
	 */
	List<BlockEntityRecorder.Quad> recordItem(net.minecraft.core.item.ItemStack stack) {
		// BTA colours block items (grass, leaves, ...) only while drawing them as items
		var renderBlocks = renderBlocks();
		boolean inventoryTint = renderBlocks != null && renderBlocks.useInventoryTint;
		if (renderBlocks != null) renderBlocks.useInventoryTint = true;
		try {
			return recordItemInternal(stack);
		} finally {
			if (renderBlocks != null) renderBlocks.useInventoryTint = inventoryTint;
		}
	}

	private static net.minecraft.client.render.block.model.RenderBlocks renderBlocks() {
		try {
			var field = net.minecraft.client.render.block.model.BlockModelStandard.class.getDeclaredField("renderBlocks");
			field.setAccessible(true);
			return (net.minecraft.client.render.block.model.RenderBlocks) field.get(null);
		} catch (ReflectiveOperationException e) {
			return null;
		}
	}

	private List<BlockEntityRecorder.Quad> recordItemInternal(net.minecraft.core.item.ItemStack stack) {
		Minecraft mc = Minecraft.getMinecraft();
		WorldClient world = mc.currentWorld;
		mc.currentWorld = WorldEmpty.INSTANCE;
		int frames = BlockEntityRecorder.frameDepth();
		double[] offset = BlockEntityRecorder.tessellatorOffset();
		GLRenderer.pushFrame();
		BlockEntityRecorder.start();
		try {
			GLRenderer.modelM4f().identity();
			GLRenderer.setColor4f(1, 1, 1, 1);
			GLRenderer.disableState(State.CULL_FACE); // as the statue draws it
			GLRenderer.disableState(State.BLEND);
			GLRenderer.setBlendFunc(net.minecraft.client.render.renderer.BlendFactor.SRC_ALPHA, net.minecraft.client.render.renderer.BlendFactor.ONE_MINUS_SRC_ALPHA);
			net.minecraft.client.render.item.model.ItemModelDispatcher.getInstance().getDispatch(stack)
					.render(GLRenderer.getTessellator(), null, stack, "thirdperson_righthand", true, 1, (byte) 0xFF, 1.0F, false);
			return BlockEntityRecorder.stop();
		} finally {
			if (BlockEntityRecorder.isActive()) BlockEntityRecorder.stop();
			GLRenderer.getTessellator().drawing = false;
			BlockEntityRecorder.restoreFrames(frames);
			BlockEntityRecorder.restoreTessellatorOffset(offset);
			mc.currentWorld = world;
		}
	}

	/**
	 * A model attached by saved data at a transform (the item a statue holds): the map picks the model by the value
	 * at {@code path} (with the one at {@code variantPath}, if that changes the look) and places it with the
	 * transform recorded for the block's look. {@code probe}: a saved value whose model is recorded to find the
	 * transform (a stone block: eight corners, so the transform is fully determined).
	 */
	record Attachment(String path, String variantPath, SavedFields.Value probe, net.minecraft.core.item.ItemStack probeStack) {}

	static List<Attachment> attachments(Block<?> block) {
		if (block.entitySupplier == null) return List.of();
		TileEntity te = block.entitySupplier.get();
		if (!(te instanceof net.minecraft.core.block.entity.TileEntityStatue)) return List.of();
		var stack = new net.minecraft.core.item.ItemStack(net.minecraft.core.block.Blocks.STONE);
		List<SavedFields.Value> probe = new ArrayList<>();
		SavedFields.addSaved(probe, block, "HeldItem", t -> ((net.minecraft.core.block.entity.TileEntityStatue) t).setHeldItem(stack), true);
		if (probe.isEmpty()) return List.of();
		return List.of(new Attachment("HeldItem.id", "HeldItem.Damage", probe.get(0), stack));
	}

	/** An item's look as a statue holds it, as model quads in the hand's frame. */
	JsonArray itemQuads(net.minecraft.core.item.ItemStack stack) {
		return looks.toModelQuads(stack.getItem().namespaceID.toString(), recordItem(stack));
	}

	/**
	 * The affine transform (model units, row-major 3x4) that maps {@code from}'s corners onto {@code to}'s, quad by
	 * quad in order, by least squares; null if they don't correspond or don't fit within 1/100 model unit.
	 */
	static double[] solveAffine(JsonArray from, JsonArray to) {
		if (from.size() != to.size() || from.isEmpty()) return null;
		List<double[]> p = new ArrayList<>(), q = new ArrayList<>();
		for (int i = 0; i < from.size(); i++) {
			JsonArray a = from.get(i).getAsJsonObject().getAsJsonArray("vertices"), b = to.get(i).getAsJsonObject().getAsJsonArray("vertices");
			for (int c = 0; c < 4; c++) {
				JsonArray u = a.get(c).getAsJsonArray(), v = b.get(c).getAsJsonArray();
				p.add(new double[] {u.get(0).getAsDouble(), u.get(1).getAsDouble(), u.get(2).getAsDouble(), 1});
				q.add(new double[] {v.get(0).getAsDouble(), v.get(1).getAsDouble(), v.get(2).getAsDouble()});
			}
		}
		double[][] ata = new double[4][4];
		double[][] atb = new double[3][4];
		for (int n = 0; n < p.size(); n++) {
			for (int i = 0; i < 4; i++) {
				for (int j = 0; j < 4; j++) ata[i][j] += p.get(n)[i] * p.get(n)[j];
				for (int k = 0; k < 3; k++) atb[k][i] += p.get(n)[i] * q.get(n)[k];
			}
		}
		double[] m = new double[12];
		for (int k = 0; k < 3; k++) {
			double[] x = solve4(ata, atb[k]);
			if (x == null) return null;
			System.arraycopy(x, 0, m, k * 4, 4);
		}
		for (int n = 0; n < p.size(); n++) {
			for (int k = 0; k < 3; k++) {
				double v = m[k * 4] * p.get(n)[0] + m[k * 4 + 1] * p.get(n)[1] + m[k * 4 + 2] * p.get(n)[2] + m[k * 4 + 3];
				if (Math.abs(v - q.get(n)[k]) > 0.01) return null;
			}
		}
		return m;
	}

	private static double[] solve4(double[][] a0, double[] b0) {
		double[][] a = new double[4][5];
		for (int i = 0; i < 4; i++) {
			System.arraycopy(a0[i], 0, a[i], 0, 4);
			a[i][4] = b0[i];
		}
		for (int col = 0; col < 4; col++) {
			int pivot = col;
			for (int r = col + 1; r < 4; r++) if (Math.abs(a[r][col]) > Math.abs(a[pivot][col])) pivot = r;
			if (Math.abs(a[pivot][col]) < 1e-9) return null;
			double[] t = a[col]; a[col] = a[pivot]; a[pivot] = t;
			for (int r = 0; r < 4; r++) {
				if (r == col) continue;
				double f = a[r][col] / a[col][col];
				for (int c = col; c < 5; c++) a[r][c] -= f * a[col][c];
			}
		}
		double[] x = new double[4];
		for (int i = 0; i < 4; i++) x[i] = a[i][4] / a[i][i];
		return x;
	}

	/**
	 * The transform for the map (block units, row-major 4x4): {@code m} (model units) followed by the look's turn
	 * {@code y} around the block's vertical centre line (as a variant's {@code y}).
	 */
	static float[] blockMatrix(double[] m, float y) {
		double r = Math.toRadians(y), cos = Math.cos(r), sin = Math.sin(r);
		double[][] rot = {{cos, 0, -sin}, {0, 1, 0}, {sin, 0, cos}};
		double[][] a = new double[3][3];
		double[] t = new double[3];
		for (int i = 0; i < 3; i++) {
			for (int j = 0; j < 3; j++) a[i][j] = m[i * 4 + j];
			t[i] = m[i * 4 + 3] / 16 - (i == 1 ? 0 : 0.5); // block units, relative to the centre line
		}
		float[] out = new float[16];
		for (int i = 0; i < 3; i++) {
			double ti = 0;
			for (int j = 0; j < 3; j++) {
				double v = 0;
				for (int k = 0; k < 3; k++) v += rot[i][k] * a[k][j];
				out[i * 4 + j] = (float) v;
				ti += rot[i][j] * t[j];
			}
			out[i * 4 + 3] = (float) (ti + (i == 1 ? 0 : 0.5));
		}
		out[15] = 1;
		return out;
	}

}
