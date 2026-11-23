package bluemapbta.client;

import bluemapbta.client.export.PackExporter;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.halplibe.event.defs.ClientEvents;
import turniplabs.halplibe.util.dependency.Key;

import java.nio.file.Path;

public final class BlueMapClient implements ClientModInitializer {

	public static final String MOD_ID = "bluemap-bta-client";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	/** Generated files on the client: {@code <instance>/bluemap-bta/}, the same layout as the server's data folder. */
	public static Path dataFolder() {
		return FabricLoader.getInstance().getGameDir().resolve("bluemap-bta");
	}

	@Override
	public void onInitializeClient() {
		ClientEvents.AFTER_CLIENT_START.listen(Key.of(MOD_ID), () -> {
			try {
				PackExporter.run(dataFolder());
			} catch (Throwable t) {
				LOGGER.error("BlueMap for BTA: exporting the resource pack failed", t);
			}
		});
	}

}
