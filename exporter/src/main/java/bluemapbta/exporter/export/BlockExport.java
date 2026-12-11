package bluemapbta.exporter.export;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.render.block.color.BlockColor;
import net.minecraft.core.util.collection.NamespaceID;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The state of exporting one block (or its retro look): per-meta results, models and saved-field recordings. */
final class BlockExport {
	final BlockColor blockColor;
	/** The id the export is written under (see {@link PackExporter#exportIdOf}), and whether it's the retro look. */
	final NamespaceID id;
	final boolean retro;
	final Map<String, Integer> modelIndex = new HashMap<>();
	/** Model index by exact render (see {@link BlockFaceExporter#renderKey}), to skip rebuilding identical meta values. */
	final Map<String, Integer> modelIndexByRender = new HashMap<>();
	/** Tile entity looks by recording (see {@link TileEntityCapture#recordingHash}), and their look keys. */
	final Map<Long, JsonArray> tileEntityLookByRecording = new HashMap<>();
	final Map<JsonArray, String> tileEntityLookKeys = new IdentityHashMap<>();
	final List<String> models = new ArrayList<>();
	final int[] modelIndexByMeta = new int[PackExporter.META_VALUES];
	/** Tint per metadata value (RGB), or -1 if none. */
	final int[] tintByMeta = new int[PackExporter.META_VALUES];
	boolean randomOffset;
	boolean cullsIdentical;
	/** Drawn (also) by a tile entity renderer: its recorded look is added to each meta's model. */
	boolean hasTileEntity;
	/** Variant rotation around the vertical axis (degrees) per meta: the model is an earlier meta's look turned. */
	final float[] yRotationByMeta = new float[PackExporter.META_VALUES];
	final Map<String, Float> yRotationByRender = new HashMap<>();
	/** Meta values' ambient occlusion probe results (see BlockFaceExporter), null until probed. */
	final Boolean[] ambientOcclusionByMeta = new Boolean[PackExporter.META_VALUES];
	/** Tile-entity-only looks so far (model quads) with their model index, to find turned copies. */
	final List<Map.Entry<JsonArray, Integer>> tileEntityLookModels = new ArrayList<>();

	/** Saved tile entity fields that change the look (layer 2); empty if none. */
	List<SavedFieldDefs.Field> fields = List.of();
	/** Per field: true if its values only add to the look (parts), false if they change it (whole models). */
	boolean[] additive;
	/** By base model (the default look's index): model index per combination of the changing fields' values. */
	final Map<Integer, Map<Map<String, String>, Integer>> fieldModels = new HashMap<>();
	/** Models attached by saved data (a statue's held item), and their transforms by base model and properties. */
	List<HeldItems.Attachment> attachments = List.of();
	final Map<Integer, Map<Map<String, String>, double[]>> attachmentTransforms = new HashMap<>();
	/** Saved text drawn on the block (layer 3), its line maps by base model, and its colours by colour index. */
	SignText.TextDeclaration text;
	final Map<Integer, double[][]> textLines = new HashMap<>();
	final String[] textColors = new String[16], glowColors = new String[16];
	/** A pixel image drawn from saved data (flag pattern), and its surfaces by model index, then switch value. */
	FlagPixels.PixelsDeclaration pixels;
	final Map<Integer, JsonObject> pixelSurfaces = new HashMap<>();
	/** Queued saved-field recordings, one per export step. */
	final Deque<Runnable> fieldWork = new ArrayDeque<>();
	/** Field values ({@code property=value}) whose recording failed: left out, so the map shows the default. */
	final Set<String> failedValues = new HashSet<>();
	/** By base model: parts added for an additive field's value, per combination of the changing fields. */
	final Map<Integer, List<SavedFieldRules.FieldPart>> fieldParts = new HashMap<>();
	/** By base model: values of an additive field that also change the block's own look (see SavedFieldRules). */
	final Map<Integer, List<SavedFieldRules.BodySwap>> bodySwaps = new HashMap<>();

	/** Same model and same rotation: same look (for the neighbor table's meta classes). */
	int[] lookClassByMeta() {
		int[] classes = new int[PackExporter.META_VALUES];
		for (int m = 0; m < PackExporter.META_VALUES; m++) classes[m] = modelIndexByMeta[m] * 1024 + Math.round(yRotationByMeta[m] * 2);
		return classes;
	}

	BlockExport(BlockColor blockColor, NamespaceID id, boolean retro) {
		this.blockColor = blockColor;
		this.id = id;
		this.retro = retro;
	}

	void writeColors(String key, JsonObject blockColors, BlockColorizers colorizers) {
		String function = colorizers.colorFunction(blockColor);
		int first = -1;
		boolean uniform = true;
		for (int tint : tintByMeta) {
			if (tint < 0) continue;
			if (first < 0) first = tint;
			else if (tint != first) uniform = false;
		}
		if (first < 0) return;
		if (function != null) {
			blockColors.addProperty(key, function); // coloured by climate and season on the map
			return;
		}
		if (uniform) {
			blockColors.addProperty(key, ValueFormat.hex(first));
			return;
		}
		for (int meta = 0; meta < PackExporter.META_VALUES; meta++) {
			if (tintByMeta[meta] >= 0) blockColors.addProperty(key + "[meta=" + meta + "]", ValueFormat.hex(tintByMeta[meta]));
		}
	}
}
