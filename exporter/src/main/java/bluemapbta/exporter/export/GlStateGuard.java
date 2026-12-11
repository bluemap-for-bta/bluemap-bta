package bluemapbta.exporter.export;

import bluemapbta.exporter.ExporterMod;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.tessellator.TessellatorBase;

import java.lang.reflect.Field;

/**
 * Reads and restores the renderer state a game renderer can leave changed when it throws halfway: the shared
 * tessellator's offset and GLRenderer's frame stack. Without this, everything the game draws afterwards (the title
 * screen's buttons) would be drawn off.
 */
final class GlStateGuard {

	private static Field[] offsetFields;
	private static Field stackIndex;
	private static Object glRenderer;
	private static int unbalancedFrameWarnings;

	private GlStateGuard() {}

	/**
	 * The shared tessellator's translation offset ({@code TessellatorBase.offsetX/Y/Z}), or null if it can't be read.
	 * BTA's {@code renderStandalone} shifts it by -0.5 and back after drawing; a model that throws in between (e.g. a
	 * rotatable block asked for a state it has no texture for) leaves it shifted.
	 */
	static double[] tessellatorOffset() {
		try {
			Object tess = GLRenderer.getTessellator();
			if (offsetFields == null) {
				offsetFields = new Field[3];
				String[] names = {"offsetX", "offsetY", "offsetZ"};
				for (int i = 0; i < 3; i++) {
					offsetFields[i] = TessellatorBase.class.getDeclaredField(names[i]);
					offsetFields[i].setAccessible(true);
				}
			}
			if (!offsetFields[0].getDeclaringClass().isInstance(tess)) return null;
			return new double[] {offsetFields[0].getDouble(tess), offsetFields[1].getDouble(tess), offsetFields[2].getDouble(tess)};
		} catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
	}

	/** Puts the shared tessellator's offset back to {@code offset} (from {@link #tessellatorOffset}). */
	static void restoreTessellatorOffset(double[] offset) {
		double[] now = tessellatorOffset();
		if (offset == null || now == null) return;
		double dx = offset[0] - now[0], dy = offset[1] - now[1], dz = offset[2] - now[2];
		if (dx != 0 || dy != 0 || dz != 0) {
			((TessellatorBase) GLRenderer.getTessellator()).offsetTranslation(dx, dy, dz);
		}
	}

	/**
	 * GLRenderer's frame depth (its private {@code stackIndex}), or -1 if it can't be read. Renderers push frames and
	 * pop them again; one that throws halfway, or doesn't pop, would leave its transform for everything after it.
	 */
	static int frameDepth() {
		try {
			if (stackIndex == null) {
				Field instance = GLRenderer.class.getDeclaredField("instance");
				instance.setAccessible(true);
				glRenderer = instance.get(null);
				stackIndex = GLRenderer.class.getDeclaredField("stackIndex");
				stackIndex.setAccessible(true);
			}
			return stackIndex.getInt(glRenderer);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return -1;
		}
	}

	/** Pops frames until GLRenderer is back at {@code depth} (from {@link #frameDepth}); -1 (unreadable): one pop. */
	static void restoreFrames(int depth) {
		if (depth < 0) {
			GLRenderer.popFrame();
			return;
		}
		int now = frameDepth();
		if (now > depth + 1 && unbalancedFrameWarnings++ < 5) {
			ExporterMod.LOGGER.warn("BlueMap for BTA: a renderer left {} frame(s) pushed; popped them",
					now - depth - 1, new Throwable("where"));
		}
		for (int i = 0; i < 64 && frameDepth() > depth; i++) GLRenderer.popFrame();
		while (frameDepth() >= 0 && frameDepth() < depth) GLRenderer.pushFrame(); // a renderer popped too many
	}

}
