package bluemapbta.exporter.export;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.nbt.tags.CompoundTag;
import com.mojang.nbt.tags.ListTag;
import com.mojang.nbt.tags.Tag;
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.block.entity.TileEntity;
import net.minecraft.core.block.entity.TileEntityFlowerJar;
import net.minecraft.core.block.entity.TileEntityMeshGold;
import net.minecraft.core.block.entity.TileEntityMobSpawner;
import net.minecraft.core.block.entity.TileEntitySign;
import net.minecraft.core.block.entity.TileEntityStatue;
import net.minecraft.core.block.tag.BlockTags;
import net.minecraft.core.entity.EntityDispatcher;
import net.minecraft.core.entity.Mob;
import net.minecraft.core.entity.factories.EntityDontUseFactory;
import net.minecraft.core.enums.EnumSignPicture;
import net.minecraft.core.enums.HumanArmorShape;
import net.minecraft.core.item.IArmorItem;
import net.minecraft.core.item.Item;
import net.minecraft.core.item.ItemStack;
import net.minecraft.core.world.pos.TilePos;

import java.util.*;
import java.util.function.Consumer;

/**
 * Layer 2 of the tile entity design: the saved fields of a tile entity that change its look (statue pose, armour,
 * flower jar plant, spawner mob, sign picture, ...) and the values each can take, as BTA saves them. Also finds what
 * a saved value adds to a look. Main thread only.
 */
final class SavedFieldDefs {

	private SavedFieldDefs() {}

	/** A value of a saved field: its text as the map reads it, and how to save it ({@code selector}: see addSavedElement). */
	record Value(String text, Consumer<CompoundTag> save, String selector) {
		Value(String text, Consumer<CompoundTag> save) {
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
		} catch (RuntimeException | LinkageError e) {
			// some tile entities need a world to save; their defaults fall back below
		}
		List<Field> fields = new ArrayList<>();
		if (te instanceof TileEntityStatue) {
			List<Value> values = new ArrayList<>();
			for (var pose : TileEntityStatue.Pose.values()) {
				addSaved(values, block, "Pose", t -> ((TileEntityStatue) t).setPose(pose));
			}
			fields.add(new Field("pose", "Pose", text(fresh, "Pose", "0"), values));
			// armour: one field per slot, the armour items (incl. quivers, skates) that go there
			for (var shape : HumanArmorShape.values()) {
				List<Value> armour = new ArrayList<>();
				armour.add(NONE);
				for (var item : Item.itemsList) {
					if (!(item instanceof IArmorItem<?> a) || a.getArmorShape() != shape) continue;
					addSavedElement(armour, block, "Armor", "Slot", "id",
							t -> ((TileEntityStatue) t).setItemInArmorSlot(shape, new ItemStack(item)));
				}
				String slot = armour.size() > 1 ? armour.get(1).selector() : null;
				if (slot != null) fields.add(new Field("armor" + shape.ordinal(), "Armor[Slot=" + slot + "].id", NONE.text(), armour));
			}
		} else if (te instanceof TileEntityFlowerJar) {
			// the plant: any block tagged as plantable in a jar (mods can add to the tag), with its data
			List<Value> values = new ArrayList<>();
			// by id: blockMap is a HashMap, whose order can change with the order mods register their blocks
			List<Block<?>> plants = new ArrayList<>(Blocks.blockMap.values());
			plants.sort(Comparator.comparingInt(Block::id));
			for (Block<?> plant : plants) {
				if (!Blocks.hasTag(plant, BlockTags.PLANTABLE_IN_JAR)) continue;
				// all of the data byte: stacked flowers keep their count in bits 5-6
				for (int data = 0; data < 256; data++) {
					int d = data;
					addSavedJoined(values, block, new String[] {"PlantedId", "PlantedData"}, t -> {
						var jar = (TileEntityFlowerJar) t;
						jar.flowerInPot = plant.id();
						jar.flowerData = d;
					});
				}
			}
			fields.add(new Field("plant", "PlantedId+PlantedData", "0/0", values));
		} else if (te instanceof TileEntityMeshGold) {
			// the filter item, with its damage only for items whose look depends on it
			List<Value> values = new ArrayList<>();
			values.add(NONE);
			for (var item : Item.itemsList) {
				if (item == null) continue;
				for (int damage = 0; damage < (item.getHasSubtypes() ? 16 : 1); damage++) {
					int d = damage;
					addSavedJoined(values, block, new String[] {"item.id", "item.Damage"},
							t -> ((TileEntityMeshGold) t).filterItem = new ItemStack(item, 1, d));
				}
			}
			fields.add(new Field("item", "item.id+item.Damage", NONE.text(), values));
		} else if (te instanceof TileEntityMobSpawner) {
			List<Value> values = new ArrayList<>();
			for (var entry : EntityDispatcher.getInstance().entries) {
				if (!Mob.class.isAssignableFrom(entry.entityClass)) continue;
				if (entry.factory instanceof EntityDontUseFactory) continue; // can't be made
				String id = entry.namespaceID.toString();
				addSaved(values, block, "EntityId", t -> ((TileEntityMobSpawner) t).setMobId(id));
			}
			fields.add(new Field("mob", "EntityId", text(fresh, "EntityId", "minecraft:pig"), values));
		} else if (te instanceof TileEntitySign) {
			List<Value> values = new ArrayList<>();
			for (var picture : EnumSignPicture.values()) {
				addSaved(values, block, "Picture", t -> ((TileEntitySign) t).setPicture(picture));
			}
			fields.add(new Field("picture", "Picture", text(fresh, "Picture", "0"), values));
		}
		return fields;
	}

	/**
	 * A value as BTA saves it: a fresh tile entity is set up with {@code set} and saved by BTA's own code, so the
	 * value (and its NBT type) is exactly what BTA writes and reads back. Skipped if that fails.
	 */
	static void addSaved(List<Value> values, Block<?> block, String key, Consumer<TileEntity> set) {
		addSaved(values, block, key, set, false);
	}

	/** As above; {@code compound}: the saved value is a compound (e.g. an item stack), its text is "compound". */
	static void addSaved(List<Value> values, Block<?> block, String key, Consumer<TileEntity> set,
								 boolean compound) {
		CompoundTag saved = saveWith(block, set);
		if (saved == null) return; // can't be set up outside a world: left out (the map shows the default)
		if (!saved.containsKey(key)) return;
		String text = compound ? "compound" : text(saved, key, null);
		if (text == null) return;
		Tag<?> tag = saved.getTag(key);
		for (Value v : values) if (v.text().equals(text)) return;
		values.add(new Value(text, out -> out.put(key, tag)));
	}

	/**
	 * A value saved as an element of a list (e.g. a statue's armour: {@code Armor} entries with {@code Slot} and
	 * {@code id}): BTA saves a fresh tile entity set up with {@code set}; the element's {@code valueKey} is the value,
	 * its {@code selectorKey} the selector (path {@code List[Selector=..].valueKey}). Saving adds the element to the
	 * list, so values of several such fields combine.
	 */
	private static void addSavedElement(List<Value> values, Block<?> block, String list, String selectorKey, String valueKey,
										Consumer<TileEntity> set) {
		CompoundTag saved = saveWith(block, set);
		if (saved == null) return; // can't be set up outside a world: left out (the map shows the default)
		if (!saved.containsKey(list)) return;
		for (var element : saved.getList(list)) {
			if (!(element instanceof CompoundTag c) || !c.containsKey(valueKey) || !c.containsKey(selectorKey)) continue;
			String text = text(c, valueKey, null), selector = text(c, selectorKey, null);
			if (text == null || selector == null) continue;
			for (Value v : values) if (v.text().equals(text)) return;
			values.add(new Value(text, out -> {
				ListTag tags = out.containsKey(list) ? out.getList(list) : new ListTag();
				tags.addTag(c);
				out.put(list, tags);
			}, selector));
			return;
		}
	}

	/**
	 * A value made of several saved values joined with {@code /} (paths like {@code item.id}: a key in a saved
	 * compound): BTA saves a fresh tile entity set up with {@code set}; saving the value writes everything BTA saved
	 * (so only for tile entities with one such field).
	 */
	private static void addSavedJoined(List<Value> values, Block<?> block, String[] paths, Consumer<TileEntity> set) {
		CompoundTag saved = saveWith(block, set);
		if (saved == null) return; // can't be set up outside a world: left out (the map shows the default)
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
		Map<String, Tag<?>> tags = new LinkedHashMap<>();
		for (var tag : saved.getValues()) tags.put(tag.getTagName(), tag);
		values.add(new Value(text.toString(), out -> tags.forEach(out::put)));
	}

	/** A fresh tile entity of the block set up with {@code set}, as BTA saves it; null if that fails. */
	private static CompoundTag saveWith(Block<?> block, Consumer<TileEntity> set) {
		try {
			TileEntity te = block.entitySupplier.get();
			te.worldObj = WorldEmpty.INSTANCE;
			te.tilePos = new TilePos(0, 0, 0);
			set.accept(te);
			CompoundTag saved = new CompoundTag();
			te.writeAdditionalData(saved);
			return saved;
		} catch (RuntimeException | LinkageError e) {
			return null;
		}
	}

	private static String text(CompoundTag tag, String key, String fallback) {
		if (!tag.containsKey(key)) return fallback;
		Object value = tag.getTag(key).getValue();
		if (value instanceof Number n && !(value instanceof Float) && !(value instanceof Double)) return Long.toString(n.longValue());
		if (value instanceof String str) return str;
		return fallback;
	}

	/** The quads of {@code with} that aren't in {@code base} (matched by look, as many times as they occur), or null
	 * if some quad of {@code base} is missing from {@code with} (the value doesn't just add to the look). */
	static JsonArray added(JsonArray base, JsonArray with) {
		Map<String, Integer> remaining = new HashMap<>();
		for (var q : base) remaining.merge(TileEntityCapture.lookKey(single(q.getAsJsonObject())), 1, Integer::sum);
		JsonArray extra = new JsonArray();
		for (var q : with) {
			String key = TileEntityCapture.lookKey(single(q.getAsJsonObject()));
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

}
