package bluemapbta.client;

import bluemapbta.client.export.PackExporter;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.halplibe.event.defs.ClientEvents;
import turniplabs.halplibe.util.dependency.Key;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public final class BlueMapClient implements ClientModInitializer {

	public static final String MOD_ID = "bluemap-bta-client";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	/**
	 * Time the pack export may use per game tick (20 per second). At the title screen nothing else needs the main
	 * thread, so the export may take half of each tick; in a world it stays small enough not to be noticed.
	 */
	private static final long BUDGET_TITLE_SCREEN = TimeUnit.MILLISECONDS.toNanos(25);
	private static final long BUDGET_IN_WORLD = TimeUnit.MILLISECONDS.toNanos(3);

	private static PackExporter export;
	private static boolean started;

	/** Generated files on the client: {@code <instance>/bluemap-bta/}, the same layout as the server's data folder. */
	public static Path dataFolder() {
		return FabricLoader.getInstance().getGameDir().resolve("bluemap-bta");
	}

	@Override
	public void onInitializeClient() {
		ClientEvents.AFTER_CLIENT_START.listen(Key.of(MOD_ID), () -> {
			started = true;
			startExport();
		});
	}

	private static void startExport() {
		try {
			export = PackExporter.start(dataFolder());
		} catch (Throwable t) {
			export = null;
			LOGGER.error("BlueMap for BTA: exporting the resource pack failed", t);
		}
	}

	/** Called on the main thread after every game tick. */
	public static void onClientTick(Minecraft mc) {
		if (!started || export == null) return;
		try {
			if (export.isOutdated()) {
				LOGGER.info("BlueMap for BTA: textures were reloaded, restarting the export");
				startExport();
				if (export == null) return;
			}
			if (export.step(mc.currentWorld == null ? BUDGET_TITLE_SCREEN : BUDGET_IN_WORLD)) export = null;
		} catch (Throwable t) {
			export = null;
			LOGGER.error("BlueMap for BTA: exporting the resource pack failed", t);
		}
	}

}
