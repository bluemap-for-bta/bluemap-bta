package bluemapbta.exporter.export;

import bluemapbta.exporter.ExporterMod;
import bluemapbta.exporter.export.BlockFaceExporter.Face;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.nbt.tags.CompoundTag;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.core.block.Block;

import java.util.List;
import java.util.Map;

/**
 * The work on one metadata value of a block: renders it, finds out whether it looks like one done before (most do:
 * then its model is reused), and otherwise builds its model and queues what its saved tile entity data needs.
 */
final class BlockMetaExporter {

	private final BlockFaceExporter blockFaceExporter;
	private final TileEntityCapture tileEntityCapture;
	private final SavedFieldRules savedFieldRules;
	private final FlagPixels flagPixels;
	private final List<String> warnings;

	BlockMetaExporter(BlockFaceExporter blockFaceExporter, TileEntityCapture tileEntityCapture, SavedFieldRules savedFieldRules,
					  FlagPixels flagPixels, List<String> warnings) {
		this.blockFaceExporter = blockFaceExporter;
		this.tileEntityCapture = tileEntityCapture;
		this.savedFieldRules = savedFieldRules;
		this.flagPixels = flagPixels;
		this.warnings = warnings;
	}

	void export(BlockExport export, Block<?> block, BlockModel<?> model, int meta) {
		List<Face> faces = blockFaceExporter.renderFaces(block, model, meta, PackExporter.POSITIONS[0]);
		int[] tints = blockFaceExporter.faceTints(export, model, meta, faces);

		// Most meta values of a block look the same: if this one renders exactly like an earlier one (faces, which
		// of them are tinted, particle texture), reuse its model instead of building it again
		IconCoordinate particle = blockFaceExporter.particleTexture(model, meta, faces);
		JsonArray tileEntityQuads = export.hasTileEntity ? recordTileEntity(export, block, meta) : null;
		String renderKey = BlockFaceExporter.renderKey(faces, tints, particle) + (tileEntityQuads == null ? ""
				: "|te" + export.tileEntityLookKeys.computeIfAbsent(tileEntityQuads, TileEntityCapture::lookKey));
		int[] blockTints = blockFaceExporter.blockTints(faces, tints, export.blockColor);
		Integer known = export.modelIndexByRender.get(renderKey);
		if (known != null) {
			export.modelIndexByMeta[meta] = known;
			export.yRotationByMeta[meta] = export.yRotationByRender.getOrDefault(renderKey, 0f);
			export.tintByMeta[meta] = blockFaceExporter.recordedTint(block, meta, blockTints);
			return;
		}

		// BTA shifts some plants by a position-dependent offset. If the other positions give the same faces
		// shifted by the expected amounts, remove the offset and let BlueMap apply its own random offset.
		double[] offset = blockFaceExporter.positionOffset(block, model, meta, faces);
		if (offset != null) {
			faces = BlockFaceExporter.translate(faces, -offset[0], -offset[1], -offset[2]);
			export.randomOffset = true;
		}

		// a look drawn only by a tile entity that is an earlier one turned (signs and statues turn in 22.5 degree
		// steps): reuse that model, turned by the variant (any angle; BlueMap applies it as a matrix)
		boolean tileEntityOnly = faces.isEmpty() && tileEntityQuads != null && !tileEntityQuads.isEmpty();
		if (tileEntityOnly) {
			for (Map.Entry<JsonArray, Integer> look : export.tileEntityLookModels) {
				float y = TileEntityCapture.turnedBy(look.getKey(), tileEntityQuads);
				if (Float.isNaN(y)) continue;
				export.modelIndexByMeta[meta] = look.getValue();
				export.yRotationByMeta[meta] = y;
				export.tintByMeta[meta] = -1;
				export.modelIndexByRender.put(renderKey, look.getValue());
				export.yRotationByRender.put(renderKey, y);
				return;
			}
		}

		export.tintByMeta[meta] = blockFaceExporter.recordedTint(block, meta, blockTints);
		int index = blockFaceExporter.modelIndex(export, block, model, meta, faces, tints, tileEntityQuads);
		export.modelIndexByMeta[meta] = index;
		if (tileEntityOnly) export.tileEntityLookModels.add(Map.entry(tileEntityQuads, index));
		if (export.text != null && tileEntityQuads != null && !export.textLines.containsKey(index)) {
			savedFieldRules.queueTextLines(export, block, meta, index);
		}
		// the pattern's surfaces for each look (a flag on a wall hangs differently from one on a pole)
		if (export.pixels != null && tileEntityQuads != null && !export.pixelSurfaces.containsKey(index)) {
			JsonObject surfaces = new JsonObject();
			export.pixelSurfaces.put(index, surfaces);
			for (boolean on : new boolean[] {true, false}) {
				export.fieldWork.add(() -> {
					CompoundTag tag = new CompoundTag();
					tag.putBoolean(export.pixels.switchKey(), on);
					surfaces.add(on ? "1" : "0", flagPixels.pixelSurfaces(block, meta, tag));
				});
			}
		}
		if (!export.fields.isEmpty() && tileEntityQuads != null && !export.fieldModels.containsKey(index)) {
			try {
				savedFieldRules.recordFields(export, block, model, meta, faces, tints, index, tileEntityQuads);
			} catch (Throwable t) {
				warnings.add(block.namespaceId() + ": recording saved fields failed: " + t);
				ExporterMod.LOGGER.warn("BlueMap for BTA: recording the saved fields of {} failed", block.namespaceId(), t);
				export.fields = List.of();
			}
		}
		export.modelIndexByRender.put(renderKey, index);
	}

	/** The block's tile entity look at this meta value as model quads, or null (the block is then drawn without one). */
	private JsonArray recordTileEntity(BlockExport export, Block<?> block, int meta) {
		try {
			// meta values often record exactly the same (a multiblock preview of tens of thousands of faces looks
			// the same for every meta with the same facing): convert each distinct recording once
			List<TileEntityRecorder.Quad> recorded = tileEntityCapture.record(block, meta, null);
			long hash = TileEntityCapture.recordingHash(recorded);
			JsonArray quads = export.tileEntityLookByRecording.get(hash);
			if (quads == null) {
				quads = tileEntityCapture.toModelQuads(block.namespaceId().toString(), recorded);
				export.tileEntityLookByRecording.put(hash, quads);
			}
			return quads;
		} catch (Throwable t) {
			export.hasTileEntity = false;
			warnings.add(block.namespaceId() + ": recording its tile entity failed: " + t);
			return null;
		}
	}

}
