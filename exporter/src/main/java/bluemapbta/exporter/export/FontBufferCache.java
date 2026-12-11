package bluemapbta.exporter.export;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Font glyphs compiled into GPU buffers can't be read back, and BTA caches sign text meshes from the moment they are
 * made. So the glyph data is copied when a buffer is created and handed to the recorder when the buffer is rendered
 * while a tile entity is recorded. Copies are only made until the export is done (or found up to date).
 */
public final class FontBufferCache {

	/** Glyph bytes by buffer. */
	private static final Map<Object, byte[]> glyphData = Collections.synchronizedMap(new WeakHashMap<>());
	private static volatile boolean keeping = true;

	private FontBufferCache() {}

	public static void stopKeeping() {
		if (!keeping) return;
		keeping = false;
		glyphData.clear();
	}

	public static void bufferCreated(Object buffer, ByteBuffer data) {
		if (!keeping) return;
		byte[] bytes = new byte[data.limit()];
		data.get(0, bytes);
		glyphData.put(buffer, bytes);
	}

	public static boolean bufferRendered(Object buffer, int[] ranges) {
		byte[] data = glyphData.get(buffer);
		if (data == null) {
			TileEntityRecorder.addNote("font: text mesh made before recording started");
			return false;
		}
		TileEntityRecorder.addGlyphs(ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()), ranges);
		return true;
	}

}
