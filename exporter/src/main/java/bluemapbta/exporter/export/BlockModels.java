package bluemapbta.exporter.export;

import bluemapbta.exporter.export.PackExporter.BlockExport;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.block.color.BlockColor;
import net.minecraft.client.render.block.color.BlockColorCustom;
import net.minecraft.client.render.block.color.BlockColorDispatcher;
import net.minecraft.client.render.block.color.BlockColorLeavesOak;
import net.minecraft.client.render.block.color.BlockColorTallGrass;
import net.minecraft.client.render.block.color.BlockColorWater;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.colorizer.ColorMap;
import net.minecraft.client.render.colorizer.Colorizer;
import net.minecraft.client.render.colorizer.Colorizers;
import net.minecraft.client.render.texturepack.TexturePack;
import net.minecraft.client.render.texture.stitcher.AtlasStitcher;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.collection.NamespaceID;
import net.minecraft.core.util.helper.Side;
import net.minecraft.core.world.Dimension;
import net.minecraft.core.world.WorldSource;
import net.minecraft.core.world.pos.TilePos;
import net.minecraft.core.world.pos.TilePosc;
import net.minecraft.core.world.season.Season;
import net.minecraft.core.world.season.Seasons;

import java.awt.image.BufferedImage;
import java.util.*;

/**
 * Block models, tints and ambient occlusion: renders a block into faces (with the plant offset removed), decides which
 * faces BTA tints and with what, whether the block shades its neighbours and is shaded by them, and builds the model
 * JSON (quads) for them. Also copies the used textures and colour maps out of the game. Main thread only.
 */
final class BlockModels {

	private static final int WHITE = 0xFFFFFF;
	private static final double EPSILON = 1e-4;

	private final AtlasStitcher atlas = TextureRegistry.worldAtlas;
	final RecordingTessellator tess = new RecordingTessellator();
	final FakeWorld world = new FakeWorld();
	private final BlockColorDispatcher colors = BlockColorDispatcher.getInstance();
	private final IconIndex icons;
	private final Set<IconCoordinate> atlasIcons = new HashSet<>(atlas.iconMap.values());

	/** Atlas icons whose colour layer is written as a texture. */
	final Set<IconCoordinate> usedIcons = new LinkedHashSet<>();
	/** Icons whose tint mask only covers part of the texture: written a second time as a tinted overlay. */
	private final Set<IconCoordinate> overlayIcons = new LinkedHashSet<>();
	/** Textures with partly transparent pixels used by blocks BTA draws in its opaque pass (written as solid copies). */
	private final Set<IconCoordinate> solidIcons = new LinkedHashSet<>();
	private final Map<IconCoordinate, Boolean> partialAlpha = new HashMap<>();
	/** BTA's alpha test in the opaque pass ({@code GLRenderer}'s default 0.1): fainter pixels aren't drawn. */
	private static final int ALPHA_TEST = 26;
	private final Map<IconCoordinate, MaskCoverage> maskCoverage = new HashMap<>();
	private final List<String> warnings;
	private final Map<String, BufferedImage> images;

	/**
	 * @param warnings export warnings
	 * @param images   pack images by zip path; the used textures and colour maps are added here
	 */
	BlockModels(List<String> warnings, Map<String, BufferedImage> images) {
		this.warnings = warnings;
		this.images = images;
		this.icons = new IconIndex(atlas);
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Blocks

	/**
	 * A face as BlueMap will render it: corners in model units (0-16), texture UVs in texture units (0-16).
	 * {@code tinted}: BTA colours this face with the block's colour (see {@link #renderPrepared}).
	 */
	record Face(double[][] corners, IconCoordinate icon, double[][] uvs, int vertexColor, Side side, boolean tinted) {}

	/** Identifies a render exactly: corners, UVs, texture, vertex colour of each face, and the other model inputs. */
	static String renderKey(List<Face> faces, int[] tints, IconCoordinate particle, boolean ao) {
		StringBuilder key = new StringBuilder(faces.size() * 64);
		key.append(ao).append('|').append(particle == null ? "-" : particle.namespaceId).append('|');
		for (int i = 0; i < faces.size(); i++) {
			Face f = faces.get(i);
			key.append(f.icon().namespaceId).append(tints[i] >= 0 ? '+' : '-').append(f.vertexColor()).append(':');
			for (int j = 0; j < 4; j++) {
				key.append(f.corners()[j][0]).append(',').append(f.corners()[j][1]).append(',').append(f.corners()[j][2])
						.append(',').append(f.uvs()[j][0]).append(',').append(f.uvs()[j][1]).append(';');
			}
		}
		return key.toString();
	}

	/** The meta value's tint (the first tinted face's); warns if faces have different tints, like {@link #modelIndex}. */
	int recordedTint(Block<?> block, int meta, int[] tints) {
		int tint = -1;
		for (int faceTint : tints) {
			if (faceTint < 0) continue;
			if (tint >= 0 && tint != faceTint) {
				warnings.add(block.namespaceId() + " meta " + meta + ": several tint colours, using " + hex(tint));
			}
			if (tint < 0) tint = faceTint;
		}
		return tint;
	}

	/**
	 * Converts rendered faces to a model and returns its index in the block's model list (identical models are
	 * shared). With {@code recordTint}, the tint is stored as the meta value's tint.
	 */
	int modelIndex(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces, boolean recordTint) {
		return modelIndex(export, block, model, meta, faces, recordTint, null);
	}

	/** As above; {@code knownTints}: the faces' tints if already known (same order as {@code faces}). */
	int modelIndex(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces, boolean recordTint,
				   int[] knownTints) {
		return modelIndex(export, block, model, meta, faces, recordTint, knownTints, null);
	}

	/** As above; {@code extraQuads}: model quads to add (a tile entity's recorded look), or null. */
	int modelIndex(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces, boolean recordTint,
				   int[] knownTints, JsonArray extraQuads) {
		BlockColor blockColor = export.blockColor;
		Map<String, Integer> modelIndex = export.modelIndex;
		int light = Blocks.lightEmission[block.id()];
		{
			int[] tints = knownTints;
			if (tints == null) {
				tints = new int[faces.size()];
				for (int i = 0; i < tints.length; i++) tints[i] = faceTint(faces.get(i), blockColor, model, meta);
			}
			JsonArray quads = new JsonArray();
			boolean opaquePass = model.renderLayer() == 0;
			int[] blockTints = blockTints(faces, tints, blockColor);
			for (int i = 0; i < faces.size(); i++) {
				// a colour the model gives this face itself (vertex colour: redstone power, a mod's hand-made shading)
				// is the face's own; the block's tint is for colours that come from the block colour (painted, biome)
				int own = ownColor(faces.get(i), tints[i], blockColor);
				addQuads(quads, faces.get(i), own < 0 && tints[i] >= 0, light, opaquePass, own);
			}
			if (extraQuads != null) quads.addAll(extraQuads);
			if (recordTint) export.tintByMeta[meta] = recordedTint(block, meta, blockTints);

			JsonObject modelJson = new JsonObject();
			JsonObject textures = new JsonObject();
			IconCoordinate particle = particleTexture(model, meta, faces);
			if (particle != null) textures.addProperty("particle", texturePath(particle));
			modelJson.add("textures", textures);
			if (!receivesAmbientOcclusion(block, model, meta)) modelJson.addProperty("ambientocclusion", false);
			modelJson.add("quads", quads);
			String text = PackExporter.GSON.toJson(modelJson);
			Integer index = modelIndex.get(text);
			if (index == null) {
				index = export.models.size();
				export.models.add(text);
				modelIndex.put(text, index);
			}
			return index;
		}
	}

	/**
	 * Tints of colorizer-based blocks (grass, leaves, water, ...): BTA loads its colormaps per dimension and season
	 * when a world loads, and the export may run at the title screen or in any world and season. So the summer
	 * overworld colormap is loaded here (the same file {@code Colorizer.setup} would pick) and sampled at the fake
	 * world's temperature and humidity; the game's own colorizers are never changed. It only decides which faces
	 * are tinted: the map colours these blocks with {@code @bta:} colours (climate and season).
	 */
	private final Map<Colorizer, Integer> summerColors = new HashMap<>();
	private int summerColor(Colorizer colorizer) {
		return summerColors.computeIfAbsent(colorizer, c -> {
			for (String file : List.of("overworld_summer", "default")) {
				String path = "/assets/minecraft/textures/colormap/" + c.name + "/" + file + ".png";
				TexturePack pack = Colorizers.findTexturePackWithFile(Colorizers.mc, path);
				if (pack == null) continue;
				ColorMap map = Colorizers.loadColorData(pack, path);
				if (map == null) continue;
				return map.getColor(FakeWorld.TEMPERATURE, FakeWorld.HUMIDITY) & WHITE;
			}
			warnings.add("no colormap for " + c.name);
			return -1;
		});
	}

	/** Colorizers some block is coloured with: their colour maps go into the pack. */
	private final Set<Colorizer> usedColorizers = new LinkedHashSet<>();

	/**
	 * The map's colour function for colorizer blocks ({@code @bta:<colorizer>[/<noise>]}): BlueMap colours them from
	 * the block's climate and the world's current season, like BTA. Null for other blocks (fixed colours).
	 */
	String colorFunction(BlockColor blockColor) {
		if (!(blockColor instanceof BlockColorCustom custom)) return null;
		if (blockColor instanceof BlockColorTallGrass) { // always the grass colour map, plus BTA's per-block noise
			usedColorizers.add(Colorizers.grass);
			return "@bta:" + Colorizers.grass.name + "/tallgrass";
		}
		usedColorizers.add(custom.colorizer);
		if (blockColor instanceof BlockColorLeavesOak) return "@bta:" + custom.colorizer.name + "/fall_leaves";
		return "@bta:" + custom.colorizer.name;
	}

	/**
	 * The colour maps of the used colorizers, as BTA finds them (the first texture pack that has the file): one per
	 * season, dimension and special world type, and the default. BlueMap picks one by the world it renders.
	 */
	void addColormapWork(Deque<Runnable> work) {
		Set<String> files = new LinkedHashSet<>(List.of("default", "hell", "winter"));
		for (Dimension dimension : Dimension.getDimensionList().values()) {
			files.add(dimension.languageKey.replace('.', '_').toLowerCase(Locale.ROOT));
		}
		for (Season season : Seasons.getAllSeasons()) {
			if (season != Seasons.NULL) files.add(season.getId().replace('.', '_').toLowerCase(Locale.ROOT));
		}
		for (Colorizer colorizer : usedColorizers) {
			for (String file : files) {
				work.add(() -> {
					String path = "/assets/minecraft/textures/colormap/" + colorizer.name + "/" + file + ".png";
					TexturePack pack = Colorizers.findTexturePackWithFile(Colorizers.mc, path);
					if (pack == null) return;
					ColorMap map = Colorizers.loadColorData(pack, path);
					if (map == null) return;
					BufferedImage image = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
					image.setRGB(0, 0, 256, 256, map.buffer, 0, 256);
					images.put("assets/minecraft/textures/colormap/" + colorizer.name + "/" + file + ".png", image);
				});
			}
		}
	}

	/**
	 * How strongly the block shades the corners of its neighbours' faces, BTA's own value (1 for opaque cubes, 0.8
	 * for leaves with Tree Shadows on, 0 for glass, ...): {@code occluding}, and {@code occlusionStrength} if partial.
	 */
	void addOcclusion(JsonObject props, Block<?> block) {
		world.clear();
		world.set(PackExporter.POSITIONS[0][0], PackExporter.POSITIONS[0][1], PackExporter.POSITIONS[0][2], block, 0);
		float strength = block.getAmbientOcclusionStrength(world, new TilePos(PackExporter.POSITIONS[0][0], PackExporter.POSITIONS[0][1], PackExporter.POSITIONS[0][2]));
		props.addProperty("occluding", strength > 0);
		if (strength > 0 && strength < 1) props.addProperty("occlusionStrength", strength);
	}

	/** The edge neighbours of a block: shading corners without covering (and hiding) any face. */
	private static final int[][] EDGE_NEIGHBOURS = {
			{1, 1, 0}, {-1, 1, 0}, {1, -1, 0}, {-1, -1, 0}, {1, 0, 1}, {-1, 0, 1},
			{1, 0, -1}, {-1, 0, -1}, {0, 1, 1}, {0, -1, 1}, {0, 1, -1}, {0, -1, -1}};
	private final FakeWorld aoAlone = new FakeWorld(), aoShaded = new FakeWorld();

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
		for (int[] d : EDGE_NEIGHBOURS) aoShaded.set(at[0] + d[0], at[1] + d[1], at[2] + d[2], Blocks.STONE, 0);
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
		BlockModels.render(model, tess, in, new TilePos(at[0], at[1], at[2]));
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

	/** BTA's own particle texture for the block (deterministic, unlike the order BTA draws faces in). */
	IconCoordinate particleTexture(BlockModel<?> model, int meta, List<Face> faces) {
		try {
			IconCoordinate particle = model.getParticleTexture(Side.TOP, meta);
			if (particle != null && atlasIcons.contains(particle)) {
				usedIcons.add(particle);
				return particle;
			}
		} catch (RuntimeException ignored) {}
		// the highest face (ties: by texture name), not the first drawn: some models draw their faces in a different
		// order each time (a Signal Industries bonsai), which would change the pack's content hash
		Face best = null;
		double bestY = 0;
		String bestName = null;
		for (Face face : faces) {
			if (face.icon() == null) continue;
			double y = 0;
			for (double[] c : face.corners()) y += c[1] / 4;
			String name = texturePath(face.icon());
			if (best == null || y > bestY || (y == bestY && name.compareTo(bestName) < 0)) {
				best = face;
				bestY = y;
				bestName = name;
			}
		}
		return best == null ? null : best.icon();
	}

	/** Renders one block alone (surrounded by air) and returns its faces, relative to the block. */
	List<Face> render(Block<?> block, BlockModel<?> model, int meta, int[] at, boolean sameBlockEast) {
		world.clear();
		world.set(at[0], at[1], at[2], block, meta);
		if (sameBlockEast) world.set(at[0] + 1, at[1], at[2], block, meta);
		return renderPrepared(model, at);
	}

	/** As {@link #render}, with this tile entity (e.g. holding saved data) at the block's position. */
	List<Face> renderWith(Block<?> block, BlockModel<?> model, int meta, int[] at, net.minecraft.core.block.entity.TileEntity tileEntity) {
		world.clear();
		world.set(at[0], at[1], at[2], block, meta);
		world.setTileEntity(at[0], at[1], at[2], tileEntity);
		return renderPrepared(model, at);
	}

	/** Draws a block model; a model that leaves GLRenderer frames pushed (e.g. throwing halfway) has them popped. */
	static void render(BlockModel<?> model, net.minecraft.client.render.tessellator.TessellatorGeneral tess,
					   net.minecraft.core.world.WorldSource world, TilePos pos) {
		int frames = BlockEntityRecorder.frameDepth();
		try {
			model.render(tess, world, pos);
		} finally {
			if (frames >= 0 && BlockEntityRecorder.frameDepth() != frames) BlockEntityRecorder.restoreFrames(frames);
		}
	}

	/** Renders the block at {@code at} in the world as it is set up (the block and any neighbours). */
	List<Face> renderPrepared(BlockModel<?> model, int[] at) {
		TilePos pos = new TilePos(at[0], at[1], at[2]);
		tess.reset();
		BlockModels.render(model, tess, world, pos);
		List<RecordingTessellator.Vertex> vertices = new ArrayList<>(tess.vertices());

		// Which faces BTA colours: draw again with a marker colour as the block's colour. (Asking the model is
		// unreliable, and at the title screen BTA's colorizers give white.) Faces a model colours by itself (e.g.
		// redstone power) show up as non-white in the normal render.
		List<RecordingTessellator.Vertex> marked = null;
		Block<?> block = model.block;
		if (colors.hasDispatch(block)) {
			BlockColor original = colors.getDispatch(block);
			colors.addDispatch(block, MARKER_COLOR);
			try {
				tess.reset();
				BlockModels.render(model, tess, world, pos);
				if (tess.vertices().size() == vertices.size()) marked = new ArrayList<>(tess.vertices());
			} finally {
				colors.addDispatch(block, original);
			}
		}

		List<Face> faces = new ArrayList<>(vertices.size() / 4);
		for (int i = 0; i + 3 < vertices.size(); i += 4) {
			List<RecordingTessellator.Vertex> q = vertices.subList(i, i + 4);
			double cu = 0, cv = 0;
			for (RecordingTessellator.Vertex v : q) { cu += v.u() / 4; cv += v.v() / 4; }
			IconCoordinate icon = icons.find(cu, cv);
			if (icon == null) continue;

			double[][] corners = new double[4][];
			double[][] uvs = new double[4][];
			for (int j = 0; j < 4; j++) {
				RecordingTessellator.Vertex v = q.get(j);
				corners[j] = new double[] {(v.x() - at[0]) * 16, (v.y() - at[1]) * 16, (v.z() - at[2]) * 16};
				uvs[j] = new double[] {
						(v.u() - icon.getIconUMin()) / icon.getIconUSize() * 16,
						(v.v() - icon.getIconVMin()) / icon.getIconVSize() * 16
				};
			}

			// BlueMap shows a face from the side where its corners run counter-clockwise; BTA's normal is the truth.
			RecordingTessellator.Vertex first = q.get(0);
			double[] n = normal(corners);
			if (first.hasNormal() && n[0] * first.nx() + n[1] * first.ny() + n[2] * first.nz() < 0) {
				Collections.reverse(Arrays.asList(corners));
				Collections.reverse(Arrays.asList(uvs));
				n = normal(corners);
			}

			int color = averageColor(q);
			boolean tinted = (color & WHITE) != WHITE || marked != null && isMarker(averageColor(marked.subList(i, i + 4)));
			faces.add(new Face(corners, icon, uvs, color, side(n), tinted));
		}
		return faces;
	}

	/**
	 * Detects BTA's position-dependent offset: returns the offset (model units) of the render at the first position,
	 * or null if the block's faces don't move with the position.
	 */
	double[] positionOffset(Block<?> block, BlockModel<?> model, int meta, List<Face> atFirst) {
		if (atFirst.isEmpty()) return null;
		double[] expected0 = btaOffset(PackExporter.POSITIONS[0]);
		for (int p = 1; p < PackExporter.POSITIONS.length; p++) {
			List<Face> other = render(block, model, meta, PackExporter.POSITIONS[p], false);
			double[] delta = translation(atFirst, other);
			if (delta == null) return null; // not a pure translation: leave as rendered
			if (Math.abs(delta[0]) < EPSILON && Math.abs(delta[1]) < EPSILON && Math.abs(delta[2]) < EPSILON) return null;

			double[] expected = btaOffset(PackExporter.POSITIONS[p]);
			if (Math.abs(delta[0] - (expected[0] - expected0[0])) > 0.01 ||
					Math.abs(delta[2] - (expected[2] - expected0[2])) > 0.01) {
				warnings.add(block.namespaceId() + " meta " + meta + ": moves with its position in an unknown way, exported as rendered");
				return null;
			}
		}
		// BTA's vertical offset only ever moves plants down (y factor unknown, measured): use the first pair
		List<Face> second = render(block, model, meta, PackExporter.POSITIONS[1], false);
		double[] delta = translation(atFirst, second);
		double[] expected1 = btaOffset(PackExporter.POSITIONS[1]);
		double dyUnit = expected1[1] - expected0[1];
		double yScale = Math.abs(dyUnit) < EPSILON || delta == null ? 0 : delta[1] / dyUnit;
		return new double[] {expected0[0], expected0[1] * yScale, expected0[2]};
	}

	/**
	 * BTA's plant offset in model units, the same hash as BTA's shifted block models. The y component is the
	 * unscaled factor (range -1..0); {@link #positionOffset} measures its scale.
	 */
	private static double[] btaOffset(int[] at) {
		long seed = (long) at[0] * 3129871L ^ (long) at[2] * 116129781L ^ (long) at[1];
		seed = seed * seed * 42317861L + seed * 11L;
		double dx = (((seed >> 16) & 15L) / 15.0 - 0.5) * 0.5;
		double dy = ((seed >> 20) & 15L) / 15.0 - 1.0;
		double dz = (((seed >> 24) & 15L) / 15.0 - 0.5) * 0.5;
		return new double[] {dx * 16, dy * 16, dz * 16};
	}

	/** If {@code b} equals {@code a} moved by one common vector (model units), returns that vector, else null. */
	private static double[] translation(List<Face> a, List<Face> b) {
		if (a.size() != b.size()) return null;
		if (a.isEmpty()) return new double[3];
		double[] d = {
				b.get(0).corners[0][0] - a.get(0).corners[0][0],
				b.get(0).corners[0][1] - a.get(0).corners[0][1],
				b.get(0).corners[0][2] - a.get(0).corners[0][2]
		};
		for (int i = 0; i < a.size(); i++) {
			Face fa = a.get(i), fb = b.get(i);
			if (fa.icon != fb.icon) return null;
			for (int j = 0; j < 4; j++) {
				for (int k = 0; k < 3; k++) {
					if (Math.abs(fb.corners[j][k] - fa.corners[j][k] - d[k]) > 0.01) return null;
				}
				if (Math.abs(fb.uvs[j][0] - fa.uvs[j][0]) > 0.01 || Math.abs(fb.uvs[j][1] - fa.uvs[j][1]) > 0.01) return null;
			}
		}
		return d;
	}

	static List<Face> translate(List<Face> faces, double dx, double dy, double dz) {
		List<Face> moved = new ArrayList<>(faces.size());
		for (Face f : faces) {
			double[][] corners = new double[4][];
			for (int j = 0; j < 4; j++) corners[j] = new double[] {f.corners[j][0] + dx, f.corners[j][1] + dy, f.corners[j][2] + dz};
			moved.add(new Face(corners, f.icon, f.uvs, f.vertexColor, f.side, f.tinted));
		}
		return moved;
	}

	/** True if the block hides its east face against the same block, without being a full opaque cube. */
	boolean cullsIdentical(Block<?> block, BlockModel<?> model) {
		if (block.isSolidRender()) return false; // culls everything anyway (decided from the model)
		long alone = render(block, model, 0, PackExporter.POSITIONS[0], false).stream().filter(f -> f.side == Side.EAST).count();
		long paired = render(block, model, 0, PackExporter.POSITIONS[0], true).stream().filter(f -> f.side == Side.EAST).count();
		return paired < alone;
	}

	/**
	 * The face's tint (RGB) or -1. Only faces BTA colours ({@link Face#tinted}) get one, and like BTA, only where the
	 * texture's tint mask allows.
	 * <ul>
	 * <li>Colorizer blocks (grass, leaves, water): the summer colour from {@link #summerColor}. The recorded colour
	 * isn't used: it is whatever season the game's colorizers are in right now, or white at the title screen.</li>
	 * <li>Other blocks: the recorded vertex colour (e.g. redstone power), else BTA's block colour.</li>
	 * </ul>
	 */
	int faceTint(Face face, BlockColor blockColor, BlockModel<?> model, int meta) {
		if (mask(face.icon) == MaskCoverage.NONE) return -1;
		int vertex = face.vertexColor & WHITE;

		// BTA only colours water by climate with the Biome Water video setting on; the export follows the player's
		if (blockColor instanceof BlockColorWater && !GameSettings.BIOME_WATER.value) return -1;
		if (!face.tinted) return -1;
		if (blockColor instanceof BlockColorCustom custom) return summerColor(custom.colorizer);

		if (vertex != WHITE) return vertex;
		if (blockColor == null) return -1;
		TilePos pos = new TilePos(PackExporter.POSITIONS[0][0], PackExporter.POSITIONS[0][1], PackExporter.POSITIONS[0][2]);
		world.clear();
		world.set(pos.x(), pos.y(), pos.z(), model.block, meta);
		int color = blockColor.getWorldColor(world, pos, 0) & WHITE;
		return color == WHITE ? -1 : color;
	}

	/** A colour no block uses, given as the block's colour while finding out which faces BTA colours. */
	private static final int MARKER = 0xFE01FD;
	private static final BlockColor MARKER_COLOR = new BlockColor() {
		@Override public int getFallbackColor(int meta, int tintIndex) { return MARKER; }
		@Override public int getWorldColor(WorldSource source, TilePosc tilePos, int tintIndex) { return MARKER; }
	};

	/** The marker colour, possibly darkened by BTA's shading (old-style models multiply it in). */
	private static boolean isMarker(int rgb) {
		int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
		return r > 32 && g <= 4 && Math.abs(r - b) <= 4;
	}

	/**
	 * The face's own colour (RGB), or -1: a tint that is the face's vertex colour, not the block colour's. Models give
	 * faces a colour themselves (redstone dust's power, a mod's shading drawn as colour, e.g. Quite Better's pedestal
	 * with two greys); per face, any number of them work.
	 */
	/** The faces' tints without their own colours (see {@link #ownColor}): what the block's tint is made from. */
	int[] blockTints(List<Face> faces, int[] tints, BlockColor blockColor) {
		int[] out = tints.clone();
		for (int i = 0; i < out.length; i++) if (ownColor(faces.get(i), tints[i], blockColor) >= 0) out[i] = -1;
		return out;
	}

	private int ownColor(Face face, int tint, BlockColor blockColor) {
		if (tint < 0 || blockColor instanceof BlockColorCustom) return -1;
		int vertex = face.vertexColor & WHITE;
		return vertex != WHITE && vertex == tint ? vertex : -1;
	}

	/**
	 * Adds the face as one quad, or as an uncoloured base plus a coloured overlay where the tint mask is partial (BTA
	 * colours only the masked pixels). Coloured by the block's tint ({@code tinted}) or its own colour ({@code own}).
	 */
	private void addQuads(JsonArray quads, Face face, boolean tinted, int light, boolean opaquePass, int own) {
		usedIcons.add(face.icon);
		String texture = texturePath(face.icon, opaquePass);
		boolean coloured = tinted || own >= 0;
		if (coloured && mask(face.icon) == MaskCoverage.PARTIAL) {
			quads.add(quad(face, texture, false, light, -1));
			overlayIcons.add(face.icon);
			quads.add(quad(face, overlayPath(face.icon), tinted, light, own));
		} else {
			quads.add(quad(face, texture, tinted, light, own));
		}
	}

	/**
	 * The texture's name for a block drawn in BTA's opaque pass ({@code opaquePass}: render layer 0) or blended one.
	 * The opaque pass doesn't blend: a pixel is drawn fully or (under the alpha test) not at all, so a texture with
	 * partly transparent pixels (e.g. Signal Industries' fluids) gets a solid copy; BlueMap would blend it.
	 */
	String texturePath(IconCoordinate icon, boolean opaquePass) {
		if (!opaquePass || !hasPartialAlpha(icon)) return texturePath(icon);
		solidIcons.add(icon);
		return PackExporter.NAMESPACE + ":block/solid/" + icon.namespaceId.namespace() + "/" + icon.namespaceId.value();
	}

	private boolean hasPartialAlpha(IconCoordinate icon) {
		return partialAlpha.computeIfAbsent(icon, i -> {
			BufferedImage color = atlas.layerImageMap.get("color");
			if (color == null) return false;
			for (int x = 0; x < i.width; x++) {
				for (int y = 0; y < i.height; y++) {
					int a = color.getRGB(i.iconX + x, i.iconY + y) >>> 24;
					if (a != 0 && a != 255) return true;
				}
			}
			return false;
		});
	}

	private JsonObject quad(Face face, String texture, boolean tinted, int light, int own) {
		JsonObject quad = new JsonObject();
		JsonArray vertices = new JsonArray();
		for (int j = 0; j < 4; j++) {
			JsonArray v = new JsonArray();
			v.add(round(face.corners[j][0]));
			v.add(round(face.corners[j][1]));
			v.add(round(face.corners[j][2]));
			v.add(round(face.uvs[j][0]));
			v.add(round(face.uvs[j][1]));
			vertices.add(v);
		}
		quad.add("vertices", vertices);
		quad.addProperty("texture", texture);
		String cullface = cullface(face);
		if (cullface != null) quad.addProperty("cullface", cullface);
		if (tinted) quad.addProperty("tintindex", 0);
		if (own >= 0) quad.addProperty("color", hex(own));
		if (light > 0) quad.addProperty("light", light);
		return quad;
	}

	/** Faces lying on the block boundary and facing out are hidden by a culling neighbour, as BTA does. */
	private static String cullface(Face face) {
		int axis;
		double plane;
		String name;
		if (face.side == Side.posX) { axis = 0; plane = 16; name = "east"; }
		else if (face.side == Side.negX) { axis = 0; plane = 0; name = "west"; }
		else if (face.side == Side.posY) { axis = 1; plane = 16; name = "up"; }
		else if (face.side == Side.negY) { axis = 1; plane = 0; name = "down"; }
		else if (face.side == Side.posZ) { axis = 2; plane = 16; name = "south"; }
		else { axis = 2; plane = 0; name = "north"; }
		for (double[] corner : face.corners) {
			if (Math.abs(corner[axis] - plane) > 0.01) return null;
		}
		return name;
	}

	private static double[] normal(double[][] c) {
		double e1x = c[1][0] - c[0][0], e1y = c[1][1] - c[0][1], e1z = c[1][2] - c[0][2];
		double e2x = c[2][0] - c[0][0], e2y = c[2][1] - c[0][1], e2z = c[2][2] - c[0][2];
		return new double[] {e1y * e2z - e1z * e2y, e1z * e2x - e1x * e2z, e1x * e2y - e1y * e2x};
	}

	private static Side side(double[] n) {
		double ax = Math.abs(n[0]), ay = Math.abs(n[1]), az = Math.abs(n[2]);
		if (ay >= ax && ay >= az) return n[1] >= 0 ? Side.posY : Side.negY;
		if (ax >= az) return n[0] >= 0 ? Side.posX : Side.negX;
		return n[2] >= 0 ? Side.posZ : Side.negZ;
	}

	private static int averageColor(List<RecordingTessellator.Vertex> q) {
		int r = 0, g = 0, b = 0;
		for (RecordingTessellator.Vertex v : q) {
			r += (v.color() >> 16) & 0xFF;
			g += (v.color() >> 8) & 0xFF;
			b += v.color() & 0xFF;
		}
		return (r / 4) << 16 | (g / 4) << 8 | (b / 4);
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Textures

	private enum MaskCoverage { NONE, PARTIAL, FULL }

	/** How much of the texture BTA tints: the {@code maskColor} atlas layer is white where the tint applies. */
	private MaskCoverage mask(IconCoordinate icon) {
		return maskCoverage.computeIfAbsent(icon, i -> {
			BufferedImage mask = atlas.layerImageMap.get("maskColor");
			if (mask == null) return MaskCoverage.FULL;
			int tinted = 0, total = i.width * i.height;
			for (int x = 0; x < i.width; x++) {
				for (int y = 0; y < i.height; y++) {
					if (isMasked(mask.getRGB(i.iconX + x, i.iconY + y))) tinted++;
				}
			}
			return tinted == 0 ? MaskCoverage.NONE : tinted == total ? MaskCoverage.FULL : MaskCoverage.PARTIAL;
		});
	}

	private static boolean isMasked(int argb) {
		return ((argb >> 16) & 0xFF) > 127;
	}

	static String texturePath(IconCoordinate icon) {
		return icon.namespaceId.toString();
	}

	private static String overlayPath(IconCoordinate icon) {
		// under block/: BlueMap's block atlas only loads textures from there
		return PackExporter.NAMESPACE + ":block/tint_overlay/" + icon.namespaceId.namespace() + "/" + icon.namespaceId.value();
	}

	/** Copies every used texture (and tint overlay) out of the atlas, so the writer thread doesn't touch it. */
	void addTextureWork(Deque<Runnable> work) {
		BufferedImage color = atlas.layerImageMap.get("color");
		BufferedImage mask = atlas.layerImageMap.get("maskColor");
		if (color == null) {
			warnings.add("BTA's block atlas has no colour layer; no textures written");
			return;
		}
		for (IconCoordinate icon : usedIcons) work.add(() -> {
			NamespaceID id = icon.namespaceId;
			BufferedImage image = new BufferedImage(icon.width, icon.height, BufferedImage.TYPE_INT_ARGB);
			BufferedImage overlay = overlayIcons.contains(icon) && mask != null
					? new BufferedImage(icon.width, icon.height, BufferedImage.TYPE_INT_ARGB) : null;
			for (int x = 0; x < icon.width; x++) {
				for (int y = 0; y < icon.height; y++) {
					int argb = color.getRGB(icon.iconX + x, icon.iconY + y);
					image.setRGB(x, y, argb);
					if (overlay != null && isMasked(mask.getRGB(icon.iconX + x, icon.iconY + y))) overlay.setRGB(x, y, argb);
				}
			}
			images.put("assets/" + id.namespace() + "/textures/" + id.value() + ".png", image);
			if (solidIcons.contains(icon)) {
				BufferedImage solid = new BufferedImage(icon.width, icon.height, BufferedImage.TYPE_INT_ARGB);
				for (int x = 0; x < icon.width; x++) {
					for (int y = 0; y < icon.height; y++) {
						int argb = image.getRGB(x, y);
						solid.setRGB(x, y, (argb >>> 24) >= ALPHA_TEST ? argb | 0xFF000000 : 0);
					}
				}
				images.put("assets/" + PackExporter.NAMESPACE + "/textures/block/solid/" + id.namespace() + "/" + id.value() + ".png", solid);
			}
			if (overlay != null)
				images.put("assets/" + PackExporter.NAMESPACE + "/textures/block/tint_overlay/" + id.namespace() + "/" + id.value() + ".png", overlay);
		});
	}

	/** Finds the atlas icon that contains a UV coordinate. */
	private static final class IconIndex {
		private static final int CELL = 16;
		private final Map<Long, List<IconCoordinate>> cells = new HashMap<>();
		private final int width, height;

		IconIndex(AtlasStitcher atlas) {
			width = atlas.getAtlasWidth();
			height = atlas.getAtlasHeight();
			for (IconCoordinate icon : atlas.iconMap.values()) {
				for (int cx = icon.iconX / CELL; cx <= (icon.iconX + icon.width - 1) / CELL; cx++) {
					for (int cy = icon.iconY / CELL; cy <= (icon.iconY + icon.height - 1) / CELL; cy++) {
						cells.computeIfAbsent((long) cx << 32 | cy, k -> new ArrayList<>(1)).add(icon);
					}
				}
			}
		}

		IconCoordinate find(double u, double v) {
			int px = (int) Math.floor(u * width), py = (int) Math.floor(v * height);
			List<IconCoordinate> candidates = cells.get((long) (px / CELL) << 32 | (py / CELL));
			if (candidates == null) return null;
			for (IconCoordinate icon : candidates) {
				if (px >= icon.iconX && px < icon.iconX + icon.width && py >= icon.iconY && py < icon.iconY + icon.height)
					return icon;
			}
			return null;
		}
	}

	static double round(double d) {
		return Math.round(d * 1000) / 1000.0;
	}

	static String hex(int rgb) {
		return String.format("#%06x", rgb & WHITE);
	}

}
