package bluemapbta.exporter.export;

import net.minecraft.client.Minecraft;
import net.minecraft.client.render.colorizer.Colorizer;
import net.minecraft.client.render.renderer.BlendFactor;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.State;
import net.minecraft.client.render.texture.Texture;
import net.minecraft.client.render.texture.stitcher.AtlasStitcher;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.world.WorldClient;
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.entity.TileEntity;
import net.minecraft.core.world.pos.TilePosc;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Function;

/**
 * Records what a tile entity renderer draws instead of letting it reach OpenGL. BTA's tile entity renderers draw
 * through two paths: Dragonfly entity models ({@code StaticEntityModelMojang.render}, compiled to GPU buffers with
 * bone transforms applied in the shader) and the shared shader tessellator ({@code TessellatorShader.draw}). The
 * mixins on both hand the geometry here (in model space, with the texture bound at the time); this class applies the
 * current model matrix. While {@link #isActive()} is false everything draws as usual, and WorldMixin,
 * BlockColorCustomMixin and TextureManagerMixin also only act while it is true.
 */
public final class TileEntityRecorder {

	/**
	 * One recorded quad: 4 corners (x, y, z), their texture coordinates (u, v, 0-1 of the texture), colour;
	 * {@code cull}: one-sided; {@code blend}: how it's blended onto what's behind: null (blending off),
	 * {@code "alpha"} (plain transparency: the colour's alpha counts), {@code "multiply"} (e.g. sign pictures) or
	 * {@code "other"}.
	 */
	public record Quad(String texture, int glTexture, float[] xyz, float[] uv, int argb, boolean cull,
					   String blend, String source) {}

	/** Corners of a recorded quad out of the six vertices of its two triangles (v0 v1 v2 v0 v2 v3). */
	private static final int[] QUAD_CORNERS = {0, 1, 2, 5};
	/** Corners of a font glyph's mesh in the order of BTA's triangle strip (0,1) (1,1) (0,0) (1,0), so the face points the same way. */
	private static final float[][] GLYPH_MESH = {{0, 1}, {1, 1}, {1, 0}, {0, 1}, {1, 0}, {0, 0}};

	private static boolean active;
	private static int savedTicks;
	private static int boundId = -1;
	private static String boundName = "none";
	/** Where each loaded texture came from; weak, as every texture reload makes new {@link Texture} objects. */
	private static final Map<Texture, String> names = new WeakHashMap<>();
	private static final List<Quad> quads = new ArrayList<>();
	private static final List<String> notes = new ArrayList<>();
	/** Colours for colour-mapped items while recording (see BlockColorCustomMixin), or null to leave them to BTA. */
	private static Function<Colorizer, Integer> colorizerMarkerSource;
	/** The tile entity being recorded and its block (see WorldMixin), or null. */
	private static TileEntity recordedTile;
	private static Block<?> recordedBlock;
	private static int recordedMeta;

	private TileEntityRecorder() {}

	public static void setColorizerMarkerSource(Function<Colorizer, Integer> source) {
		colorizerMarkerSource = source;
	}

	/** The colour a colour-mapped item is drawn with while recording, or null outside a recording. */
	public static Integer markerColorFor(Colorizer colorizer) {
		Function<Colorizer, Integer> source = colorizerMarkerSource;
		if (!active || source == null) return null;
		return source.apply(colorizer);
	}

	public static void setRecordedBlock(TileEntity tile, Block<?> block, int meta) {
		recordedTile = tile;
		recordedBlock = block;
		recordedMeta = meta;
	}

	/** The recorded block if {@code world} is the empty world the recording uses and {@code pos} is its position. */
	public static Block<?> recordedBlockAt(Object world, TilePosc pos) {
		TileEntity tile = recordedTile;
		if (!active || tile == null || world != WorldEmpty.INSTANCE) return null;
		var at = tile.tilePos;
		return pos.x() == at.x && pos.y() == at.y && pos.z() == at.z ? recordedBlock : null;
	}

	public static int recordedBlockMeta() {
		return recordedMeta;
	}

	public static TileEntity recordedTile() {
		return recordedTile;
	}

	public static boolean isActive() {
		return active;
	}

	/**
	 * Runs {@code draw} (BTA's renderer drawing something) in a pushed GL frame with identity model matrix, plain
	 * alpha blending and white colour, in the empty world (some renderers read it directly), and returns what it
	 * drew. Whatever the renderer does, the game's frame stack, shared tessellator, current world and recorder state
	 * are put back.
	 */
	static List<Quad> record(Runnable draw) {
		Minecraft mc = Minecraft.getMinecraft();
		WorldClient world = mc.currentWorld;
		int frames = GlStateGuard.frameDepth();
		double[] offset = GlStateGuard.tessellatorOffset();
		try {
			mc.currentWorld = WorldEmpty.INSTANCE;
			GLRenderer.pushFrame();
			beginRecording();
			GLRenderer.modelM4f().identity();
			GLRenderer.setColor4f(1, 1, 1, 1);
			GLRenderer.disableState(State.BLEND);
			// renderers that turn blending on without choosing a mode get plain transparency, not whatever was set last
			GLRenderer.setBlendFunc(BlendFactor.SRC_ALPHA, BlendFactor.ONE_MINUS_SRC_ALPHA);
			draw.run();
			return finishRecording();
		} finally {
			if (active) finishRecording();
			GLRenderer.getTessellator().drawing = false;
			GlStateGuard.restoreFrames(frames);
			GlStateGuard.restoreTessellatorOffset(offset);
			mc.currentWorld = world;
		}
	}

	private static void beginRecording() {
		// renderers that roll dice with the world's random get the same rolls in every export (see EntityMixin)
		WorldEmpty.INSTANCE.rand.setSeed(0x5EED);
		// renderers that animate with the client's tick counter (the Aether's colour-cycling jebber orb) draw their
		// first frame, not whichever one the export happened to hit; restored in finishRecording()
		var minecraft = Minecraft.getMinecraft();
		savedTicks = minecraft.ticksRan;
		minecraft.ticksRan = 0;
		boundId = -1;
		boundName = "none";
		quads.clear();
		notes.clear();
		active = true; // last: once set, the game's draws are recorded instead of drawn, and finishRecording() undoes the above
	}

	private static List<Quad> finishRecording() {
		active = false;
		Minecraft.getMinecraft().ticksRan = savedTicks;
		List<Quad> recorded = new ArrayList<>(quads);
		quads.clear();
		return recorded;
	}

	/** Notes (warnings) of the last recording. */
	public static List<String> notes() {
		return notes;
	}

	public static void addNote(String note) {
		if (!notes.contains(note)) notes.add(note);
	}

	/** {@code Texture.bind()}. */
	public static void textureBound(Texture texture) {
		if (!active) return;
		boundId = texture.id();
		boundName = nameOf(texture);
	}

	/** {@code TextureManager.bindTexture(int)}: a raw OpenGL texture (e.g. a flag's generated pattern). */
	public static void glTextureBound(int glTexture) {
		if (!active) return;
		boundId = glTexture;
		boundName = "gl:" + glTexture;
	}

	/** {@code TextureManager.loadTexture(path)}: remembers which file a texture came from. */
	public static void rememberTextureName(String path, Texture texture) {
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
		if (vertexCount % 6 != 0) addNote(source + ": " + vertexCount + " vertices, not whole quads");
		Matrix4f model = GLRenderer.modelM4f();
		if (!new Matrix4f(GLRenderer.textureM4f()).equals(new Matrix4f(), 1e-6f)) addNote(source + ": texture matrix not identity");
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
		for (int q = 0; q + 5 < vertexCount; q += 6) {
			float[] corners = new float[12];
			float[] uvs = new float[8];
			for (int c = 0; c < 4; c++) {
				int v = q + QUAD_CORNERS[c];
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

	/**
	 * Adds font glyphs (instanced in BTA: 17 bytes per glyph, x/y float, width/height byte, RGBA, u/v byte, style
	 * byte; {@code ranges} = texture, first glyph, glyph count triples), with the font shader's corner and UV math
	 * (only the glyph itself: no bold, outline, shadow, underline or italic slant, which the font shader adds).
	 */
	public static void addGlyphs(ByteBuffer data, int[] ranges) {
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
				for (int c = 0; c < 6; c++) {
					int i = g * 6 + c;
					// the shader's quad is twice the glyph (room for bold/outline/shadow); the glyph is its first half
					xyz[i * 3] = x + w / 2f * GLYPH_MESH[c][0];
					xyz[i * 3 + 1] = y + h / 2f * GLYPH_MESH[c][1];
					uv[i * 2] = (u + GLYPH_MESH[c][0] * w) / 256f;
					uv[i * 2 + 1] = (v + GLYPH_MESH[c][1] * h) / 256f;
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

	private static int multiply(int a, int b) {
		int out = 0;
		for (int shift = 0; shift < 32; shift += 8) {
			int x = (a >>> shift) & 0xFF, y = (b >>> shift) & 0xFF;
			out |= ((x * y + 127) / 255) << shift;
		}
		return out;
	}

}
