package bluemapbta.exporter.export;

import net.minecraft.client.render.renderer.BlendFactor;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.State;
import net.minecraft.client.render.texture.Texture;
import net.minecraft.client.render.texture.stitcher.AtlasStitcher;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records what a tile entity renderer draws instead of letting it reach OpenGL. BTA's tile entity renderers draw
 * through two paths: Dragonfly entity models ({@code StaticEntityModelMojang.render}, compiled to GPU buffers with
 * bone transforms applied in the shader) and the shared shader tessellator ({@code TessellatorShader.draw}). The
 * mixins on both hand the geometry here, transformed by the current model matrix, along with the texture bound at
 * the time. While {@link #isActive()} is false everything draws as usual.
 */
public final class BlockEntityRecorder {

	/**
	 * One recorded quad: 4 corners (x, y, z), their texture coordinates (u, v, 0-1 of the texture), colour;
	 * {@code cull}: one-sided; {@code blend}: how it's blended onto what's behind: null (blending off),
	 * {@code "alpha"} (plain transparency: the colour's alpha counts), {@code "multiply"} (e.g. sign pictures) or
	 * {@code "other"}.
	 */
	public record Quad(String texture, int glTexture, float[] xyz, float[] uv, int argb, boolean cull,
					   String blend, String source) {}

	private static boolean active;
	private static int boundId = -1;
	private static String boundName = "none";
	private static final Map<Texture, String> names = new IdentityHashMap<>();
	private static final List<Quad> quads = new ArrayList<>();
	private static final List<String> notes = new ArrayList<>();

	private BlockEntityRecorder() {}

	/** While recording: colours for colour-mapped items (see BlockColorCustomMixin), or null to leave them to BTA. */
	public static java.util.function.Function<net.minecraft.client.render.colorizer.Colorizer, Integer> fallbackColors;

	public static Integer fallbackColor(net.minecraft.client.render.colorizer.Colorizer colorizer) {
		if (!active || fallbackColors == null) return null;
		return fallbackColors.apply(colorizer);
	}

	/** The tile entity being recorded and its block (see WorldMixin), or null. */
	private static net.minecraft.core.block.entity.TileEntity recordedTile;
	private static net.minecraft.core.block.Block<?> recordedBlock;
	private static int recordedMeta;

	public static void setRecorded(net.minecraft.core.block.entity.TileEntity tile, net.minecraft.core.block.Block<?> block, int meta) {
		recordedTile = tile;
		recordedBlock = block;
		recordedMeta = meta;
	}

	/** The recorded block if {@code world} is the empty world the recording uses and {@code pos} is its position. */
	public static net.minecraft.core.block.Block<?> recordedBlockAt(Object world, net.minecraft.core.world.pos.TilePosc pos) {
		if (!active || recordedTile == null || world != net.minecraft.client.world.WorldEmpty.INSTANCE) return null;
		var at = recordedTile.tilePos;
		return pos.x() == at.x && pos.y() == at.y && pos.z() == at.z ? recordedBlock : null;
	}

	public static int recordedMeta() {
		return recordedMeta;
	}

	public static net.minecraft.core.block.entity.TileEntity recordedTileEntity() {
		return recordedTile;
	}

	public static boolean isActive() {
		return active;
	}

	private static int savedTicks;

	public static void start() {
		// renderers that roll dice with the world's random get the same rolls in every export (see EntityMixin)
		net.minecraft.client.world.WorldEmpty.INSTANCE.rand.setSeed(0x5EED);
		// renderers that animate with the client's tick counter (the Aether's colour-cycling jebber orb) draw their
		// first frame, not whichever one the export happened to hit; restored in stop()
		var minecraft = net.minecraft.client.Minecraft.getMinecraft();
		savedTicks = minecraft.ticksRan;
		minecraft.ticksRan = 0;
		boundId = -1;
		boundName = "none";
		quads.clear();
		notes.clear();
		active = true; // last: once set, the game's draws are recorded instead of drawn, and stop() undoes the above
	}

	public static List<Quad> stop() {
		active = false;
		net.minecraft.client.Minecraft.getMinecraft().ticksRan = savedTicks;
		return new ArrayList<>(quads);
	}

	public static List<String> notes() {
		return notes;
	}

	public static void note(String note) {
		if (!notes.contains(note)) notes.add(note);
	}

	/** {@code Texture.bind()}. */
	public static void bound(Texture texture) {
		if (!active) return;
		boundId = texture.id();
		boundName = nameOf(texture);
	}

	/** {@code TextureManager.bindTexture(int)}: a raw OpenGL texture (e.g. a flag's generated pattern). */
	public static void bound(int glTexture) {
		if (!active) return;
		boundId = glTexture;
		boundName = "gl:" + glTexture;
	}

	/** {@code TextureManager.loadTexture(path)}: remembers which file a texture came from. */
	public static void named(String path, Texture texture) {
		if (texture != null) names.put(texture, path);
	}

	public static String nameOf(Texture texture) {
		if (texture == null) return "none";
		String name = names.get(texture);
		if (name != null) return name;
		for (Map.Entry<String, AtlasStitcher> atlas : TextureRegistry.stitcherMap.entrySet()) {
			if (atlas.getValue().colorTexture == texture) return "atlas:" + atlas.getKey();
		}
		return "gl:" + texture.id();
	}

	/**
	 * Adds triangles as drawn by BTA's quad emulation (each quad as v0 v1 v2 v0 v2 v3). {@code xyz} are already in
	 * model space; the current model matrix is applied here. {@code argb} per vertex, multiplied by the GL colour.
	 */
	public static void addTriangles(float[] xyz, float[] uv, int[] argb, int vertexCount, String source) {
		if (vertexCount % 6 != 0) note(source + ": " + vertexCount + " vertices, not whole quads");
		Matrix4f model = GLRenderer.modelM4f();
		if (!new Matrix4f(GLRenderer.textureM4f()).equals(new Matrix4f(), 1e-6f)) note(source + ": texture matrix not identity");
		int glColor = GLRenderer.getColor();
		boolean cull = GLRenderer.isStateEnabled(State.CULL_FACE);
		// blending that isn't plain transparency (e.g. a flag pattern's or a sign picture's) has no BlueMap equivalent
		String blend = null;
		if (GLRenderer.isStateEnabled(State.BLEND)) {
			BlendFactor src = GLRenderer.getBlendSFactor(), dst = GLRenderer.getBlendDFactor();
			if (src == BlendFactor.ZERO && dst == BlendFactor.SRC_COLOR) blend = "multiply";
			else if (src == BlendFactor.SRC_ALPHA && dst == BlendFactor.ONE_MINUS_SRC_ALPHA) blend = "alpha";
			else blend = "other";
		}
		Vector3f p = new Vector3f();
		int[] order = {0, 1, 2, 5};
		for (int q = 0; q + 5 < vertexCount; q += 6) {
			float[] corners = new float[12];
			float[] uvs = new float[8];
			for (int c = 0; c < 4; c++) {
				int v = q + order[c];
				model.transformPosition(xyz[v * 3], xyz[v * 3 + 1], xyz[v * 3 + 2], p);
				corners[c * 3] = p.x;
				corners[c * 3 + 1] = p.y;
				corners[c * 3 + 2] = p.z;
				uvs[c * 2] = uv[v * 2];
				uvs[c * 2 + 1] = uv[v * 2 + 1];
			}
			quads.add(new Quad(boundName, boundId, corners, uvs, multiply(argb[q], glColor), cull, blend, source));
		}
	}

	/** Font glyphs recorded into GPU buffers, by buffer: BTA caches sign text meshes, so they're kept from creation. */
	private static final Map<Object, byte[]> glyphData = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

	/** Font buffers are only copied until the export is done (or found up to date); after that, nothing is kept. */
	private static volatile boolean keepFontBuffers = true;

	public static void stopKeepingFontBuffers() {
		if (!keepFontBuffers) return;
		keepFontBuffers = false;
		glyphData.clear();
	}

	public static void fontBufferCreated(Object buffer, java.nio.ByteBuffer data) {
		if (!keepFontBuffers) return;
		byte[] bytes = new byte[data.limit()];
		data.get(0, bytes);
		glyphData.put(buffer, bytes);
	}

	public static boolean fontBufferRendered(Object buffer, int[] ranges) {
		byte[] data = glyphData.get(buffer);
		if (data == null) {
			note("font: text mesh made before recording started");
			return false;
		}
		addGlyphs(java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.nativeOrder()), ranges);
		return true;
	}

	/**
	 * Adds font glyphs (instanced in BTA: 17 bytes per glyph, x/y float, width/height byte, RGBA, u/v byte, style
	 * byte; {@code ranges} = texture, first glyph, glyph count triples), with the font shader's corner and UV math
	 * (only the glyph itself: no bold, outline, shadow, underline or italic slant, which the font shader adds).
	 */
	public static void addGlyphs(java.nio.ByteBuffer data, int[] ranges) {
		int count = 0;
		for (int r = 0; r + 2 < ranges.length; r += 3) count += ranges[r + 2];
		int saveId = boundId;
		String saveName = boundName;
		for (int r = 0; r + 2 < ranges.length; r += 3) {
			int n = ranges[r + 2];
			float[] xyz = new float[n * 18];
			float[] uv = new float[n * 12];
			int[] argb = new int[n * 6];
			for (int g = 0; g < n; g++) {
				int at = (ranges[r + 1] + g) * 17;
				float x = data.getFloat(at), y = data.getFloat(at + 4);
				int w = data.get(at + 8) & 0xFF, h = data.get(at + 9) & 0xFF;
				int cr = data.get(at + 10) & 0xFF, cg = data.get(at + 11) & 0xFF, cb = data.get(at + 12) & 0xFF, ca = data.get(at + 13) & 0xFF;
				int u = data.get(at + 14) & 0xFF, v = data.get(at + 15) & 0xFF;
				// corners in the order of BTA's triangle strip (0,1) (1,1) (0,0) (1,0), so the face points the same way
				float[][] mesh = {{0, 1}, {1, 1}, {1, 0}, {0, 1}, {1, 0}, {0, 0}};
				for (int c = 0; c < 6; c++) {
					int i = g * 6 + c;
					// the shader's quad is twice the glyph (room for bold/outline/shadow); the glyph is its first half
					xyz[i * 3] = x + w / 2f * mesh[c][0];
					xyz[i * 3 + 1] = y + h / 2f * mesh[c][1];
					uv[i * 2] = (u + mesh[c][0] * w) / 256f;
					uv[i * 2 + 1] = (v + mesh[c][1] * h) / 256f;
					argb[i] = ca << 24 | cr << 16 | cg << 8 | cb;
				}
			}
			boundId = ranges[r];
			boundName = "font:" + ranges[r];
			addTriangles(xyz, uv, argb, n * 6, "font");
		}
		boundId = saveId;
		boundName = saveName;
	}

	private static java.lang.reflect.Field[] offsetFields;

	/**
	 * The shared tessellator's translation offset ({@code TessellatorBase.offsetX/Y/Z}), or null if it can't be read.
	 * BTA's {@code renderStandalone} shifts it by -0.5 and back after drawing; a model that throws in between (e.g. a
	 * rotatable block asked for a state it has no texture for) leaves it shifted, and everything drawn with the shared
	 * tessellator afterwards, the title screen's buttons included, is drawn off by that much.
	 */
	public static double[] tessellatorOffset() {
		try {
			Object tess = GLRenderer.getTessellator();
			if (offsetFields == null) {
				Class<?> base = Class.forName("net.minecraft.client.render.tessellator.TessellatorBase");
				offsetFields = new java.lang.reflect.Field[3];
				String[] names = {"offsetX", "offsetY", "offsetZ"};
				for (int i = 0; i < 3; i++) {
					offsetFields[i] = base.getDeclaredField(names[i]);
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
	public static void restoreTessellatorOffset(double[] offset) {
		double[] now = tessellatorOffset();
		if (offset == null || now == null) return;
		double dx = offset[0] - now[0], dy = offset[1] - now[1], dz = offset[2] - now[2];
		if (dx != 0 || dy != 0 || dz != 0) {
			((net.minecraft.client.render.tessellator.TessellatorBase) GLRenderer.getTessellator()).offsetTranslation(dx, dy, dz);
		}
	}

	private static java.lang.reflect.Field stackIndex;
	private static int unbalanced;
	private static Object glRenderer;

	/**
	 * GLRenderer's frame depth (its private {@code stackIndex}), or -1 if it can't be read. Renderers push frames and
	 * pop them again; one that throws halfway, or doesn't pop, would leave its transform for everything after it
	 * (the title screen drawn offset).
	 */
	public static int frameDepth() {
		try {
			if (stackIndex == null) {
				java.lang.reflect.Field instance = GLRenderer.class.getDeclaredField("instance");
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

	/** Pops frames until GLRenderer is back at {@code depth} (from {@link #frameDepth} before pushing); -1: one pop. */
	public static void restoreFrames(int depth) {
		if (depth < 0) {
			GLRenderer.popFrame();
			return;
		}
		int now = frameDepth();
		if (now > depth + 1 && unbalanced++ < 5) {
			bluemapbta.exporter.BlueMapClient.LOGGER.warn("BlueMap for BTA: a renderer left {} frame(s) pushed; popped them",
					now - depth - 1, new Throwable("where"));
		}
		for (int i = 0; i < 64 && frameDepth() > depth; i++) GLRenderer.popFrame();
		while (frameDepth() >= 0 && frameDepth() < depth) GLRenderer.pushFrame(); // a renderer popped too many
	}

	private static int multiply(int a, int b) {
		int out = 0;
		for (int shift = 0; shift < 32; shift += 8) {
			int x = (a >>> shift) & 0xFF, y = (b >>> shift) & 0xFF;
			out |= ((x * y + 127) / 255) << shift;
		}
		return out;
	}

}
