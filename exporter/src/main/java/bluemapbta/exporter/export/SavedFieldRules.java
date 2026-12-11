package bluemapbta.exporter.export;

import bluemapbta.exporter.export.BlockFaceExporter.Face;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.nbt.tags.CompoundTag;
import net.minecraft.client.option.GameSettings;
import net.minecraft.client.option.enums.TextOutlineQuality;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.core.block.Block;
import net.minecraft.core.item.Items;
import net.minecraft.core.world.pos.TilePos;

import java.awt.image.BufferedImage;
import java.util.*;

/**
 * Saved tile-entity data in the pack: records the look for each value of a block's saved fields (layer 2), and writes
 * what the map needs to apply them: the multipart blockstates (base looks, changing fields, parts), the shared part
 * models, and {@code btaBlockEntities.json} (the fields the map reads, attachments, text lines, flag pixels), plus
 * the font text is drawn with ({@code btaFont.json}).
 */
final class SavedFieldRules {

	/** Most whole-model combinations of a block's non-additive saved fields. */
	static final int MAX_COMBINATIONS = 2048;
	/** A plain white texture (coloured per quad), e.g. for flag pattern pixels. */
	static final String WHITE_TEXTURE = PackExporter.NAMESPACE + ":block/te/white";
	/** Characters of the font recorded per unit of work: a unit can't be interrupted, so it must be well under a frame's budget. */
	private static final int FONT_CHARS_PER_UNIT = 16;
	/** BTA's character table ends before this code. */
	private static final int FONT_END = 0xFFFF;

	private final PackExporter exporter;
	private final TileEntityCapture tileEntityCapture;
	private final SignText signText;
	private final FlagPixels flagPixels;
	private final HeldItems heldItems;
	private final List<String> warnings;
	private final Map<String, BufferedImage> images;
	/**
	 * Part models (layer 2 additions such as armour or sign pictures) are often the same for several blocks (all stone
	 * statues wear the same armour): they are stored once, under {@code bluemap-bta:extracted/shared/<n>}.
	 */
	private final Map<String, String> sharedModels = new HashMap<>();
	/** {@code btaBlockEntities.json} entries: which saved fields the map reads, and the values the export recorded. */
	private final JsonObject tileEntityRules = new JsonObject();
	/** The stone block's look in the hand frame, to find hand transforms. */
	private JsonArray probeQuads;
	/** Attachments by block, written into {@code btaBlockEntities.json} once the item looks are done. */
	private final Map<String, JsonArray> attachmentRules = new LinkedHashMap<>();
	/** BTA's default font for text on the map: glyphs by character code (see {@link SignText#fontChar}). */
	private final JsonObject fontChars = new JsonObject();
	/** The font recordings still to do, or null until some block draws text. */
	private Deque<Runnable> fontWork;

	SavedFieldRules(PackExporter exporter, TileEntityCapture tileEntityCapture, SignText signText, FlagPixels flagPixels,
					 HeldItems heldItems) {
		this.exporter = exporter;
		this.tileEntityCapture = tileEntityCapture;
		this.signText = signText;
		this.flagPixels = flagPixels;
		this.heldItems = heldItems;
		this.warnings = exporter.warnings;
		this.images = exporter.images;
	}

	record FieldPart(Map<String, String> combination, String property, String value, String model) {}

	/**
	 * A value of an additive field that also changes the block's own model, not just what its tile entity draws: the
	 * Aether draws a jar's dirt as Aether dirt when the plant in it is an Aether plant (its block model reads the
	 * plant from the tile entity). For such values the base part is replaced by {@code model} (a model index).
	 */
	record BodySwap(Map<String, String> combination, String property, String value, int model) {}

	String sharedModel(JsonArray quads) {
		JsonObject model = new JsonObject();
		model.add("textures", new JsonObject());
		model.addProperty("ambientocclusion", false);
		model.add("quads", quads);
		String json = PackExporter.GSON.toJson(model);
		return sharedModels.computeIfAbsent(json, j -> {
			String path = PackExporter.NAMESPACE + ":extracted/shared/" + sharedModels.size();
			exporter.jsonFiles.put("assets/" + PackExporter.NAMESPACE + "/models/extracted/shared/" + sharedModels.size() + ".json", j);
			exporter.modelCount++;
			return path;
		});
	}

	/**
	 * Layer 2: records the look for each value of the block's saved fields, for a meta value that got a new model.
	 * A field whose values only add quads to the default look (sign picture) becomes parts; a field that changes the
	 * look (statue pose, spawner mob) gets a whole model per value (and per combination of such fields). Additive
	 * parts are recorded for each combination of the changing fields (armour follows the pose).
	 */
	void recordFields(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces,
							  int[] tints, int baseIndex, JsonArray baseQuads) {
		List<SavedFieldDefs.Field> fields = export.fields;
		Map<Map<String, String>, Integer> models = export.fieldModels.computeIfAbsent(baseIndex, k -> new LinkedHashMap<>());
		List<FieldPart> parts = export.fieldParts.computeIfAbsent(baseIndex, k -> new ArrayList<>());
		Deque<Runnable> work = export.fieldWork;
		if (export.additive == null) {
			// first: is each field additive? (one recording per value until one isn't)
			export.additive = new boolean[fields.size()];
			Arrays.fill(export.additive, true);
			for (int f = 0; f < fields.size(); f++) {
				int field = f;
				for (SavedFieldDefs.Value v : fields.get(f).values()) {
					if (v.text().equals(fields.get(f).defaultValue())) continue;
					work.add(() -> {
						if (!export.additive[field]) return;
						JsonArray with = recordValue(export, block, meta, only(fields.size(), field, v), fields.get(field).property() + "=" + v.text());
						if (with != null && SavedFieldDefs.added(baseQuads, with) == null) export.additive[field] = false;
					});
				}
			}
		}
		work.add(() -> {
			// combinations of the changing fields' values (null: default)
			List<SavedFieldDefs.Value[]> combinations = new ArrayList<>();
			combinations.add(new SavedFieldDefs.Value[fields.size()]);
			for (int f = 0; f < fields.size(); f++) {
				if (export.additive[f]) continue;
				// each combination is a whole model: past the limit, further fields stay at their default on the map
				// (a mod with many values per field could otherwise produce millions of models)
				if ((long) combinations.size() * fields.get(f).values().size() > MAX_COMBINATIONS) {
					String warning = block.namespaceId() + ": saved field " + fields.get(f).property() + " left out (over "
							+ MAX_COMBINATIONS + " combinations with the others); the map shows its default";
					if (!exporter.warnings.contains(warning)) exporter.warnings.add(warning);
					continue;
				}
				List<SavedFieldDefs.Value[]> next = new ArrayList<>();
				for (SavedFieldDefs.Value[] c : combinations) {
					for (SavedFieldDefs.Value v : fields.get(f).values()) {
						SavedFieldDefs.Value[] d = c.clone();
						d[f] = v.text().equals(fields.get(f).defaultValue()) ? null : v;
						next.add(d);
					}
				}
				combinations = next;
			}
			for (SavedFieldDefs.Value[] c : combinations) work.add(() -> recordCombination(export, block, model, meta, faces, tints, baseIndex, baseQuads, c, models, parts));
		});
	}

	/** One combination of the changing fields: its model, then (queued) the additive fields' parts on top of it. */
	private void recordCombination(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<Face> faces, int[] tints,
								   int baseIndex, JsonArray baseQuads, SavedFieldDefs.Value[] c,
								   Map<Map<String, String>, Integer> models, List<FieldPart> parts) {
		List<SavedFieldDefs.Field> fields = export.fields;
		Map<String, String> properties = new LinkedHashMap<>();
		boolean isDefault = true;
		for (int f = 0; f < fields.size(); f++) {
			if (export.additive[f]) continue;
			properties.put(fields.get(f).property(), c[f] == null ? fields.get(f).defaultValue() : c[f].text());
			isDefault &= c[f] == null;
		}
		JsonArray quads = isDefault ? baseQuads : recordValue(export, block, meta, Arrays.asList(c), properties.toString());
		if (quads == null) return;
		models.put(properties, isDefault ? baseIndex : exporter.blockFaceExporter.modelIndex(export, block, model, meta, faces, tints, quads));
		for (HeldItems.Attachment attachment : export.attachments) {
			export.fieldWork.addFirst(() -> {
				List<SavedFieldDefs.Value> values = new ArrayList<>(Arrays.asList(c));
				values.add(attachment.probe());
				JsonArray with = recordValue(export, block, meta, values, attachment.path() + " probe");
				JsonArray added = with == null ? null : SavedFieldDefs.added(quads, with);
				if (probeQuads == null) probeQuads = heldItems.itemQuads(attachment.probeStack());
				double[] transform = added == null ? null : HeldItems.solveAffine(probeQuads, added);
				if (transform == null) {
					String warning = block.namespaceId() + ": no transform found for " + attachment.path() + " at " + properties;
					if (!warnings.contains(warning)) warnings.add(warning);
					return;
				}
				export.attachmentTransforms.computeIfAbsent(baseIndex, k -> new LinkedHashMap<>()).put(properties, transform);
			});
		}
		// does the block's own model read its tile entity? Then a value may change the block's look too (a fresh tile
		// entity is what the base look was drawn with); BTA's own models don't, so this is skipped for them
		boolean bodyMayChange = !export.randomOffset && readsTileEntity(block, model, meta);
		String baseKey = bodyMayChange ? BlockFaceExporter.renderKey(faces, tints, null) : null;
		for (int f = 0; f < fields.size(); f++) {
			if (!export.additive[f]) continue;
			int field = f;
			for (SavedFieldDefs.Value v : fields.get(f).values()) {
				if (v.text().equals(fields.get(f).defaultValue())) continue;
				export.fieldWork.addFirst(() -> {
					SavedFieldDefs.Value[] d = c.clone();
					d[field] = v;
					JsonArray with = recordValue(export, block, meta, Arrays.asList(d), fields.get(field).property() + "=" + v.text());
					if (with == null) return;
					if (bodyMayChange) addBodySwap(export, block, model, meta, Arrays.asList(d), baseKey, baseIndex, properties,
							fields.get(field).property(), v.text(), quads);
					JsonArray added = SavedFieldDefs.added(quads, with);
					if (added == null || added.isEmpty()) return;
					parts.add(new FieldPart(properties, fields.get(field).property(), v.text(), sharedModel(added)));
				});
			}
		}
	}

	/** True if drawing the block's model asks the world for its tile entity. */
	private boolean readsTileEntity(Block<?> block, BlockModel<?> model, int meta) {
		FakeWorld world = exporter.blockFaceExporter.world;
		int before = world.tileEntityReads;
		try {
			exporter.blockFaceExporter.renderFaces(block, model, meta, PackExporter.POSITIONS[0]);
		} catch (Throwable t) {
			return false;
		}
		return world.tileEntityReads != before;
	}

	/** Draws the block's model with a tile entity holding these values; a body swap if it looks different. */
	private void addBodySwap(BlockExport export, Block<?> block, BlockModel<?> model, int meta, List<SavedFieldDefs.Value> values,
							 String baseKey, int baseIndex, Map<String, String> combination, String property, String value,
							 JsonArray quads) {
		int[] at = PackExporter.POSITIONS[0];
		List<Face> body;
		try {
			CompoundTag tag = new CompoundTag();
			for (SavedFieldDefs.Value v : values) if (v != null) v.save().accept(tag);
			var te = TileEntityCapture.newTileEntity(block, meta, new TilePos(at[0], at[1], at[2]), tag);
			body = exporter.blockFaceExporter.renderFacesWithTileEntity(block, model, meta, at, te);
		} catch (Throwable t) {
			return; // the base look stays
		}
		int[] tints = exporter.blockFaceExporter.faceTints(export, model, meta, body);
		if (BlockFaceExporter.renderKey(body, tints, null).equals(baseKey)) return;
		int index = exporter.blockFaceExporter.modelIndex(export, block, model, meta, body, tints, quads);
		export.bodySwaps.computeIfAbsent(baseIndex, k -> new ArrayList<>()).add(new BodySwap(combination, property, value, index));
	}

	/** Records the block with these saved values; null (and the value left out of the rules) if that fails. */
	private JsonArray recordValue(BlockExport export, Block<?> block, int meta, List<SavedFieldDefs.Value> values, String what) {
		try {
			return tileEntityCapture.recordWith(block, meta, values);
		} catch (Throwable t) {
			for (int f = 0; f < values.size() && f < export.fields.size(); f++) {
				if (values.get(f) != null) export.failedValues.add(export.fields.get(f).property() + "=" + values.get(f).text());
			}
			String warning = block.namespaceId() + ": recording " + what + " failed: " + t;
			if (!warnings.contains(warning)) warnings.add(warning);
			return null;
		}
	}

	private static List<SavedFieldDefs.Value> only(int size, int index, SavedFieldDefs.Value value) {
		SavedFieldDefs.Value[] values = new SavedFieldDefs.Value[size];
		values[index] = value;
		return Arrays.asList(values);
	}

	/**
	 * Joined values ({@code a/b}) that look exactly like {@code a/0} (the same parts everywhere) are left out: the map
	 * falls back to {@code a/0} for values it doesn't know, which draws the same (e.g. 256 jar data values per plant,
	 * of which only stack sizes differ).
	 */
	static void dropRedundantJoinedValues(BlockExport export) {
		Map<String, Map<String, String>> partsByValue = new HashMap<>(); // property=value -> combination+meta -> model
		for (List<FieldPart> parts : export.fieldParts.values()) {
			for (FieldPart p : parts) {
				partsByValue.computeIfAbsent(p.property() + "=" + p.value(), k -> new HashMap<>()).put(p.combination().toString(), p.model());
			}
		}
		for (Map.Entry<Integer, List<BodySwap>> swaps : export.bodySwaps.entrySet()) {
			for (BodySwap b : swaps.getValue()) {
				partsByValue.computeIfAbsent(b.property() + "=" + b.value(), k -> new HashMap<>())
						.put("body " + swaps.getKey() + " " + b.combination(), Integer.toString(b.model()));
			}
		}
		for (SavedFieldDefs.Field field : export.fields) {
			if (!field.path().contains("+")) continue;
			for (SavedFieldDefs.Value v : field.values()) {
				int slash = v.text().indexOf('/');
				if (slash < 0) continue;
				String zero = v.text().substring(0, slash) + "/0".repeat(field.path().split("\\+").length - 1);
				if (zero.equals(v.text())) continue;
				Map<String, String> mine = partsByValue.getOrDefault(field.property() + "=" + v.text(), Map.of());
				Map<String, String> base = partsByValue.get(field.property() + "=" + zero);
				if (base != null && mine.equals(base)) export.failedValues.add(field.property() + "=" + v.text());
			}
		}
		for (List<FieldPart> parts : export.fieldParts.values()) {
			parts.removeIf(p -> export.failedValues.contains(p.property() + "=" + p.value()));
		}
		for (List<BodySwap> swaps : export.bodySwaps.values()) {
			swaps.removeIf(b -> export.failedValues.contains(b.property() + "=" + b.value()));
		}
	}

	/**
	 * Blocks with saved fields (after {@link #dropRedundantJoinedValues}): a multipart blockstate (the base look by meta and changing fields, plus parts). Each
	 * part is listed once: meta values that only differ in their rotation share it (the rotation is applied by meta,
	 * {@code bta_y_rotation}), and a part that is the same for several looks (a sign picture on every colour of painted
	 * sign) lists all their meta values. A painted sign post has 16 facings x 16 colours: 60 parts instead of 11,520.
	 */
	static JsonObject fieldBlockState(String modelBase, BlockExport export) {
		// meta values by base look, and by rotation
		Map<Integer, List<Integer>> metasByIndex = new LinkedHashMap<>();
		Map<Float, List<Integer>> metasByRotation = new TreeMap<>();
		for (int meta = 0; meta < PackExporter.META_VALUES; meta++) {
			metasByIndex.computeIfAbsent(export.modelIndexByMeta[meta], k -> new ArrayList<>()).add(meta);
			float y = export.yRotationByMeta[meta];
			if (y != 0) metasByRotation.computeIfAbsent(y, k -> new ArrayList<>()).add(meta);
		}
		// parts (by when-without-meta and model) with the meta values they apply to, in first-seen order
		Map<String, JsonObject> whens = new LinkedHashMap<>();
		Map<String, String> models = new HashMap<>();
		Map<String, SortedSet<Integer>> metas = new HashMap<>();
		for (Map.Entry<Integer, List<Integer>> group : metasByIndex.entrySet()) {
			int index = group.getKey();
			Map<Map<String, String>, Integer> fieldModels = export.fieldModels.getOrDefault(index, Map.of(Map.of(), index));
			for (Map.Entry<Map<String, String>, Integer> model : fieldModels.entrySet()) {
				List<BodySwap> swaps = export.bodySwaps.getOrDefault(index, List.of()).stream()
						.filter(b -> b.combination().equals(model.getKey())).toList();
				SavedFieldDefs.Field field = swaps.isEmpty() ? null : export.fields.stream()
						.filter(f -> f.property().equals(swaps.get(0).property())).findFirst().orElse(null);
				if (field == null) {
					addPart(whens, models, metas, model.getKey(), null, null, modelBase + "/" + model.getValue(), group.getValue());
					continue;
				}
				// the values that swap the block's look get their model, the others (and the default) the base one; the
				// map only knows recorded values and the default, so listing them covers every saved value
				Map<Integer, List<String>> swapped = new TreeMap<>();
				Set<String> swappedValues = new HashSet<>();
				for (BodySwap b : swaps) {
					if (!b.property().equals(field.property())) continue; // one field per block (the jar's plant)
					swapped.computeIfAbsent(b.model(), k -> new ArrayList<>()).add(b.value());
					swappedValues.add(b.value());
				}
				List<String> plain = new ArrayList<>();
				plain.add(field.defaultValue());
				for (SavedFieldDefs.Value v : field.values()) {
					String text = v.text();
					if (text.equals(field.defaultValue()) || swappedValues.contains(text)) continue;
					if (export.failedValues.contains(field.property() + "=" + text)) continue;
					plain.add(text);
				}
				addPart(whens, models, metas, model.getKey(), field.property(), String.join("|", plain), modelBase + "/" + model.getValue(), group.getValue());
				for (Map.Entry<Integer, List<String>> s : swapped.entrySet()) {
					addPart(whens, models, metas, model.getKey(), field.property(), String.join("|", s.getValue()), modelBase + "/" + s.getKey(), group.getValue());
				}
			}
			for (FieldPart p : export.fieldParts.getOrDefault(index, List.of())) {
				addPart(whens, models, metas, p.combination(), p.property(), p.value(), p.model(), group.getValue());
			}
		}
		JsonArray multipart = new JsonArray();
		for (Map.Entry<String, JsonObject> part : whens.entrySet()) {
			JsonObject when = new JsonObject();
			SortedSet<Integer> m = metas.get(part.getKey());
			if (m.size() < PackExporter.META_VALUES) when.addProperty("meta", join(m));
			part.getValue().entrySet().forEach(e -> when.add(e.getKey(), e.getValue()));
			JsonObject apply = new JsonObject();
			apply.addProperty("model", models.get(part.getKey()));
			JsonObject out = new JsonObject();
			if (!when.isEmpty()) out.add("when", when); // a part for every look (the gold mesh's frame)
			out.add("apply", apply);
			multipart.add(out);
		}
		JsonObject blockState = new JsonObject();
		if (!metasByRotation.isEmpty()) {
			JsonObject rotation = new JsonObject();
			metasByRotation.forEach((y, m) -> rotation.addProperty(Float.toString(y), join(m)));
			blockState.add("bta_y_rotation", rotation);
		}
		blockState.add("multipart", multipart);
		return blockState;
	}

	private static void addPart(Map<String, JsonObject> whens, Map<String, String> models, Map<String, SortedSet<Integer>> metas,
								Map<String, String> properties, String property, String value, String model, List<Integer> forMetas) {
		JsonObject when = new JsonObject();
		properties.forEach(when::addProperty);
		if (property != null) when.addProperty(property, value);
		String key = when + "|" + model;
		whens.putIfAbsent(key, when);
		models.putIfAbsent(key, model);
		metas.computeIfAbsent(key, k -> new TreeSet<>()).addAll(forMetas);
	}

	/** The meta values that look like {@code index} turned by {@code y}. */
	private static List<Integer> metasLike(BlockExport export, int index, float y) {
		List<Integer> metas = new ArrayList<>();
		for (int m = 0; m < PackExporter.META_VALUES; m++) {
			if (export.modelIndexByMeta[m] == index && export.yRotationByMeta[m] == y) metas.add(m);
		}
		return metas;
	}

	private static String join(Collection<Integer> metas) {
		StringBuilder out = new StringBuilder();
		for (int m : metas) out.append(out.length() == 0 ? "" : "|").append(m);
		return out.toString();
	}

	/** Queues recording the font (once per export), a few characters per unit. */
	void queueFont() {
		if (fontWork != null) return;
		fontWork = new ArrayDeque<>();
		for (int start = 0; start < FONT_END; start += FONT_CHARS_PER_UNIT) {
			int from = start;
			fontWork.add(() -> {
				for (int c = from; c < Math.min(from + FONT_CHARS_PER_UNIT, FONT_END); c++) {
					JsonArray glyph = signText.fontChar((char) c);
					if (glyph != null) fontChars.add(Integer.toString(c), glyph);
				}
			});
		}
		fontWork.add(() -> fontWork.addAll(signText.fontOutlineWork(fontChars))); // after all characters
	}

	boolean hasFontWork() {
		return fontWork != null && !fontWork.isEmpty();
	}

	Runnable pollFontWork() {
		return fontWork.poll();
	}

	void clearFontWork() {
		fontWork.clear();
	}

	/**
	 * Where the block's text lines sit for a base look: each line is recorded with an "A" and the glyph's corners
	 * matched to the font's (BTA centres a line at minus half its width, rounded up then halved as an integer). The
	 * text colours (by saved colour index, plain and glowing) are recorded once per block.
	 */
	void queueTextLines(BlockExport export, Block<?> block, int meta, int index) {
		SignText.TextDeclaration text = export.text;
		double[][] lines = new double[text.lines().length][];
		export.textLines.put(index, lines);
		for (int k = 0; k < lines.length; k++) {
			int line = k;
			export.fieldWork.add(() -> {
				CompoundTag tag = new CompoundTag();
				tag.putString(text.lines()[line], "A");
				List<TileEntityRecorder.Quad> glyphs = signText.recordText(block, meta, tag);
				JsonArray a = signText.fontChar('A');
				if (glyphs.size() != 1 || a == null || a.size() < 10) {
					warnings.add(block.namespaceId() + ": text line " + (line + 1) + " not found (" + glyphs.size() + " glyphs)");
					return;
				}
				double advance = a.get(0).getAsDouble();
				int penX = -((int) Math.ceil(advance) / 2);
				double[] x = {a.get(1).getAsDouble(), a.get(2).getAsDouble()}, y = {a.get(3).getAsDouble(), a.get(4).getAsDouble()};
				int[][] mesh = {{0, 1}, {1, 1}, {1, 0}, {0, 0}};
				List<double[]> from = new ArrayList<>(), to = new ArrayList<>();
				float[] p = glyphs.get(0).xyz();
				for (int c = 0; c < 4; c++) {
					from.add(new double[] {penX + x[mesh[c][0]], y[mesh[c][1]]});
					to.add(new double[] {p[c * 3], p[c * 3 + 1], p[c * 3 + 2]});
				}
				lines[line] = SignText.solveLine(from, to);
				if (lines[line] == null) warnings.add(block.namespaceId() + ": text line " + (line + 1) + " doesn't map to the sign");
			});
		}
		if (export.textColors[0] != null) return;
		for (int i = 0; i < 32; i++) {
			int color = i & 15;
			boolean glow = i >= 16;
			export.fieldWork.add(() -> {
				CompoundTag tag = new CompoundTag();
				tag.putString(text.lines()[0], "A");
				tag.putInt(text.colorKey(), color);
				tag.putBoolean(text.glowKey(), glow);
				List<TileEntityRecorder.Quad> glyphs = signText.recordText(block, meta, tag);
				String hex = glyphs.isEmpty() ? "#000000" : ValueFormat.hex(glyphs.get(0).argb());
				(glow ? export.glowColors : export.textColors)[color] = hex;
			});
		}
	}

	void addPixelsRule(String key, BlockExport export) {
		FlagPixels.PixelsDeclaration pixels = export.pixels;
		JsonObject rule = new JsonObject();
		rule.addProperty("type", "pixels");
		rule.addProperty("path", pixels.key());
		rule.addProperty("width", pixels.width());
		rule.addProperty("height", pixels.height());
		rule.addProperty("bits", 2);
		rule.addProperty("paletteList", "Items");
		rule.addProperty("paletteSlotKey", "Slot");
		rule.addProperty("paletteIdKey", "id");
		rule.addProperty("paletteDamageKey", "Damage");
		rule.addProperty("paletteItem", Items.DYE.id);
		rule.add("colors", FlagPixels.flagColors());
		rule.addProperty("texture", WHITE_TEXTURE);
		rule.addProperty("switchPath", pixels.switchKey());
		rule.addProperty("switchDefault", "0"); // BTA reads a missing Flip as false
		// surfaces by switch value for meta 0's look; "<meta>|<switch>" for meta values that look different
		int base = export.modelIndexByMeta[0];
		JsonObject surfaces = new JsonObject();
		export.pixelSurfaces.getOrDefault(base, new JsonObject()).entrySet().forEach(e -> surfaces.add(e.getKey(), e.getValue()));
		for (int meta = 1; meta < PackExporter.META_VALUES; meta++) {
			int index = export.modelIndexByMeta[meta];
			JsonObject own = export.pixelSurfaces.get(index);
			if (index == base || own == null) continue;
			for (var e : own.entrySet()) surfaces.add(meta + "|" + e.getKey(), e.getValue());
		}
		rule.add("surfaces", surfaces);
		attachmentRules.computeIfAbsent(key, k -> new JsonArray()).add(rule);
		addWhiteTexture();
	}

	private void addWhiteTexture() {
		if (images.containsKey("assets/" + PackExporter.NAMESPACE + "/textures/block/te/white.png")) return;
		BufferedImage white = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) white.setRGB(x, y, 0xFFFFFFFF);
		images.put("assets/" + PackExporter.NAMESPACE + "/textures/block/te/white.png", white);
	}

	void addTextRule(String key, BlockExport export) {
		SignText.TextDeclaration text = export.text;
		JsonArray transforms = new JsonArray();
		Set<String> done = new HashSet<>();
		for (int meta = 0; meta < PackExporter.META_VALUES; meta++) {
			int index = export.modelIndexByMeta[meta];
			float y = export.yRotationByMeta[meta];
			double[][] lines = export.textLines.get(index);
			if (lines == null || !done.add(index + "|" + y)) continue;
			String metas = join(metasLike(export, index, y));
			JsonArray lineMaps = new JsonArray();
			for (double[] line : lines) {
				if (line == null) {
					lineMaps.add(JsonNull.INSTANCE);
					continue;
				}
				JsonArray matrix = new JsonArray();
				for (float v : SignText.turnLine(line, y)) matrix.add(Math.round(v * 1e7) / 1e7);
				lineMaps.add(matrix);
			}
			JsonObject when = new JsonObject();
			when.addProperty("meta", metas);
			JsonObject transform = new JsonObject();
			transform.add("when", when);
			transform.add("lines", lineMaps);
			transforms.add(transform);
		}
		if (transforms.isEmpty()) return;
		JsonObject rule = new JsonObject();
		rule.addProperty("type", "text");
		JsonArray lineKeys = new JsonArray();
		for (String line : text.lines()) lineKeys.add(line);
		rule.add("lines", lineKeys);
		rule.addProperty("colorPath", text.colorKey());
		rule.addProperty("glowPath", text.glowKey());
		// glowing sign text gets an outline with the Fancy text outline setting (the exporting player's choice)
		rule.addProperty("glowOutline", GameSettings.TEXT_OUTLINE_QUALITY.value == TextOutlineQuality.FANCY);
		JsonArray colors = new JsonArray(), glows = new JsonArray();
		for (int i = 0; i < 16; i++) {
			colors.add(export.textColors[i] == null ? "#000000" : export.textColors[i]);
			glows.add(export.glowColors[i] == null ? "#ffffff" : export.glowColors[i]);
		}
		rule.add("colors", colors);
		rule.add("glowColors", glows);
		rule.add("transforms", transforms);
		attachmentRules.computeIfAbsent(key, k -> new JsonArray()).add(rule);
	}

	void addAttachmentRules(String key, BlockExport export) {
		JsonArray attachments = new JsonArray();
		for (HeldItems.Attachment attachment : export.attachments) {
			JsonArray transforms = new JsonArray();
			Set<String> done = new HashSet<>();
			for (int meta = 0; meta < PackExporter.META_VALUES; meta++) {
				int index = export.modelIndexByMeta[meta];
				float y = export.yRotationByMeta[meta];
				if (!done.add(index + "|" + y)) continue;
				String metas = join(metasLike(export, index, y));
				for (Map.Entry<Map<String, String>, double[]> t : export.attachmentTransforms.getOrDefault(index, Map.of()).entrySet()) {
					JsonObject when = new JsonObject();
					when.addProperty("meta", metas);
					t.getKey().forEach(when::addProperty);
					JsonArray matrix = new JsonArray();
					for (float v : HeldItems.blockMatrix(t.getValue(), y)) matrix.add(Math.round(v * 1e6) / 1e6);
					JsonObject transform = new JsonObject();
					transform.add("when", when);
					transform.add("matrix", matrix);
					transforms.add(transform);
				}
			}
			if (transforms.isEmpty()) continue;
			JsonObject a = new JsonObject();
			a.addProperty("path", attachment.path());
			a.addProperty("variantPath", attachment.variantPath());
			a.add("transforms", transforms);
			attachments.add(a);
		}
		if (!attachments.isEmpty()) attachmentRules.computeIfAbsent(key, k -> new JsonArray()).addAll(attachments);
	}

	void addTileEntityRule(String key, BlockExport export) {
		JsonArray fields = new JsonArray();
		for (SavedFieldDefs.Field f : export.fields) {
			JsonObject field = new JsonObject();
			field.addProperty("property", f.property());
			field.addProperty("path", f.path());
			field.addProperty("default", f.defaultValue());
			JsonArray values = new JsonArray();
			for (SavedFieldDefs.Value v : f.values()) {
				if (!export.failedValues.contains(f.property() + "=" + v.text())) values.add(v.text());
			}
			field.add("values", values);
			fields.add(field);
		}
		JsonObject rule = new JsonObject();
		rule.add("fields", fields);
		tileEntityRules.add(key, rule);
	}

	/**
	 * Adds {@code btaBlockEntities.json} and {@code btaFont.json} to the pack's texts (what {@code finishBlock} and the
	 * recordings collected). {@code itemModels}: the item looks attachments pick their model from.
	 */
	void writeRules(Map<String, String> texts, JsonObject itemModels) {
		for (Map.Entry<String, JsonArray> e : attachmentRules.entrySet()) {
			JsonObject rule = tileEntityRules.has(e.getKey()) ? tileEntityRules.getAsJsonObject(e.getKey()) : new JsonObject();
			for (var a : e.getValue()) if (!a.getAsJsonObject().has("type")) a.getAsJsonObject().add("models", itemModels);
			rule.add("attachments", e.getValue());
			tileEntityRules.add(e.getKey(), rule);
		}
		if (tileEntityRules.size() > 0) texts.put("assets/minecraft/btaBlockEntities.json", PackExporter.GSON.toJson(tileEntityRules));
		if (fontChars.size() > 0) {
			JsonObject font = new JsonObject();
			JsonArray pages = new JsonArray();
			for (String page : signText.fontPageKeys) pages.add(page);
			font.add("pages", pages);
			font.add("chatColors", SignText.chatColors());
			font.addProperty("outlinePage", SignText.FONT_OUTLINE_KEY);
			font.addProperty("white", WHITE_TEXTURE); // underlines and strikethroughs
			addWhiteTexture();
			font.add("chars", fontChars);
			texts.put("assets/minecraft/btaFont.json", PackExporter.GSON.toJson(font));
		}
	}

}
