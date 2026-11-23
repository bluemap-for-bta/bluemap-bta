package bluemapbta.server;

import bluemapbta.registryexport.RegistryExport;
import de.bluecolored.bluemap.common.plugin.Plugin;
import de.bluecolored.bluemap.common.serverinterface.Player;
import de.bluecolored.bluemap.common.serverinterface.Server;
import de.bluecolored.bluemap.common.serverinterface.ServerEventListener;
import de.bluecolored.bluemap.common.serverinterface.ServerWorld;
import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.world.BlockState;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.minecraft.core.Global;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.WorldServer;
import org.jetbrains.annotations.Nullable;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Hosts BlueMap on a BTA dedicated server. BlueMap loads once the server has started and the registry export
 * has been written, and unloads when the server stops.
 */
public class BlueMapServer implements DedicatedServerModInitializer, Server {

	private static final Path CONFIG_FOLDER = Path.of("config", "bluemap-bta");
	private static final Path DATA_FOLDER = Path.of("bluemap-bta");

	private static @Nullable BlueMapServer instance;

	private final Plugin plugin;
	private final Map<UUID, Player> onlinePlayers = new ConcurrentHashMap<>();
	private final List<ServerEventListener> listeners = new CopyOnWriteArrayList<>();
	private volatile @Nullable MinecraftServer server;

	public BlueMapServer() {
		Logger.global.clear();
		Logger.global.put(new Slf4jLogger(LoggerFactory.getLogger(Plugin.PLUGIN_NAME)));
		this.plugin = new Plugin("bta", this);
	}

	@Override
	public void onInitializeServer() {
		instance = this;
		RegistryExport.afterExport(this::onServerStarted);
	}

	private void onServerStarted(MinecraftServer server) {
		this.server = server;
		new Thread(() -> {
			Logger.global.logInfo("Loading BlueMap...");
			try {
				plugin.load();
				if (plugin.isLoaded()) Logger.global.logInfo("BlueMap loaded!");
			} catch (IOException | RuntimeException e) {
				Logger.global.logError("Failed to load BlueMap!", e);
				plugin.unload();
			}
		}, "BlueMap-Plugin-Loading").start();
	}

	public static void onServerStopping(MinecraftServer server) {
		BlueMapServer host = instance;
		if (host == null || host.server != server) return;
		host.plugin.unload();
		host.server = null;
		Logger.global.logInfo("BlueMap unloaded!");
	}

	@Override
	public @Nullable String getGameVersion() {
		return "Better than Adventure! " + Global.VERSION;
	}

	@Override
	public Path getConfigFolder() {
		return CONFIG_FOLDER;
	}

	@Override
	public Path getDefaultDataFolder() {
		return DATA_FOLDER;
	}

	/**
	 * Mod jars are not scanned for resources: BTA mods don't ship BlueMap-readable models. Resources come from
	 * the resource packs in the config's packs folder (and later the extractor).
	 */
	@Override
	public Optional<Path> getModsFolder() {
		return Optional.empty();
	}

	@Override
	public Collection<ServerWorld> getLoadedServerWorlds() {
		MinecraftServer server = this.server;
		if (server == null || server.dimensionWorlds == null) return Collections.emptyList();

		Path worldFolder = getWorldFolder(server);
		List<ServerWorld> worlds = new ArrayList<>();
		for (WorldServer world : server.dimensionWorlds.values()) {
			worlds.add(new BtaServerWorld(worldFolder, world.dimension.languageKey));
		}
		return worlds;
	}

	/**
	 * The folder the server loaded its world from: the command-line world argument, else {@code level-name}.
	 */
	private static Path getWorldFolder(MinecraftServer server) {
		String levelName = server.argWorld != null ?
				server.argWorld :
				server.propertyManager.getStringProperty("level-name", "world");
		return server.getFile(levelName).toPath().normalize();
	}

	@Override
	public Map<UUID, Player> getOnlinePlayers() {
		return onlinePlayers;
	}

	@Override
	public @Nullable Map<Key, BlockState> getDefaultBlockstates() {
		return null;
	}

	@Override
	public void registerListener(ServerEventListener listener) {
		listeners.add(listener);
	}

	@Override
	public void unregisterAllListeners() {
		listeners.clear();
	}

}
