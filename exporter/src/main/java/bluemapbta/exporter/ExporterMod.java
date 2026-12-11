package bluemapbta.exporter;

import bluemapbta.exporter.export.FontBufferCache;
import bluemapbta.exporter.export.PackExporter;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.halplibe.event.defs.ClientEvents;
import turniplabs.halplibe.util.dependency.Key;

import java.nio.file.Path;

/** The exporter mod's entry point: starts the pack export when the client has started and works on it every frame. */
public final class ExporterMod implements ClientModInitializer {

	public static final String MOD_ID = "bluemap-bta-exporter";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	/** How long the "ready" or "failed" line stays on screen. */
	private static final long DONE_MESSAGE_MILLIS = 5000, OLDER_PACKS_MESSAGE_MILLIS = 10000, FAILED_MESSAGE_MILLIS = 15000;
	private static final String FAILED_MESSAGE = "BlueMap: preparing map resources failed (see the log)";

	private static PackExporter activeExport;
	private static boolean clientStarted;
	private static String statusText;
	private static long statusUntil;

	/** Where the packs are written: {@code <instance>/bluemap-bta/packs/}, the same path the server reads them from. */
	public static Path packFolder() {
		return FabricLoader.getInstance().getGameDir().resolve("bluemap-bta").resolve("packs");
	}

	@Override
	public void onInitializeClient() {
		ClientEvents.AFTER_CLIENT_START.listen(Key.of(MOD_ID), () -> {
			clientStarted = true;
			startExport();
		});
	}

	private static void startExport() {
		try {
			activeExport = PackExporter.start(packFolder());
		} catch (Throwable t) {
			activeExport = null;
			LOGGER.error("BlueMap for BTA: exporting the resource pack failed", t);
			showStatus(FAILED_MESSAGE, FAILED_MESSAGE_MILLIS);
		}
	}

	/** Called on the main thread at the end of every frame: works on the export and shows its progress. */
	public static void onFrame(Minecraft mc) {
		if (!clientStarted) return;
		if (activeExport == null) FontBufferCache.stopKeeping();
		if (activeExport != null) {
			try {
				if (activeExport.isOutdated()) {
					LOGGER.info("BlueMap for BTA: textures were reloaded, restarting the export");
					activeExport.abandon();
					startExport();
				}
				if (activeExport != null) activeExport.step(FrameBudget.forThisFrame(mc));
				if (activeExport != null && activeExport.isFinished()) {
					boolean failed = activeExport.hasFailed();
					int older = activeExport.olderPackCount();
					activeExport = null;
					if (failed) showStatus(FAILED_MESSAGE, FAILED_MESSAGE_MILLIS);
					else if (older > 0) showStatus("BlueMap: map resources ready (" + older + " older pack" +
							(older == 1 ? "" : "s") + " in bluemap-bta/packs/ can be deleted)", OLDER_PACKS_MESSAGE_MILLIS);
					else showStatus("BlueMap: map resources ready", DONE_MESSAGE_MILLIS);
				}
			} catch (Throwable t) {
				if (activeExport != null) activeExport.abandon();
				activeExport = null;
				LOGGER.error("BlueMap for BTA: exporting the resource pack failed", t);
				showStatus(FAILED_MESSAGE, FAILED_MESSAGE_MILLIS);
			}
		}
		try {
			ExportStatus.draw(mc, activeExport != null ? "BlueMap: preparing map resources... " + activeExport.progressPercent() + "%" : status());
		} catch (Throwable t) {
			// never break the game's rendering over a status line
		}
	}

	private static void showStatus(String text, long millis) {
		statusText = text;
		statusUntil = System.currentTimeMillis() + millis;
	}

	private static String status() {
		return statusText != null && System.currentTimeMillis() < statusUntil ? statusText : null;
	}

}
