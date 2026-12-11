package bluemapbta.server;

import de.bluecolored.bluemap.common.serverinterface.ServerWorld;
import de.bluecolored.bluemap.core.util.Key;

import java.nio.file.Path;

/**
 * One dimension of the server's world, identified the way BlueMap's BTA loader names it:
 * {@code minecraft:<dimension languageKey>} inside the world folder.
 */
public class BtaServerWorld implements ServerWorld {

	private final Path worldFolder;
	private final Key dimension;

	public BtaServerWorld(Path worldFolder, String dimensionLanguageKey) {
		this.worldFolder = worldFolder;
		this.dimension = dimensionKey(dimensionLanguageKey);
	}

	/** The key of a dimension, as BlueMap's BTA loader names it. */
	public static Key dimensionKey(String dimensionLanguageKey) {
		return new Key("minecraft", dimensionLanguageKey);
	}

	@Override
	public Path getWorldFolder() {
		return worldFolder;
	}

	@Override
	public Key getDimension() {
		return dimension;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof BtaServerWorld that)) return false;
		return worldFolder.equals(that.worldFolder) && dimension.equals(that.dimension);
	}

	@Override
	public int hashCode() {
		return 31 * worldFolder.hashCode() + dimension.hashCode();
	}

}
