package bluemapbta.server;

import de.bluecolored.bluemap.core.logger.AbstractLogger;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Sends BlueMap's log output to BTA's logging (SLF4J).
 */
public class Slf4jLogger extends AbstractLogger {

	private final Logger out;

	public Slf4jLogger(Logger out) {
		this.out = out;
	}

	@Override
	public void logError(String message, @Nullable Throwable throwable) {
		out.error(message, throwable);
	}

	@Override
	public void logWarning(String message) {
		out.warn(message);
	}

	@Override
	public void logInfo(String message) {
		out.info(message);
	}

	@Override
	public void logDebug(String message) {
		if (out.isDebugEnabled()) out.debug(message);
	}

	@Override
	public void noFloodDebug(String message) {
		if (out.isDebugEnabled()) super.noFloodDebug(message);
	}

	@Override
	public void noFloodDebug(String key, String message) {
		if (out.isDebugEnabled()) super.noFloodDebug(key, message);
	}

}
