package bluemapbta.exporter.export;

import com.google.gson.JsonObject;
import net.minecraft.client.render.block.color.BlockColor;
import net.minecraft.client.render.block.color.BlockColorDispatcher;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.core.block.Block;
import net.minecraft.core.util.collection.NamespaceID;
import net.minecraft.core.util.helper.Side;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Fluids go to BlueMap's liquid renderer, which shapes the surface from the neighboring fluid levels (BTA keeps the
 * level in the metadata) and hides faces between blocks of the same fluid. The textures are the ones BTA draws on the
 * top (still) and sides (flowing) of a lone source block.
 */
final class FluidExporter {

	private final BlockFaceExporter blockFaceExporter;
	private final BlockColorDispatcher colors = BlockColorDispatcher.getInstance();
	private final Map<String, String> files;
	private final JsonObject blockColors, blockProperties;
	/** Blocks of one fluid (still and flowing water) share a material; the group is named after its first block. */
	private final Map<Object, String> fluidGroups = new HashMap<>();

	/**
	 * @param files           JSON files by zip path; the fluid's model and blockstate are added here
	 * @param blockColors     the pack's block colours, by block id
	 * @param blockProperties the pack's block properties, by block id
	 */
	FluidExporter(BlockFaceExporter blockFaceExporter, Map<String, String> files, JsonObject blockColors, JsonObject blockProperties) {
		this.blockFaceExporter = blockFaceExporter;
		this.files = files;
		this.blockColors = blockColors;
		this.blockProperties = blockProperties;
	}

	void export(Block<?> block, BlockModel<?> model) {
		List<BlockFaceExporter.Face> faces = blockFaceExporter.renderFaces(block, model, 0, PackExporter.POSITIONS[0]);
		IconCoordinate still = null, flow = null;
		int tint = -1;
		BlockColor blockColor = colors.getDispatch(block);
		for (BlockFaceExporter.Face face : faces) {
			if (face.side() == Side.posY && still == null) still = face.icon();
			if (face.side() == Side.posX && flow == null) flow = face.icon();
			if (tint < 0) tint = blockFaceExporter.faceTint(face, blockColor, model, 0);
		}
		if (still == null) still = flow;
		if (flow == null) flow = still;
		if (still == null) throw new IllegalStateException("fluid draws no faces");
		blockFaceExporter.usedIcons.add(still);
		blockFaceExporter.usedIcons.add(flow);

		NamespaceID id = block.namespaceId();
		String modelPath = PackExporter.NAMESPACE + ":extracted/" + id.namespace() + "/" + id.value() + "/fluid";
		JsonObject textures = new JsonObject();
		boolean opaquePass = model.renderLayer() == 0;
		textures.addProperty("particle", blockFaceExporter.texturePath(still, opaquePass));
		textures.addProperty("still", blockFaceExporter.texturePath(still, opaquePass));
		textures.addProperty("flow", blockFaceExporter.texturePath(flow, opaquePass));
		JsonObject modelJson = new JsonObject();
		modelJson.add("textures", textures);
		files.put("assets/" + PackExporter.NAMESPACE + "/models/extracted/" + id.namespace() + "/" + id.value() + "/fluid.json", PackExporter.GSON.toJson(modelJson));

		JsonObject variant = new JsonObject();
		variant.addProperty("renderer", "bluemap:liquid");
		variant.addProperty("model", modelPath);
		JsonObject variants = new JsonObject();
		variants.add("", variant);
		JsonObject blockState = new JsonObject();
		blockState.add("variants", variants);
		files.put("assets/" + id.namespace() + "/blockstates/" + id.value() + ".json", PackExporter.GSON.toJson(blockState));

		String key = id.toString();
		String function = blockFaceExporter.colorizers.colorFunction(blockColor);
		if (tint >= 0) blockColors.addProperty(key, function != null ? function : ValueFormat.hex(tint));
		JsonObject props = new JsonObject();
		props.addProperty("fluid", fluidGroups.computeIfAbsent(block.getMaterial(), material -> key));
		blockFaceExporter.addOcclusion(props, block);
		blockProperties.add(key, props);
	}

}
