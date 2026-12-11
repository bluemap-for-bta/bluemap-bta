package bluemapbta.exporter.export;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Encodes the collected texts and images into the pack zip and names it by its content. Touches no game state, so it
 * runs on a background thread.
 */
final class PackWriter {

	/** Pack file names: {@code bluemap-bta-resources-<first 16 hex digits of the content hash>.zip}. */
	static final String PACK_PREFIX = "bluemap-bta-resources-", PACK_SUFFIX = ".zip";
	private static final int HASH_LENGTH = 16;

	private PackWriter() {}

	/** The written pack, and whether a pack with the same content was already there. */
	record Written(Path zip, boolean sameAsExisting) {}

	/**
	 * Writes the pack into {@code packFolder}. An identical pack is replaced too: its info file then names this
	 * client's fingerprint, so the next start finds it up to date.
	 *
	 * @param texts  JSON files by zip path; the first is the info file, which the content hash leaves out
	 * @param images PNG files by zip path
	 */
	static Written write(Path packFolder, String infoFile, Map<String, String> texts, Map<String, BufferedImage> images) throws IOException {
		Files.createDirectories(packFolder);
		// a name of its own: a second writer (should one ever overlap) can't corrupt this one's file
		Path tmp = Files.createTempFile(packFolder, PACK_PREFIX + "writing-", ".tmp");
		try {
			Map<String, byte[]> digests = new TreeMap<>(); // entry name -> SHA-256 of its bytes (not the info file)
			try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp))) {
				for (Map.Entry<String, String> file : texts.entrySet()) {
					byte[] bytes = file.getValue().getBytes(StandardCharsets.UTF_8);
					putBytes(out, file.getKey(), bytes);
					if (!file.getKey().equals(infoFile)) digests.put(file.getKey(), sha256(canonicalBytesForHash(file.getKey(), bytes)));
				}
				for (Map.Entry<String, BufferedImage> image : images.entrySet()) {
					byte[] bytes = png(image.getValue());
					putBytes(out, image.getKey(), bytes);
					digests.put(image.getKey(), sha256(bytes));
				}
			}
			Path zip = packFolder.resolve(PACK_PREFIX + contentHash(digests).substring(0, HASH_LENGTH) + PACK_SUFFIX);
			boolean same = Files.exists(zip);
			Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			return new Written(zip, same);
		} finally {
			Files.deleteIfExists(tmp);
		}
	}

	private static void putBytes(ZipOutputStream out, String name, byte[] bytes) throws IOException {
		out.putNextEntry(new ZipEntry(name));
		out.write(bytes);
		out.closeEntry();
	}

	private static byte[] png(BufferedImage image) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		ImageIO.write(image, "png", bytes);
		return bytes.toByteArray();
	}

	private static byte[] sha256(byte[] bytes) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(bytes);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * A model's bytes for the content hash with its faces in a fixed order and each face starting at its smallest
	 * vertex: BTA's renderers emit the same faces in varying order and starting corner from one run to the next,
	 * which doesn't change what the map shows. Other files are hashed as they are.
	 */
	private static byte[] canonicalBytesForHash(String name, byte[] bytes) {
		if (!name.contains("/models/") || !name.endsWith(".json")) return bytes;
		try {
			JsonObject model = PackExporter.GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
			if (model == null || !model.has("quads") || !model.get("quads").isJsonArray()) return bytes;
			List<String> quads = new ArrayList<>();
			for (JsonElement element : model.getAsJsonArray("quads")) {
				if (element.isJsonObject() && element.getAsJsonObject().has("vertices")) {
					JsonObject quad = element.getAsJsonObject().deepCopy();
					JsonArray vertices = quad.getAsJsonArray("vertices");
					List<String> corners = new ArrayList<>();
					for (JsonElement v : vertices) corners.add(v.toString());
					int first = corners.indexOf(Collections.min(corners));
					JsonArray rotated = new JsonArray();
					for (int i = 0; i < corners.size(); i++) rotated.add(vertices.get((first + i) % corners.size()));
					quad.add("vertices", rotated);
					quads.add(quad.toString());
				} else {
					quads.add(element.toString());
				}
			}
			Collections.sort(quads);
			model.remove("quads");
			return (model + "\n" + String.join("\n", quads)).getBytes(StandardCharsets.UTF_8);
		} catch (RuntimeException e) {
			return bytes;
		}
	}

	/** One hash over the entries' names and hashes, in name order. */
	private static String contentHash(Map<String, byte[]> digests) {
		try {
			MessageDigest all = MessageDigest.getInstance("SHA-256");
			for (Map.Entry<String, byte[]> e : new TreeMap<>(digests).entrySet()) {
				all.update(e.getKey().getBytes(StandardCharsets.UTF_8));
				all.update((byte) 0);
				all.update(e.getValue());
			}
			return HexFormat.of().formatHex(all.digest());
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

}
