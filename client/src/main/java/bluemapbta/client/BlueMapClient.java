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
	 * Time the pack export may use per frame. Small enough not to be noticed: at the title screen nothing else needs
	 * the main thread, in a world the game does. Taking longer is fine; making the game stutter isn't.
	 */
	private static final long BUDGET_TITLE_SCREEN = TimeUnit.MILLISECONDS.toNanos(6);
	private static final long BUDGET_IN_WORLD = TimeUnit.MILLISECONDS.toNanos(2);
	/**
	 * At the title screen the export takes the frame time the game doesn't need: while frames come no slower than the
	 * game's own pace (the fastest recent frame, e.g. 33 ms under a 30 fps menu limit, whose sleep the export can use)
	 * or at 60 per second or faster, its slice grows (up to this); as soon as one is slower it shrinks (back to the
	 * minimum above).
	 */
	private static final long BUDGET_TITLE_SCREEN_MAX = TimeUnit.MILLISECONDS.toNanos(20);
	/** The fastest recent frame, rising slowly (1% per frame) so it follows a changed frame limit. */
	private static double fastestFrame = Double.MAX_VALUE;
	private static final long TARGET_FRAME = TimeUnit.MICROSECONDS.toNanos(16_700);
	private static final long BUDGET_STEP_UP = TimeUnit.MICROSECONDS.toNanos(500), BUDGET_STEP_DOWN = TimeUnit.MILLISECONDS.toNanos(1);
	private static long titleBudget = BUDGET_TITLE_SCREEN;
	private static long lastFrame;

	/** The export's slice for this frame. */
	private static long budget(Minecraft mc) {
		long now = System.nanoTime();
		long frame = lastFrame == 0 ? TARGET_FRAME : now - lastFrame;
		lastFrame = now;
		fastestFrame = Math.min(fastestFrame * 1.01, frame);
		if (mc.currentWorld != null) return BUDGET_IN_WORLD;
		if (frame <= Math.max(TARGET_FRAME, fastestFrame * 1.05)) titleBudget = Math.min(BUDGET_TITLE_SCREEN_MAX, titleBudget + BUDGET_STEP_UP);
		else titleBudget = Math.max(BUDGET_TITLE_SCREEN, titleBudget - BUDGET_STEP_DOWN);
		return titleBudget;
	}
	/** How long the "ready" or "failed" line stays on screen. */
	private static final long DONE_MESSAGE_MILLIS = 5000, OLDER_PACKS_MESSAGE_MILLIS = 10000, FAILED_MESSAGE_MILLIS = 15000;
	private static final String FAILED_MESSAGE = "BlueMap: preparing map resources failed (see the log)";

	private static PackExporter export;
	private static boolean started;
	private static boolean spikeDone; // SPIKE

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
			showStatus(FAILED_MESSAGE, FAILED_MESSAGE_MILLIS);
		}
	}

	/** Called on the main thread at the end of every frame: works on the export and shows its progress. */
	public static void onFrame(Minecraft mc) {
		if (!started) return;
		if (!spikeDone) {
			spikeDone = true;
			if (java.nio.file.Files.exists(dataFolder().resolve("te-spike"))) {
				try {
					bluemapbta.client.export.BlockEntitySpike.run(mc, dataFolder().resolve("te-spike-out"));
				} catch (Throwable t) {
					LOGGER.error("te-spike failed", t);
				}
			}
		}
		if (export != null) {
			try {
				if (export.isOutdated()) {
					LOGGER.info("BlueMap for BTA: textures were reloaded, restarting the export");
					startExport();
				}
				if (export != null) export.step(budget(mc));
				if (export != null && export.isWritten()) {
					boolean failed = export.hasFailed();
					int older = export.olderPacks();
					export = null;
					if (failed) showStatus(FAILED_MESSAGE, FAILED_MESSAGE_MILLIS);
					else if (older > 0) showStatus("BlueMap: map resources ready (" + older + " older pack" +
							(older == 1 ? "" : "s") + " in bluemap-bta/ can be deleted)", OLDER_PACKS_MESSAGE_MILLIS);
					else showStatus("BlueMap: map resources ready", DONE_MESSAGE_MILLIS);
				}
			} catch (Throwable t) {
				export = null;
				LOGGER.error("BlueMap for BTA: exporting the resource pack failed", t);
				showStatus(FAILED_MESSAGE, FAILED_MESSAGE_MILLIS);
			}
		}
		try {
			ExportStatus.draw(mc, export != null ? "BlueMap: preparing map resources... " + export.progressPercent() + "%" : status());
		} catch (Throwable t) {
			// never break the game's rendering over a status line
		}
	}

	private static String statusText;
	private static long statusUntil;

	private static void showStatus(String text, long millis) {
		statusText = text;
		statusUntil = System.currentTimeMillis() + millis;
	}

	private static String status() {
		return statusText != null && System.currentTimeMillis() < statusUntil ? statusText : null;
	}

}
