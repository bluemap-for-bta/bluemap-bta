package bluemapbta.exporter.export;

import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.texturepack.TexturePack;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;

import java.awt.image.BufferedImage;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The export fingerprint: a hash of everything the exported pack depends on (exporter version, mods, settings, block
 * textures), written into the pack and compared with it to decide whether an export is needed.
 */
final class ExportFingerprint {

	private ExportFingerprint() {}

	/** Changes when the exporter, the mod list or the loaded block textures (e.g. a texture pack) change. */
	static String compute() {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update(("format " + PackExporter.PACK_FORMAT_VERSION + "\n").getBytes(StandardCharsets.UTF_8));
			// BTA's connected glass textures are a video setting; the export follows the player's choice
			digest.update(("connected glass " + GameSettings.CONNECTED_GLASS.value + "\n").getBytes(StandardCharsets.UTF_8));
			digest.update(("biome water " + GameSettings.BIOME_WATER.value + "\n").getBytes(StandardCharsets.UTF_8));
			// leaves shade their neighbors only with Tree Shadows on
			digest.update(("tree shadows " + GameSettings.TREE_SHADOWS.value + "\n").getBytes(StandardCharsets.UTF_8));
			digest.update(("text outline " + GameSettings.TEXT_OUTLINE_QUALITY.value + "\n").getBytes(StandardCharsets.UTF_8));
			// items in gold meshes are drawn flat or 3D by this setting
			digest.update(("items 3d " + GameSettings.ITEMS_3D.value + "\n").getBytes(StandardCharsets.UTF_8));
			// sign text is drawn with the player's font choice (by its key: the font object's text is a memory address)
			digest.update(("font " + GameSettings.FONT.value.getKey() + "\n").getBytes(StandardCharsets.UTF_8));
			// tile entity textures (signs, statues, ...) aren't in the block atlas: texture packs count by name
			for (TexturePack pack : Minecraft.getMinecraft().texturePackList.selectedTexturePacks())
				digest.update(("texture pack " + pack.fileName + "\n").getBytes(StandardCharsets.UTF_8));
			for (String mod : modList()) digest.update((mod + "\n").getBytes(StandardCharsets.UTF_8));
			BufferedImage color = TextureRegistry.worldAtlas.layerImageMap.get("color");
			if (color != null) {
				int[] row = new int[color.getWidth()];
				byte[] bytes = new byte[row.length * 4];
				for (int y = 0; y < color.getHeight(); y++) {
					color.getRGB(0, y, row.length, 1, row, 0, row.length);
					for (int x = 0; x < row.length; x++) {
						bytes[x * 4] = (byte) (row[x] >> 24);
						bytes[x * 4 + 1] = (byte) (row[x] >> 16);
						bytes[x * 4 + 2] = (byte) (row[x] >> 8);
						bytes[x * 4 + 3] = (byte) row[x];
					}
					digest.update(bytes);
				}
			}
			return HexFormat.of().formatHex(digest.digest());
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static List<String> modList() {
		List<String> mods = new ArrayList<>();
		for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
			mods.add(mod.getMetadata().getId() + " " + mod.getMetadata().getVersion().getFriendlyString());
		}
		Collections.sort(mods);
		return mods;
	}

	static String read(Path zip) {
		if (!Files.isRegularFile(zip)) return null;
		try (ZipFile file = new ZipFile(zip.toFile())) {
			ZipEntry entry = file.getEntry(PackExporter.INFO_FILE);
			if (entry == null) return null;
			try (Reader reader = new InputStreamReader(file.getInputStream(entry), StandardCharsets.UTF_8)) {
				JsonObject info = PackExporter.GSON.fromJson(reader, JsonObject.class);
				return info.has("fingerprint") ? info.get("fingerprint").getAsString() : null;
			}
		} catch (Exception e) {
			return null;
		}
	}

}
