package bluemapbta.exporter.export;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.nbt.tags.CompoundTag;
import net.minecraft.client.Minecraft;
import net.minecraft.client.render.TileEntityRenderDispatcher;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.State;
import net.minecraft.client.render.texture.stitcher.AtlasStitcher;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.world.WorldClient;
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.entity.TileEntity;
import net.minecraft.core.block.motion.CarriedBlock;
import net.minecraft.core.entity.Entity;
import net.minecraft.core.entity.EntityItem;
import net.minecraft.core.world.pos.TilePos;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.*;

/**
 * The look of blocks drawn by a tile entity renderer (signs, flags, statues, ...): BTA's own renderer draws a fake
 * tile entity for the block and meta while {@link BlockEntityRecorder} records it (layer 1 of the block entity
 * design: the default look, no saved data). Works for any renderer that draws through BTA's entity models, shader
 * tessellator or font, so mod tile entities are covered too. Textures are copied into the pack under
 * {@code bluemap-bta:block/te/...} (BlueMap's block atlas only loads textures from {@code block/}).
 * Main thread only.
 */
final class BlockEntityLooks {

	private final Map<String, BufferedImage> images;
	private final List<String> warnings;
	/** Pack texture key by recorded texture (name + GL id), null if it couldn't be read. */
	private final Map<String, String> textureKeys = new HashMap<>();
	private Entity holder;

	/**
	 * @param images   pack images by zip path; recorded textures are added here
	 * @param warnings export warnings
	 */
	BlockEntityLooks(Map<String, BufferedImage> images, List<String> warnings) {
		this.images = images;
		this.warnings = warnings;
	}

	// -----------------------------------------------------------------------------------------------------------------
	// Layer 2: saved fields that change the look

	/** A value of a saved field: its text as the map reads it, and how to save it ({@code selector}: see addSavedElement). */
	record Value(String text, java.util.function.Consumer<CompoundTag> save, String selector) {
		Value(String text, java.util.function.Consumer<CompoundTag> save) {
			this(text, save, null);
		}
	}

	/** No value saved (an empty slot): the map's default when the path finds nothing. */
	static final Value NONE = new Value("none", tag -> {});

	/** A saved field that changes the look; {@code path} is its key in the saved data (see BtaBlockEntityRules). */
	record Field(String property, String path, String defaultValue, List<Value> values) {}

	/**
	 * The saved fields of the block's tile entity that change its look. Vanilla declarations for now (statue pose,
	 * spawner mob, sign picture); later also files mods can ship. The default is read from what BTA saves for a
	 * fresh tile entity.
	 */
	static List<Field> fields(Block<?> block) {
		if (block.entitySupplier == null) return List.of();
		TileEntity te = block.entitySupplier.get();
		CompoundTag fresh = new CompoundTag();
		try {
			te.writeAdditionalData(fresh);
		} catch (Throwable t) {
			// some tile entities need a world to save; their defaults fall back below
		}
		List<Field> fields = new ArrayList<>();
		if (te instanceof net.minecraft.core.block.entity.TileEntityStatue) {
			List<Value> values = new ArrayList<>();
			for (var pose : net.minecraft.core.block.entity.TileEntityStatue.Pose.values()) {
				addSaved(values, block, "Pose", t -> ((net.minecraft.core.block.entity.TileEntityStatue) t).setPose(pose));
			}
			fields.add(new Field("pose", "Pose", text(fresh, "Pose", "0"), values));
			// armour: one field per slot, the armour items (incl. quivers, skates) that go there
			for (var shape : net.minecraft.core.enums.HumanArmorShape.values()) {
				List<Value> armour = new ArrayList<>();
				armour.add(NONE);
				for (var item : net.minecraft.core.item.Item.itemsList) {
					if (!(item instanceof net.minecraft.core.item.IArmorItem<?> a) || a.getArmorShape() != shape) continue;
					addSavedElement(armour, block, "Armor", "Slot", "id",
							t -> ((net.minecraft.core.block.entity.TileEntityStatue) t).setItemInArmorSlot(shape, new net.minecraft.core.item.ItemStack(item)));
				}
				String slot = armour.size() > 1 ? armour.get(1).selector() : null;
				if (slot != null) fields.add(new Field("armor" + shape.ordinal(), "Armor[Slot=" + slot + "].id", NONE.text(), armour));
			}
		} else if (te instanceof net.minecraft.core.block.entity.TileEntityFlowerJar) {
			// the plant: any block tagged as plantable in a jar (mods can add to the tag), with its data
			List<Value> values = new ArrayList<>();
			for (Block<?> plant : net.minecraft.core.block.Blocks.blockMap.values()) {
				if (!net.minecraft.core.block.Blocks.hasTag(plant, net.minecraft.core.block.tag.BlockTags.PLANTABLE_IN_JAR)) continue;
				// all of the data byte: stacked flowers keep their count in bits 5-6
				for (int data = 0; data < 256; data++) {
					int d = data;
					addSavedJoined(values, block, new String[] {"PlantedId", "PlantedData"}, t -> {
						var jar = (net.minecraft.core.block.entity.TileEntityFlowerJar) t;
						jar.flowerInPot = plant.id();
						jar.flowerData = d;
					});
				}
			}
			fields.add(new Field("plant", "PlantedId+PlantedData", "0/0", values));
		} else if (te instanceof net.minecraft.core.block.entity.TileEntityMeshGold) {
			// the filter item, with its damage only for items whose look depends on it
			List<Value> values = new ArrayList<>();
			values.add(NONE);
			for (var item : net.minecraft.core.item.Item.itemsList) {
				if (item == null) continue;
				for (int damage = 0; damage < (item.getHasSubtypes() ? 16 : 1); damage++) {
					int d = damage;
					addSavedJoined(values, block, new String[] {"item.id", "item.Damage"},
							t -> ((net.minecraft.core.block.entity.TileEntityMeshGold) t).filterItem = new net.minecraft.core.item.ItemStack(item, 1, d));
				}
			}
			fields.add(new Field("item", "item.id+item.Damage", NONE.text(), values));
		} else if (te instanceof net.minecraft.core.block.entity.TileEntityMobSpawner) {
			List<Value> values = new ArrayList<>();
			for (var entry : net.minecraft.core.entity.EntityDispatcher.getInstance().entries) {
				if (!net.minecraft.core.entity.Mob.class.isAssignableFrom(entry.entityClass)) continue;
				if (entry.factory instanceof net.minecraft.core.entity.factories.EntityDontUseFactory) continue; // can't be made
				String id = entry.namespaceID.toString();
				addSaved(values, block, "EntityId", t -> ((net.minecraft.core.block.entity.TileEntityMobSpawner) t).setMobId(id));
			}
			fields.add(new Field("mob", "EntityId", text(fresh, "EntityId", "minecraft:pig"), values));
		} else if (te instanceof net.minecraft.core.block.entity.TileEntitySign) {
			List<Value> values = new ArrayList<>();
			for (var picture : net.minecraft.core.enums.EnumSignPicture.values()) {
				addSaved(values, block, "Picture", t -> ((net.minecraft.core.block.entity.TileEntitySign) t).setPicture(picture));
			}
			fields.add(new Field("picture", "Picture", text(fresh, "Picture", "0"), values));
		}
		return fields;
	}

	/**
	 * A value as BTA saves it: a fresh tile entity is set up with {@code set} and saved by BTA's own code, so the
	 * value (and its NBT type) is exactly what BTA writes and reads back. Skipped if that fails.
	 */
	private static void addSaved(List<Value> values, Block<?> block, String key, java.util.function.Consumer<TileEntity> set) {
		addSaved(values, block, key, set, false);
	}

	/** As above; {@code compound}: the saved value is a compound (e.g. an item stack), its text is "compound". */
	private static void addSaved(List<Value> values, Block<?> block, String key, java.util.function.Consumer<TileEntity> set,
								 boolean compound) {
		try {
			TileEntity te = block.entitySupplier.get();
			te.worldObj = WorldEmpty.INSTANCE;
			te.tilePos = new TilePos(0, 0, 0);
			set.accept(te);
			CompoundTag saved = new CompoundTag();
			te.writeAdditionalData(saved);
			if (!saved.containsKey(key)) return;
			String text = compound ? "compound" : text(saved, key, null);
			if (text == null) return;
			com.mojang.nbt.tags.Tag<?> tag = saved.getTag(key);
			for (Value v : values) if (v.text().equals(text)) return;
			values.add(new Value(text, out -> out.put(key, tag)));
		} catch (Throwable t) {
			// can't be set up outside a world: left out (the map shows the default)
		}
	}

	/**
	 * A value saved as an element of a list (e.g. a statue's armour: {@code Armor} entries with {@code Slot} and
	 * {@code id}): BTA saves a fresh tile entity set up with {@code set}; the element's {@code valueKey} is the value,
	 * its {@code selectorKey} the selector (path {@code List[Selector=..].valueKey}). Saving adds the element to the
	 * list, so values of several such fields combine.
	 */
	private static void addSavedElement(List<Value> values, Block<?> block, String list, String selectorKey, String valueKey,
										java.util.function.Consumer<TileEntity> set) {
		try {
			TileEntity te = block.entitySupplier.get();
			te.worldObj = WorldEmpty.INSTANCE;
			te.tilePos = new TilePos(0, 0, 0);
			set.accept(te);
			CompoundTag saved = new CompoundTag();
			te.writeAdditionalData(saved);
			if (!saved.containsKey(list)) return;
			for (var element : saved.getList(list)) {
				if (!(element instanceof CompoundTag c) || !c.containsKey(valueKey) || !c.containsKey(selectorKey)) continue;
				String text = text(c, valueKey, null), selector = text(c, selectorKey, null);
				if (text == null || selector == null) continue;
				for (Value v : values) if (v.text().equals(text)) return;
				values.add(new Value(text, out -> {
					com.mojang.nbt.tags.ListTag tags = out.containsKey(list) ? out.getList(list) : new com.mojang.nbt.tags.ListTag();
					tags.addTag(c);
					out.put(list, tags);
				}, selector));
				return;
			}
		} catch (Throwable t) {
			// can't be set up outside a world: left out
		}
	}

	/**
	 * A value made of several saved values joined with {@code /} (paths like {@code item.id}: a key in a saved
	 * compound): BTA saves a fresh tile entity set up with {@code set}; saving the value writes everything BTA saved
	 * (so only for tile entities with one such field).
	 */
	private static void addSavedJoined(List<Value> values, Block<?> block, String[] paths, java.util.function.Consumer<TileEntity> set) {
		try {
			TileEntity te = block.entitySupplier.get();
			te.worldObj = WorldEmpty.INSTANCE;
			te.tilePos = new TilePos(0, 0, 0);
			set.accept(te);
			CompoundTag saved = new CompoundTag();
			te.writeAdditionalData(saved);
			StringBuilder text = new StringBuilder();
			for (String path : paths) {
				String[] segments = path.split("\\.");
				CompoundTag at = saved;
				for (int i = 0; i < segments.length - 1 && at != null; i++) {
					at = at.containsKey(segments[i]) && at.getTag(segments[i]) instanceof CompoundTag c ? c : null;
				}
				String part = at == null ? null : text(at, segments[segments.length - 1], null);
				if (part == null) {
					if (text.length() == 0) return; // nothing saved
					part = "0";
				}
				text.append(text.length() == 0 ? "" : "/").append(part);
			}
			for (Value v : values) if (v.text().contentEquals(text)) return;
			// everything BTA saved for it (e.g. the mesh's "hasItem" next to "item"): these tile entities have one such field
			Map<String, com.mojang.nbt.tags.Tag<?>> tags = new LinkedHashMap<>();
			for (var tag : saved.getValues()) tags.put(tag.getTagName(), tag);
			values.add(new Value(text.toString(), out -> tags.forEach(out::put)));
		} catch (Throwable t) {
			// can't be set up outside a world: left out
		}
	}

	private static String text(CompoundTag tag, String key, String fallback) {
		if (!tag.containsKey(key)) return fallback;
		Object value = tag.getTag(key).getValue();
		if (value instanceof Number n && !(value instanceof Float) && !(value instanceof Double)) return Long.toString(n.longValue());
		if (value instanceof String str) return str;
		return fallback;
	}

	/** Records the block with the given field values saved ({@code values}: one per field, null for the default). */
	JsonArray recordWith(Block<?> block, int meta, List<Value> values) {
		CompoundTag tag = new CompoundTag();
		for (Value v : values) if (v != null) v.save().accept(tag);
		return toModelQuads(block.namespaceId().toString(), record(block, meta, tag));
	}

	/** The quads of {@code with} that aren't in {@code base} (matched by look, as many times as they occur), or null
	 * if some quad of {@code base} is missing from {@code with} (the value doesn't just add to the look). */
	static JsonArray added(JsonArray base, JsonArray with) {
		Map<String, Integer> remaining = new HashMap<>();
		for (var q : base) remaining.merge(lookKey(single(q.getAsJsonObject())), 1, Integer::sum);
		JsonArray extra = new JsonArray();
		for (var q : with) {
			String key = lookKey(single(q.getAsJsonObject()));
			Integer n = remaining.get(key);
			if (n != null && n > 0) remaining.put(key, n - 1);
			else extra.add(q);
		}
		for (int n : remaining.values()) if (n > 0) return null;
		return extra;
	}

	private static JsonArray single(JsonObject quad) {
		JsonArray a = new JsonArray();
		a.add(quad);
		return a;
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
			GLRenderer.popFrame();
			mc.currentWorld = world;
		}
	}

	/**
	 * A model attached by saved data at a transform (the item a statue holds): the map picks the model by the value
	 * at {@code path} (with the one at {@code variantPath}, if that changes the look) and places it with the
	 * transform recorded for the block's look. {@code probe}: a saved value whose model is recorded to find the
	 * transform (a stone block: eight corners, so the transform is fully determined).
	 */
	record Attachment(String path, String variantPath, Value probe, net.minecraft.core.item.ItemStack probeStack) {}

	static List<Attachment> attachments(Block<?> block) {
		if (block.entitySupplier == null) return List.of();
		TileEntity te = block.entitySupplier.get();
		if (!(te instanceof net.minecraft.core.block.entity.TileEntityStatue)) return List.of();
		var stack = new net.minecraft.core.item.ItemStack(net.minecraft.core.block.Blocks.STONE);
		List<Value> probe = new ArrayList<>();
		addSaved(probe, block, "HeldItem", t -> ((net.minecraft.core.block.entity.TileEntityStatue) t).setHeldItem(stack), true);
		if (probe.isEmpty()) return List.of();
		return List.of(new Attachment("HeldItem.id", "HeldItem.Damage", probe.get(0), stack));
	}

	/** An item's look as a statue holds it, as model quads in the hand's frame. */
	JsonArray itemQuads(net.minecraft.core.item.ItemStack stack) {
		return toModelQuads(stack.getItem().namespaceID.toString(), recordItem(stack));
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

	// -----------------------------------------------------------------------------------------------------------------
	// Layer 3: text from saved data

	/** Saved text drawn on the block (sign text): the line keys, the colour index key and the glow key. */
	record TextDeclaration(String[] lines, String colorKey, String glowKey) {}

	static TextDeclaration text(Block<?> block) {
		if (block.entitySupplier == null) return null;
		if (!(block.entitySupplier.get() instanceof net.minecraft.core.block.entity.TileEntitySign)) return null;
		return new TextDeclaration(new String[] {"Text1", "Text2", "Text3", "Text4"}, "Color", "Glowing");
	}

	/** Records the block with saved text, keeping only the glyphs (block units). */
	List<BlockEntityRecorder.Quad> recordText(Block<?> block, int meta, CompoundTag saved) {
		List<BlockEntityRecorder.Quad> glyphs = new ArrayList<>();
		for (BlockEntityRecorder.Quad q : record(block, meta, saved)) if (q.source().equals("font")) glyphs.add(q);
		return glyphs;
	}

	private net.minecraft.client.render.font.FontRendererDefault fontRenderer;

	net.minecraft.client.render.font.FontRendererDefault fontRenderer() {
		if (fontRenderer == null) {
			fontRenderer = new net.minecraft.client.render.font.FontRendererDefault();
			fontRenderer.init();
		}
		return fontRenderer;
	}

	/** Font pages (GL texture id -> index) and their pack texture keys. */
	private final Map<Integer, Integer> fontPages = new LinkedHashMap<>();
	final List<String> fontPageKeys = new ArrayList<>();
	private final List<BufferedImage> fontPageImages = new ArrayList<>();
	static final String FONT_OUTLINE_KEY = PackExporter.NAMESPACE + ":block/te/font/outline";

	/**
	 * One character of BTA's default font: {@code [advance]} or {@code [advance, x0, x1, y0, y1, u0, u1, v0, v1, page]}:
	 * the glyph rectangle relative to the pen (font units, y down) and its texture coordinates (0-16) at mesh corner
	 * 0 and 1 of each axis (BTA draws corners (0,1) (1,1) (1,0) (0,0)), and the font page; null if the font can't
	 * draw the character. Main thread.
	 */
	JsonArray fontChar(char c) {
		var fr = fontRenderer();
		var font = fr.getFont(); // the player's Font setting, as signs use it
		if (!font.canRenderChar(c)) return null;
		var tess = fr.getTessellator();
		GLRenderer.pushFrame();
		BlockEntityRecorder.start();
		double advance;
		List<BlockEntityRecorder.Quad> glyphs;
		try {
			GLRenderer.modelM4f().identity();
			tess.startDrawing();
			tess.setTexture(font.textureForChar(c));
			advance = font.renderChar(tess, c, 0, 0, 0);
			tess.draw();
			glyphs = BlockEntityRecorder.stop();
		} finally {
			if (BlockEntityRecorder.isActive()) BlockEntityRecorder.stop();
			GLRenderer.popFrame();
		}
		JsonArray out = new JsonArray();
		out.add(round(advance));
		if (glyphs.size() == 1) {
			BlockEntityRecorder.Quad g = glyphs.get(0);
			// recorded corners: 0 = mesh (0,1), 2 = mesh (1,0); written as x(0) x(1) y(0) y(1) u(0) u(1) v(0) v(1)
			float[] p = g.xyz(), t = g.uv();
			for (double v : new double[] {p[0], p[6], p[7], p[1], t[0] * 16, t[4] * 16, t[5] * 16, t[1] * 16}) out.add(round(v));
			out.add(fontPage(g.glTexture()));
		}
		return out;
	}

	private int fontPage(int glTexture) {
		return fontPages.computeIfAbsent(glTexture, id -> {
			int index = fontPageKeys.size();
			BufferedImage image = readTexture(id);
			String path = "font/" + index;
			fontPageKeys.add(PackExporter.NAMESPACE + ":block/te/" + path);
			fontPageImages.add(image);
			if (image != null) images.put("assets/" + PackExporter.NAMESPACE + "/textures/block/te/" + path + ".png", image);
			return index;
		});
	}

	/**
	 * Outlines for every glyph in {@code chars} (BTA's font shader: a glyph's pixels grown by 2 texels in each
	 * direction, a 5x5 square, drawn behind it in a quarter of its colour): baked into one texture
	 * ({@link #FONT_OUTLINE_KEY}), each glyph's own outline in its own slot, so neighbouring glyphs on a font page don't
	 * bleed in. Appends {@code [x0, x1, y0, y1, u0, u1, v0, v1]} of the outline quad (1 font unit = 2 texels larger on
	 * each side) to each glyph entry.
	 */
	List<Runnable> fontOutlineWork(JsonObject chars) {
		List<Map.Entry<String, com.google.gson.JsonElement>> glyphs = new ArrayList<>();
		int slotW = 0, slotH = 0;
		for (var e : chars.entrySet()) {
			JsonArray g = e.getValue().getAsJsonArray();
			if (g.size() < 10) continue;
			BufferedImage page = fontPageImages.get(g.get(9).getAsInt());
			if (page == null) continue;
			int w = Math.abs(texel(g.get(6), page.getWidth()) - texel(g.get(5), page.getWidth()));
			int h = Math.abs(texel(g.get(8), page.getHeight()) - texel(g.get(7), page.getHeight()));
			slotW = Math.max(slotW, w + 4);
			slotH = Math.max(slotH, h + 4);
			glyphs.add(e);
		}
		if (glyphs.isEmpty()) return List.of();
		int columns = 64, rows = (glyphs.size() + columns - 1) / columns;
		BufferedImage atlas = new BufferedImage(columns * slotW, rows * slotH, BufferedImage.TYPE_INT_ARGB);
		List<Runnable> work = new ArrayList<>();
		int fw = slotW, fh = slotH;
		for (int from = 0; from < glyphs.size(); from += 64) {
			int start = from;
			work.add(() -> outlines(glyphs, start, Math.min(start + 64, glyphs.size()), atlas, fw, fh, columns));
		}
		work.add(() -> images.put("assets/" + PackExporter.NAMESPACE + "/textures/block/te/font/outline.png", atlas));
		return work;
	}

	private void outlines(List<Map.Entry<String, com.google.gson.JsonElement>> glyphs, int from, int to, BufferedImage atlas,
						  int slotW, int slotH, int columns) {
		for (int i = from; i < to; i++) {
			JsonArray g = glyphs.get(i).getValue().getAsJsonArray();
			BufferedImage page = fontPageImages.get(g.get(9).getAsInt());
			int tx0 = texel(g.get(5), page.getWidth()), tx1 = texel(g.get(6), page.getWidth());
			int ty0 = texel(g.get(7), page.getHeight()), ty1 = texel(g.get(8), page.getHeight());
			int x0 = Math.min(tx0, tx1), y0 = Math.min(ty0, ty1), w = Math.abs(tx1 - tx0), h = Math.abs(ty1 - ty0);
			int sx = (i % columns) * slotW, sy = (i / columns) * slotH;
			for (int y = -2; y < h + 2; y++) {
				for (int x = -2; x < w + 2; x++) {
					boolean near = false;
					for (int dy = -2; dy <= 2 && !near; dy++) {
						for (int dx = -2; dx <= 2 && !near; dx++) {
							int gx = x + dx, gy = y + dy;
							if (gx < 0 || gy < 0 || gx >= w || gy >= h) continue;
							near = (page.getRGB(x0 + gx, y0 + gy) >>> 24) > 25; // the shader's alpha > 0.1
						}
					}
					if (near) atlas.setRGB(sx + x + 2, sy + y + 2, 0xFFFFFFFF);
				}
			}
			double aw = atlas.getWidth(), ah = atlas.getHeight();
			// mesh corner 0 is the low texel edge unless the glyph's texture coordinates run backwards
			boolean uBack = tx1 < tx0, vBack = ty1 < ty0;
			double ou0 = sx / aw * 16, ou1 = (sx + w + 4) / aw * 16, ov0 = sy / ah * 16, ov1 = (sy + h + 4) / ah * 16;
			g.add(round(g.get(1).getAsDouble() - 1)); g.add(round(g.get(2).getAsDouble() + 1));
			g.add(round(g.get(3).getAsDouble() - 1)); g.add(round(g.get(4).getAsDouble() + 1));
			g.add(round(uBack ? ou1 : ou0)); g.add(round(uBack ? ou0 : ou1));
			g.add(round(vBack ? ov1 : ov0)); g.add(round(vBack ? ov0 : ov1));
		}
	}

	private static int texel(com.google.gson.JsonElement uv16, int size) {
		return (int) Math.round(uv16.getAsDouble() / 16 * size);
	}

	/** BTA's chat colours (for colour codes in text), as hex. */
	static JsonArray chatColors() {
		JsonArray colors = new JsonArray();
		for (var color : net.minecraft.client.util.helper.Colors.allChatColors) colors.add(String.format("#%06x", color.value & 0xFFFFFF));
		return colors;
	}

	/**
	 * The affine map from a text line's coordinates (font units: x along the line from the pen, y down) to block units
	 * (row-major 3x3: x, y, translation per output coordinate), from corresponding glyph corners; null if they don't
	 * fit within 1/1000 block.
	 */
	static double[] solveLine(List<double[]> from, List<double[]> to) {
		double[][] ata = new double[3][3];
		double[][] atb = new double[3][3];
		for (int n = 0; n < from.size(); n++) {
			double[] p = {from.get(n)[0], from.get(n)[1], 1};
			for (int i = 0; i < 3; i++) {
				for (int j = 0; j < 3; j++) ata[i][j] += p[i] * p[j];
				for (int k = 0; k < 3; k++) atb[k][i] += p[i] * to.get(n)[k];
			}
		}
		double[] m = new double[9];
		for (int k = 0; k < 3; k++) {
			double[][] a = new double[3][4];
			for (int i = 0; i < 3; i++) {
				System.arraycopy(ata[i], 0, a[i], 0, 3);
				a[i][3] = atb[k][i];
			}
			for (int col = 0; col < 3; col++) {
				int pivot = col;
				for (int r = col + 1; r < 3; r++) if (Math.abs(a[r][col]) > Math.abs(a[pivot][col])) pivot = r;
				if (Math.abs(a[pivot][col]) < 1e-12) return null;
				double[] t = a[col]; a[col] = a[pivot]; a[pivot] = t;
				for (int r = 0; r < 3; r++) {
					if (r == col) continue;
					double f = a[r][col] / a[col][col];
					for (int c = col; c < 4; c++) a[r][c] -= f * a[col][c];
				}
			}
			for (int i = 0; i < 3; i++) m[k * 3 + i] = a[i][3] / a[i][i];
		}
		for (int n = 0; n < from.size(); n++) {
			for (int k = 0; k < 3; k++) {
				double v = m[k * 3] * from.get(n)[0] + m[k * 3 + 1] * from.get(n)[1] + m[k * 3 + 2];
				if (Math.abs(v - to.get(n)[k]) > 0.001) return null;
			}
		}
		return m;
	}

	/** A line map (block units) turned by a variant's {@code y} around the block's vertical centre line. */
	static float[] turnLine(double[] m, float y) {
		double r = Math.toRadians(y), cos = Math.cos(r), sin = Math.sin(r);
		double[][] rot = {{cos, 0, -sin}, {0, 1, 0}, {sin, 0, cos}};
		double[] centre = {0.5, 0, 0.5};
		float[] out = new float[9];
		for (int i = 0; i < 3; i++) {
			double a = 0, b = 0, t = 0;
			for (int k = 0; k < 3; k++) {
				a += rot[i][k] * m[k * 3];
				b += rot[i][k] * m[k * 3 + 1];
				t += rot[i][k] * (m[k * 3 + 2] - centre[k]);
			}
			out[i * 3] = (float) a;
			out[i * 3 + 1] = (float) b;
			out[i * 3 + 2] = (float) (t + centre[i]);
		}
		return out;
	}

	// Layer 3: pixel images from saved data (flag patterns)

	/**
	 * A pixel image saved with the block, drawn on a surface of its look (a flag's pattern on its cloth): the
	 * surfaces are the quads drawn with the image's texture, recorded for each value of {@code switchKey} (the flag's
	 * mirroring).
	 */
	record PixelsDeclaration(String key, int width, int height, String switchKey) {}

	static PixelsDeclaration pixels(Block<?> block) {
		if (block.entitySupplier == null) return null;
		if (!(block.entitySupplier.get() instanceof net.minecraft.core.block.entity.TileEntityFlag)) return null;
		return new PixelsDeclaration("Colors", net.minecraft.core.block.entity.TileEntityFlag.CANVAS_WIDTH,
				net.minecraft.core.block.entity.TileEntityFlag.CANVAS_HEIGHT, "Flip");
	}

	/**
	 * The surfaces the image is drawn on (quads drawn with a texture BTA generated, i.e. not loaded from a file), as
	 * {@code {"corners": [[x, y, z, u, v] x4]}} in block units, texture coordinates 0-1.
	 */
	JsonArray pixelSurfaces(Block<?> block, int meta, CompoundTag saved) {
		JsonArray out = new JsonArray();
		for (BlockEntityRecorder.Quad q : record(block, meta, saved)) {
			if (!q.texture().startsWith("gl:")) continue;
			JsonArray corners = new JsonArray();
			for (int c = 0; c < 4; c++) {
				JsonArray v = new JsonArray();
				for (int k = 0; k < 3; k++) v.add(round(q.xyz()[c * 3 + k]));
				v.add(round(q.uv()[c * 2]));
				v.add(round(q.uv()[c * 2 + 1]));
				corners.add(v);
			}
			JsonObject surface = new JsonObject();
			surface.add("corners", corners);
			out.add(surface);
		}
		return out;
	}

	/**
	 * A flag pixel's colour by dye damage: BTA's flag colour, as it looks blended onto the white cloth (the pattern
	 * is drawn with ONE_MINUS_SRC_COLOR, SRC_COLOR: c (1 - c) + cloth c, i.e. c (2 - c) on white).
	 */
	static JsonArray flagColors() {
		JsonArray out = new JsonArray();
		for (int d = 0; d < 16; d++) {
			int argb = net.minecraft.client.util.helper.Colors.allFlagColors[net.minecraft.core.net.command.TextFormatting.get(15 - d).id].getARGB();
			int rgb = 0;
			for (int shift = 16; shift >= 0; shift -= 8) {
				double c = (argb >> shift & 0xFF) / 255.0;
				rgb |= channel(c * (2 - c)) << shift;
			}
			out.add(String.format("#%06x", rgb));
		}
		return out;
	}

	/** True if the block has a tile entity that BTA draws with a renderer. */
	static boolean hasRenderer(Block<?> block) {
		if (block.entitySupplier == null) return false;
		try {
			return TileEntityRenderDispatcher.instance.getRenderer(block.entitySupplier.get()) != null;
		} catch (Throwable t) {
			return false;
		}
	}

	/** Records BTA's renderer drawing the block's tile entity ({@code saved}: its saved data, or null for none). */
	List<BlockEntityRecorder.Quad> record(Block<?> block, int meta, CompoundTag saved) {
		Minecraft mc = Minecraft.getMinecraft();
		TileEntity te = block.entitySupplier.get();
		if (saved != null) te.readAdditionalData(saved); // BTA's own loader sets the fields
		te.tilePos = new TilePos(0, 0, 0);
		te.worldObj = WorldEmpty.INSTANCE;
		if (holder == null) holder = new EntityItem(WorldEmpty.INSTANCE);
		te.carriedBlock = new CarriedBlock(holder, block, meta, te); // getBlock()/getBlockMeta() read it first
		WorldClient world = mc.currentWorld;
		mc.currentWorld = WorldEmpty.INSTANCE; // some renderers (flags, statues) read it directly
		GLRenderer.pushFrame();
		BlockEntityRecorder.start();
		try {
			GLRenderer.modelM4f().identity();
			GLRenderer.setColor4f(1, 1, 1, 1);
			GLRenderer.enableState(State.CULL_FACE); // as in the world pass
			GLRenderer.disableState(State.BLEND);
			// renderers that turn blending on without choosing a mode get plain transparency, not whatever was set last
			GLRenderer.setBlendFunc(net.minecraft.client.render.renderer.BlendFactor.SRC_ALPHA, net.minecraft.client.render.renderer.BlendFactor.ONE_MINUS_SRC_ALPHA);
			TileEntityRenderDispatcher.instance.renderTileEntity(GLRenderer.getTessellator(), te, 0, 0, 0, 0f);
			return BlockEntityRecorder.stop();
		} finally {
			if (BlockEntityRecorder.isActive()) BlockEntityRecorder.stop();
			GLRenderer.getTessellator().drawing = false;
			GLRenderer.popFrame();
			mc.currentWorld = world;
		}
	}

	/**
	 * The recorded quads as {@code quads} model entries (model units, texture units 0-16). Two-sided quads get a
	 * back face. Multiplied quads (sign pictures) get a texture that darkens like multiplying (see
	 * {@link #multiplied}); quads with other blend modes BlueMap doesn't have (flag patterns) and text are left out
	 * (layer 3).
	 */
	JsonArray toModelQuads(String key, List<BlockEntityRecorder.Quad> quads) {
		JsonArray out = new JsonArray();
		for (BlockEntityRecorder.Quad q : quads) {
			if ("other".equals(q.blend()) || q.source().equals("font")) continue;
			String texture = textureKey(q);
			if (texture != null && "multiply".equals(q.blend())) texture = multiplied(texture);
			if (texture == null) continue;
			float[] uv = q.uv();
			if (q.texture().startsWith("atlas:")) {
				uv = atlasToIcon(q);
				if (uv == null) continue;
			}
			// a colour BTA draws the quad with (redstone dust, grass and leaf items, ...): the quad's own colour on the map.
			// BTA only tints the pixels its mask layer marks: a partly masked texture is drawn uncoloured with a
			// coloured overlay of the masked pixels (as for blocks)
			String color = (q.argb() & 0xFFFFFF) == 0xFFFFFF ? null : String.format("#%06x", q.argb() & 0xFFFFFF);
			// colour-mapped (grass, leaves, ...): the map colours it in the world's current season; the marker's
			// brightness is BTA's shading of the face, kept as a grey colour
			String colorizer = null;
			int r = q.argb() >> 16 & 0xFF, g = q.argb() >> 8 & 0xFF, b = q.argb() & 0xFF;
			if (g <= 2 && r >= 64) {
				int index = (int) Math.round(b * (double) MARKER_RED / r / MARKER_STEP) - 1;
				if (index >= 0 && index < colorizerMarkers.size()) {
					colorizer = colorizerMarkers.get(index);
					int shade = channel(Math.min(1, r / (double) MARKER_RED * 255 / 255.0));
					color = shade >= 254 ? null : String.format("#%02x%02x%02x", shade, shade, shade);
				}
			}
			String overlay = (color != null || colorizer != null) && q.texture().startsWith("atlas:") ? maskOverlay(q, texture) : null;
			out.add(quad(q.xyz(), uv, texture, false, overlay != null ? null : color, overlay != null ? null : colorizer));
			if (!q.cull()) out.add(quad(q.xyz(), uv, texture, true, overlay != null ? null : color, overlay != null ? null : colorizer));
			if (overlay != null) {
				out.add(quad(q.xyz(), uv, overlay, false, color, colorizer));
				if (!q.cull()) out.add(quad(q.xyz(), uv, overlay, true, color, colorizer));
			}
		}
		return out;
	}

	/**
	 * Identifies a look for reusing models: coordinates rounded to 1/100 model unit, so the same look rendered at an
	 * angle past 360 degrees (e.g. statue meta 21 = meta 5) isn't a new model over float noise.
	 */
	static String lookKey(JsonArray quads) {
		StringBuilder key = new StringBuilder();
		for (var quad : quads) {
			JsonObject q = quad.getAsJsonObject();
			key.append(q.get("texture").getAsString()).append(':');
			for (var vertex : q.getAsJsonArray("vertices")) {
				for (var n : vertex.getAsJsonArray()) key.append(Math.round(n.getAsDouble() * 100)).append(',');
			}
			key.append(';');
		}
		return key.toString();
	}

	/**
	 * If {@code turned} is {@code base} turned around the block's vertical axis by a multiple of 22.5 degrees, the
	 * angle as a blockstate variant's {@code y} (BlueMap's convention, clockwise seen from above:
	 * x' = x cos y - z sin y, z' = x sin y + z cos y around the block centre); NaN otherwise. Quads must match in
	 * order (the same renderer draws them in the same order), corners within 1/100 model unit, UVs and textures
	 * exactly.
	 */
	static float turnedBy(JsonArray base, JsonArray turned) {
		if (base.size() != turned.size()) return Float.NaN;
		for (int step = 1; step < 16; step++) {
			double y = Math.toRadians(step * 22.5), cos = Math.cos(y), sin = Math.sin(y);
			boolean match = true;
			for (int i = 0; match && i < base.size(); i++) {
				JsonObject a = base.get(i).getAsJsonObject(), b = turned.get(i).getAsJsonObject();
				if (!a.get("texture").equals(b.get("texture"))) return Float.NaN;
				JsonArray va = a.getAsJsonArray("vertices"), vb = b.getAsJsonArray("vertices");
				for (int c = 0; match && c < 4; c++) {
					JsonArray p = va.get(c).getAsJsonArray(), q = vb.get(c).getAsJsonArray();
					double x = p.get(0).getAsDouble() - 8, z = p.get(2).getAsDouble() - 8;
					match = Math.abs(x * cos - z * sin + 8 - q.get(0).getAsDouble()) < 0.01
							&& Math.abs(p.get(1).getAsDouble() - q.get(1).getAsDouble()) < 0.01
							&& Math.abs(x * sin + z * cos + 8 - q.get(2).getAsDouble()) < 0.01
							&& Math.abs(p.get(3).getAsDouble() - q.get(3).getAsDouble()) < 0.001
							&& Math.abs(p.get(4).getAsDouble() - q.get(4).getAsDouble()) < 0.001;
				}
			}
			if (match) return (float) (step * 22.5);
		}
		return Float.NaN;
	}

	private static JsonObject quad(float[] xyz, float[] uv, String texture, boolean reversed, String color) {
		return quad(xyz, uv, texture, reversed, color, null);
	}

	private static JsonObject quad(float[] xyz, float[] uv, String texture, boolean reversed, String color, String colorizer) {
		JsonArray vertices = new JsonArray();
		for (int i = 0; i < 4; i++) {
			int c = reversed ? 3 - i : i;
			JsonArray v = new JsonArray();
			for (int a = 0; a < 3; a++) v.add(round(xyz[c * 3 + a] * 16));
			v.add(round(uv[c * 2] * 16));
			v.add(round(uv[c * 2 + 1] * 16));
			vertices.add(v);
		}
		JsonObject quad = new JsonObject();
		quad.add("vertices", vertices);
		quad.addProperty("texture", texture);
		if (color != null) quad.addProperty("color", color);
		if (colorizer != null) quad.addProperty("colorizer", colorizer); // climate: BTA's item colour (1.0, 0.7), the default
		return quad;
	}

	/**
	 * Colour-mapped items (grass, leaves, ...) are recorded with a marker colour per colour map instead of a colour
	 * (BlockColorCustomMixin): red {@value #MARKER_RED}, no green, blue (index + 1) * {@value #MARKER_STEP} scaled the
	 * same, so the marker survives BTA darkening a face (its ratio stays).
	 */
	private static final int MARKER_RED = 252, MARKER_STEP = 8;
	private static final List<String> colorizerMarkers = new ArrayList<>();

	static synchronized int marker(net.minecraft.client.render.colorizer.Colorizer colorizer) {
		int index = colorizerMarkers.indexOf(colorizer.name);
		if (index < 0) {
			index = colorizerMarkers.size();
			colorizerMarkers.add(colorizer.name);
		}
		return 0xFF000000 | MARKER_RED << 16 | Math.min(255, (index + 1) * MARKER_STEP);
	}

	/**
	 * BTA multiplies some overlays onto what's behind (dst * src). BlueMap only blends by alpha
	 * (a * k + (1 - a) * dst); with a = 1 - grey(src) and k = 0 that is exact for grey pixels. Coloured pixels get
	 * k = 0.6 * (src - (1 - a)) / a, exact over a mid-bright (0.6) background, close over others.
	 */
	private String multiplied(String texture) {
		String key = texture + "_multiply";
		if (textureKeys.containsValue(key)) return key;
		String path = "assets/" + PackExporter.NAMESPACE + "/textures/" + texture.substring(PackExporter.NAMESPACE.length() + 1) + ".png";
		BufferedImage source = images.get(path);
		if (source == null) return texture;
		BufferedImage out = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < source.getHeight(); y++) {
			for (int x = 0; x < source.getWidth(); x++) {
				int argb = source.getRGB(x, y);
				double r = (argb >> 16 & 0xFF) / 255.0, g = (argb >> 8 & 0xFF) / 255.0, b = (argb & 0xFF) / 255.0;
				double a = 1 - (r + g + b) / 3;
				int alpha = (int) Math.round(a * (argb >>> 24));
				int kr = 0, kg = 0, kb = 0;
				if (a > 1e-3) {
					kr = channel(0.6 * (r - (1 - a)) / a);
					kg = channel(0.6 * (g - (1 - a)) / a);
					kb = channel(0.6 * (b - (1 - a)) / a);
				}
				out.setRGB(x, y, alpha << 24 | kr << 16 | kg << 8 | kb);
			}
		}
		images.put(path.substring(0, path.length() - 4) + "_multiply.png", out);
		textureKeys.put(key, key);
		return key;
	}

	private static int channel(double v) {
		return (int) Math.round(Math.max(0, Math.min(1, v)) * 255);
	}

	/** Atlas textures: the UVs relative to the icon the quad samples (0-1), and the icon is exported on its own. */
	private float[] atlasToIcon(BlockEntityRecorder.Quad q) {
		IconCoordinate icon = atlasIcon(q);
		if (icon == null) return null;
		float[] uv = new float[8];
		for (int c = 0; c < 4; c++) {
			uv[c * 2] = (float) ((q.uv()[c * 2] - icon.getIconUMin()) / (icon.getIconUMax() - icon.getIconUMin()));
			uv[c * 2 + 1] = (float) ((q.uv()[c * 2 + 1] - icon.getIconVMin()) / (icon.getIconVMax() - icon.getIconVMin()));
		}
		return uv;
	}

	private static IconCoordinate atlasIcon(BlockEntityRecorder.Quad q) {
		AtlasStitcher atlas = TextureRegistry.stitcherMap.get(q.texture().substring("atlas:".length()));
		if (atlas == null) return null;
		double u = 0, v = 0;
		for (int c = 0; c < 4; c++) {
			u += q.uv()[c * 2] / 4;
			v += q.uv()[c * 2 + 1] / 4;
		}
		for (IconCoordinate icon : atlas.iconMap.values()) {
			if (u >= icon.getIconUMin() && u <= icon.getIconUMax() && v >= icon.getIconVMin() && v <= icon.getIconVMax()) return icon;
		}
		return null;
	}

	/** The pack texture for a recorded one; copies its pixels into the pack the first time. */
	private String textureKey(BlockEntityRecorder.Quad q) {
		String name = q.texture();
		boolean atlas = name.startsWith("atlas:");
		IconCoordinate icon = atlas ? atlasIcon(q) : null;
		String id = atlas ? name + "|" + (icon == null ? "?" : icon.namespaceId) : name + "|" + q.glTexture();
		if (textureKeys.containsKey(id)) return textureKeys.get(id);
		String key = null;
		BufferedImage image = atlas ? iconImage(name, icon) : readTexture(q.glTexture());
		if (image == null) {
			warn("can't read tile entity texture " + name);
		} else {
			String path;
			if (atlas) {
				path = "atlas/" + name.substring(6) + "/" + icon.namespaceId.namespace() + "/" + icon.namespaceId.value();
			} else if (name.startsWith("/assets/") && name.endsWith(".png")) {
				// /assets/<ns>/textures/<path>.png -> <ns>/<path>
				String rest = name.substring("/assets/".length(), name.length() - ".png".length());
				path = rest.replaceFirst("/textures/", "/");
			} else {
				path = "generated/" + hash(image); // a texture made by the game (e.g. a flag pattern)
			}
			path = path.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_./-]", "_");
			key = PackExporter.NAMESPACE + ":block/te/" + path;
			images.put("assets/" + PackExporter.NAMESPACE + "/textures/block/te/" + path + ".png", image);
		}
		textureKeys.put(id, key);
		return key;
	}

	/**
	 * For an atlas quad BTA tints: if the atlas' mask layer marks only part of the icon, a texture of just those
	 * pixels (the overlay to colour) and its key; null if all or none of it is marked (then the whole quad is coloured).
	 */
	private String maskOverlay(BlockEntityRecorder.Quad q, String texture) {
		String key = texture + "_overlay";
		if (textureKeys.containsValue(key)) return key;
		if (textureKeys.containsKey("none:" + key)) return null;
		IconCoordinate icon = atlasIcon(q);
		AtlasStitcher atlas = TextureRegistry.stitcherMap.get(q.texture().substring(6));
		BufferedImage color = atlas == null ? null : atlas.layerImageMap.get("color");
		BufferedImage mask = atlas == null ? null : atlas.layerImageMap.get("maskColor");
		if (icon == null || color == null || mask == null) {
			textureKeys.put("none:" + key, null);
			return null;
		}
		BufferedImage out = new BufferedImage(icon.width, icon.height, BufferedImage.TYPE_INT_ARGB);
		int masked = 0;
		for (int y = 0; y < icon.height; y++) {
			for (int x = 0; x < icon.width; x++) {
				if (((mask.getRGB(icon.iconX + x, icon.iconY + y) >> 16) & 0xFF) <= 127) continue; // as PackExporter.isMasked
				out.setRGB(x, y, color.getRGB(icon.iconX + x, icon.iconY + y));
				masked++;
			}
		}
		if (masked == 0 || masked == icon.width * icon.height) {
			textureKeys.put("none:" + key, null);
			return null;
		}
		String path = "assets/" + PackExporter.NAMESPACE + "/textures/" + key.substring(PackExporter.NAMESPACE.length() + 1) + ".png";
		images.put(path, out);
		textureKeys.put(key, key);
		return key;
	}

	private static BufferedImage iconImage(String atlasName, IconCoordinate icon) {
		if (icon == null) return null;
		AtlasStitcher atlas = TextureRegistry.stitcherMap.get(atlasName.substring(6));
		BufferedImage color = atlas == null ? null : atlas.layerImageMap.get("color");
		if (color == null) return null;
		return copy(color.getSubimage(icon.iconX, icon.iconY, icon.width, icon.height));
	}

	/** A texture's pixels, read back from OpenGL: files (with texture packs applied) and generated textures alike. */
	private static BufferedImage readTexture(int glTexture) {
		if (glTexture < 0) return null;
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexture);
		int w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
		int h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
		if (w <= 0 || h <= 0 || (long) w * h > 4096 * 4096) return null;
		ByteBuffer buf = BufferUtils.createByteBuffer(w * h * 4);
		GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
		BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
		int[] row = new int[w];
		for (int y = 0; y < h; y++) {
			for (int x = 0; x < w; x++) {
				int i = (y * w + x) * 4;
				row[x] = (buf.get(i + 3) & 0xFF) << 24 | (buf.get(i) & 0xFF) << 16 | (buf.get(i + 1) & 0xFF) << 8 | (buf.get(i + 2) & 0xFF);
			}
			img.setRGB(0, y, w, 1, row, 0, w);
		}
		return img;
	}

	private static BufferedImage copy(BufferedImage image) {
		BufferedImage out = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
		out.getGraphics().drawImage(image, 0, 0, null);
		return out;
	}

	private static String hash(BufferedImage image) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			int[] pixels = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
			ByteBuffer bytes = ByteBuffer.allocate(pixels.length * 4 + 8).putInt(image.getWidth()).putInt(image.getHeight());
			for (int p : pixels) bytes.putInt(p);
			return HexFormat.of().formatHex(digest.digest(bytes.array())).substring(0, 16);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private void warn(String warning) {
		if (!warnings.contains(warning)) warnings.add(warning);
	}

	private static double round(double d) {
		return Math.round(d * 10000) / 10000.0;
	}

}
