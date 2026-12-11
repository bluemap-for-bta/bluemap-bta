package bluemapbta.exporter;

import net.minecraft.client.Minecraft;

import java.util.concurrent.TimeUnit;

/**
 * Time the pack export may use per frame. Small enough not to be noticed: at the title screen nothing else needs
 * the main thread, in a world the game does. Taking longer is fine; making the game stutter isn't.
 * <p>
 * At the title screen the export takes the frame time the game doesn't need: while frames come no slower than the
 * game's own pace (the fastest recent frame, e.g. 33 ms under a 30 fps menu limit, whose sleep the export can use)
 * or at 60 per second or faster, its slice grows (up to {@link #TITLE_SCREEN_MAX}); as soon as one is slower it
 * shrinks (back to {@link #TITLE_SCREEN_MIN}).
 */
final class FrameBudget {

	private static final long TITLE_SCREEN_MIN = TimeUnit.MILLISECONDS.toNanos(6);
	private static final long TITLE_SCREEN_MAX = TimeUnit.MILLISECONDS.toNanos(20);
	private static final long IN_WORLD = TimeUnit.MILLISECONDS.toNanos(2);
	private static final long TARGET_FRAME = TimeUnit.MICROSECONDS.toNanos(16_700);
	private static final long STEP_UP = TimeUnit.MICROSECONDS.toNanos(500);
	private static final long STEP_DOWN = TimeUnit.MILLISECONDS.toNanos(1);

	/** The fastest recent frame, rising slowly (1% per frame) so it follows a changed frame limit. */
	private static double fastestFrame = Double.MAX_VALUE;
	private static long titleBudget = TITLE_SCREEN_MIN;
	private static long lastFrame;

	private FrameBudget() {}

	/** The export's slice for this frame. */
	static long forThisFrame(Minecraft mc) {
		long now = System.nanoTime();
		long frame = lastFrame == 0 ? TARGET_FRAME : now - lastFrame;
		lastFrame = now;
		fastestFrame = Math.min(fastestFrame * 1.01, frame);
		if (mc.currentWorld != null) return IN_WORLD;
		if (frame <= Math.max(TARGET_FRAME, fastestFrame * 1.05)) titleBudget = Math.min(TITLE_SCREEN_MAX, titleBudget + STEP_UP);
		else titleBudget = Math.max(TITLE_SCREEN_MIN, titleBudget - STEP_DOWN);
		return titleBudget;
	}

}
