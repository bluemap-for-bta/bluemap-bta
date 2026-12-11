package bluemapbta.registryexport;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.core.Global;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.block.material.MaterialColor;
import net.minecraft.core.data.registry.Registries;
import net.minecraft.core.world.Dimension;
import net.minecraft.core.world.World;
import net.minecraft.core.world.biome.Biome;
import net.minecraft.core.world.type.WorldType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.WorldServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Writes the live BTA registries (blocks, biomes, dimensions) to {@code config/bluemap-bta/bta-registry.json}
 * once the server has started (called from {@code MinecraftServerMixin}). BTA saves don't record which numeric block
 * id belongs to which block, and mods can assign ids per server, so BlueMap needs this table from the running game.
 * See {@code FORMAT.md}.
 */
public final class RegistryExport {

	public static final String MOD_ID = "bluemap-bta-registry-export";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	/** Bump when the JSON layout changes incompatibly. */
	public static final int FORMAT_VERSION = 1;

	/** Block metadata is stored in one byte per block. */
	private static final int META_VALUES = 256;

	private static final List<Consumer<MinecraftServer>> AFTER_EXPORT = new CopyOnWriteArrayList<>();

	private RegistryExport() {}

	/**
	 * Registers a listener that runs on the server thread after each export attempt (successful or not), once the
	 * server has started and its worlds are loaded. Other modules use this to start work that reads the export.
	 */
	public static void afterExport(Consumer<MinecraftServer> listener) {
		AFTER_EXPORT.add(listener);
	}

	public static void export(MinecraftServer server) {
		Path file = FabricLoader.getInstance().getConfigDir().resolve("bluemap-bta").resolve("bta-registry.json");
		try {
			JsonObject root = new JsonObject();
			root.addProperty("format", FORMAT_VERSION);
			root.add("game", game());
			root.add("mods", mods());
			root.add("blocks", blocks());
			root.add("biomes", biomes());
			root.add("dimensions", dimensions(server));
			write(file, root);
			LOGGER.info("Wrote BTA registry export to {}", file);
		} catch (IOException | RuntimeException e) {
			LOGGER.error("Failed to write BTA registry export to {}", file, e);
		}
		for (Consumer<MinecraftServer> listener : AFTER_EXPORT) {
			try {
				listener.accept(server);
			} catch (RuntimeException e) {
				LOGGER.error("Registry export listener failed", e);
			}
		}
	}

	private static JsonObject game() {
		JsonObject game = new JsonObject();
		game.addProperty("version", Global.VERSION);
		game.addProperty("saveVersion", Global.CURRENT_SAVE_VERSION);
		game.addProperty("chunkVersion", Global.CURRENT_CHUNK_VERSION);
		return game;
	}

	private static JsonArray mods() {
		JsonArray mods = new JsonArray();
		FabricLoader.getInstance().getAllMods().stream()
				.map(ModContainer::getMetadata)
				.sorted(Comparator.comparing(meta -> meta.getId()))
				.forEach(meta -> {
					JsonObject mod = new JsonObject();
					mod.addProperty("id", meta.getId());
					mod.addProperty("version", meta.getVersion().getFriendlyString());
					mods.add(mod);
				});
		return mods;
	}

	private static JsonArray blocks() {
		JsonArray blocks = new JsonArray();
		List<Block<?>> sorted = Blocks.blockMap.values().stream()
				.sorted(Comparator.comparingInt(Block::id))
				.collect(Collectors.toList());

		for (Block<?> block : sorted) {
			int id = block.id();
			JsonObject entry = new JsonObject();
			entry.addProperty("id", id);
			entry.addProperty("key", block.namespaceId().toString());
			entry.addProperty("translationKey", block.getKey());
			entry.addProperty("logic", block.getLogic().getClass().getName());
			entry.addProperty("solid", Blocks.solid[id]);
			entry.addProperty("translucent", Blocks.translucent[id]);
			entry.addProperty("lightBlock", Blocks.lightBlock[id]);
			entry.addProperty("lightEmission", Blocks.lightEmission[id]);
			entry.addProperty("hasTileEntity", Blocks.isEntityTile[id]);
			entry.add("mapColor", mapColors(block));
			blocks.add(entry);
		}
		return blocks;
	}

	/**
	 * Map colour for metadata 0 as {@code "default"}, plus every metadata value whose colour differs from it.
	 * Index 0 is BTA's "none" colour (not drawn on maps) and is written as {@code null}.
	 */
	private static JsonObject mapColors(Block<?> block) {
		JsonObject colors = new JsonObject();
		int defaultIndex = MaterialColor.getColorIndexFromBlock(block, 0);
		colors.addProperty("default", formatColor(defaultIndex));
		JsonObject byMeta = new JsonObject();
		for (int meta = 1; meta < META_VALUES; meta++) {
			int index = MaterialColor.getColorIndexFromBlock(block, meta);
			if (index != defaultIndex) byMeta.addProperty(Integer.toString(meta), formatColor(index));
		}
		if (byMeta.size() > 0) colors.add("byMeta", byMeta);
		return colors;
	}

	private static String formatColor(int colorIndex) {
		if (colorIndex == 0) return null;
		return String.format("#%06x", MaterialColor.getColorFromIndex(colorIndex) & 0xFFFFFF);
	}

	private static JsonArray biomes() {
		JsonArray biomes = new JsonArray();
		for (Biome biome : Registries.BIOMES) {
			JsonObject entry = new JsonObject();
			entry.addProperty("key", Registries.BIOMES.getKey(biome));
			entry.addProperty("numericId", Registries.BIOMES.getNumericIdOfItem(biome));
			entry.addProperty("temperature", biome.defaultTemperature);
			entry.addProperty("humidity", biome.defaultHumidity);
			entry.addProperty("color", String.format("#%06x", biome.color & 0xFFFFFF));
			biomes.add(entry);
		}
		return biomes;
	}

	private static JsonArray dimensions(MinecraftServer server) {
		JsonArray dimensions = new JsonArray();
		for (Map.Entry<Integer, Dimension> dim : Dimension.getDimensionList().int2ObjectEntrySet().stream()
				.map(e -> Map.entry(e.getIntKey(), e.getValue()))
				.sorted(Map.Entry.comparingByKey())
				.collect(Collectors.toList())) {
			Dimension dimension = dim.getValue();
			JsonObject entry = new JsonObject();
			entry.addProperty("id", dim.getKey());
			entry.addProperty("languageKey", dimension.languageKey);
			entry.addProperty("worldScale", dimension.worldScale);
			entry.addProperty("defaultWorldType", Registries.WORLD_TYPES.getKey(dimension.defaultWorldType));

			WorldServer world = server.getDimensionWorld(dim.getKey());
			entry.addProperty("loaded", world != null);
			if (world != null) entry.add("world", world(world));
			dimensions.add(entry);
		}
		return dimensions;
	}

	/** Values that depend on the loaded world: the world type it actually uses and its height range. */
	private static JsonObject world(World world) {
		WorldType type = world.getDimensionData().getWorldType();
		JsonObject entry = new JsonObject();
		entry.addProperty("worldType", Registries.WORLD_TYPES.getKey(type));
		entry.addProperty("minY", type.getMinY(world));
		entry.addProperty("maxY", type.getMaxY(world));
		entry.addProperty("heightBlocks", world.getHeightBlocks());
		entry.addProperty("oceanY", type.getOceanY());
		entry.addProperty("hasCeiling", type.hasCeiling());
		entry.addProperty("hasFloor", type.hasFloor());
		return entry;
	}

	private static void write(Path file, JsonObject root) throws IOException {
		Gson gson = new GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create();
		Files.createDirectories(file.getParent());
		Path temp = file.resolveSibling(file.getFileName() + ".tmp");
		try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
			gson.toJson(root, writer);
		}
		Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
	}

}
