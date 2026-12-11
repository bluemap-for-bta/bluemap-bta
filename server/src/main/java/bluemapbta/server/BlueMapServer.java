package bluemapbta.server;

import bluemapbta.registryexport.RegistryExport;
import de.bluecolored.bluecommands.brigadier.BrigadierBridge;
import de.bluecolored.bluemap.common.BlueMapService;
import de.bluecolored.bluemap.common.commands.BrigadierExecutionHandler;
import de.bluecolored.bluemap.common.commands.Commands;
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
import net.minecraft.core.net.command.CommandManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.entity.player.PlayerServer;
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
	private final List<ServerEventListener> listeners = new CopyOnWriteArrayList<>();
	private final PlayerTracker players = new PlayerTracker(listeners);
	private final ColorContextSampler colorContexts = new ColorContextSampler();
	private volatile @Nullable MinecraftServer server;
	/**
	 * What BlueMap's threads read about the server's worlds. BTA's world map is not thread-safe, so these are
	 * sampled on the server thread: the folder once at start, the dimensions at every colour season sample.
	 */
	private volatile @Nullable Path worldFolder;
	private volatile List<ServerWorld> loadedWorlds = Collections.emptyList();
	/** Whether the last attempt failed, so a persistent error is logged once instead of on every tick. */
	private boolean playerUpdateFailing, colorContextSampleFailing;

	public BlueMapServer() {
		Logger.global.clear();
		Logger.global.put(new Slf4jLogger(LoggerFactory.getLogger(Plugin.PLUGIN_NAME)));
		this.plugin = new Plugin("bta", this);
	}

	@Override
	public void onInitializeServer() {
		instance = this;
		RegistryExport.afterExport(this::onServerStarted);
		colorContexts.install();

		// BTA's own (Brigadier) command registration; commands only work once the server has started
		CommandManager.registerServerCommand(dispatcher -> BrigadierBridge.createCommandNodes(
				Commands.create(plugin),
				new BrigadierExecutionHandler(plugin),
				(net.minecraft.core.net.command.CommandSource source) -> new BtaCommandSource(worldFolder, source)
		).forEach(dispatcher.getRoot()::addChild));
	}

	private void onServerStarted(MinecraftServer startedServer) {
		this.server = startedServer;
		this.worldFolder = computeWorldFolder(startedServer);
		colorContexts.sample(startedServer); // before BlueMap loads: its first renders already use the season
		refreshLoadedWorlds(startedServer);
		new Thread(() -> {
			Logger.global.logInfo("Loading BlueMap...");
			try {
				plugin.load();
				if (plugin.isLoaded()) Logger.global.logInfo("BlueMap loaded!");
			} catch (IOException | RuntimeException | LinkageError e) {
				// LinkageError: e.g. a class missing from the shaded jar; unload what got loaded instead of leaving
				// BlueMap half-started
				Logger.global.logError("Failed to load BlueMap!", e);
				plugin.unload();
			}
		}, "BlueMap-Plugin-Loading").start();
	}

	public static void handleServerStopping(MinecraftServer server) {
		BlueMapServer host = instance;
		if (host == null || host.server != server) return;
		boolean wasLoaded = host.plugin.isLoaded();
		host.plugin.unload();
		host.server = null;
		host.players.clear();
		if (wasLoaded) Logger.global.logInfo("BlueMap unloaded!");
	}

	public static void handlePlayerJoin(PlayerServer player) {
		BlueMapServer host = instance;
		MinecraftServer server = host != null ? host.server : null;
		Path worldFolder = host != null ? host.worldFolder : null;
		if (server == null || worldFolder == null) return;
		host.players.join(server, player, worldFolder);
	}

	public static void handlePlayerLeave(PlayerServer player) {
		BlueMapServer host = instance;
		MinecraftServer server = host != null ? host.server : null;
		if (server == null) return;
		host.players.leave(server, player);
	}

	public static void handleServerTick(MinecraftServer server) {
		BlueMapServer host = instance;
		if (host == null || host.server != server) return;
		host.updatePlayers();
		if (host.colorContexts.tickDue()) host.sampleColorContexts(server);
	}

	private void updatePlayers() {
		try {
			players.updateSome(playerUpdateInterval());
			playerUpdateFailing = false;
		} catch (RuntimeException e) {
			if (!playerUpdateFailing) Logger.global.logError("Exception trying to update players (further errors are not logged until it works again)", e);
			playerUpdateFailing = true;
		}
	}

	private void sampleColorContexts(MinecraftServer server) {
		try {
			colorContexts.sample(server);
			refreshLoadedWorlds(server);
			colorContextSampleFailing = false;
		} catch (RuntimeException e) {
			if (!colorContextSampleFailing) Logger.global.logError("Exception trying to read the seasons (further errors are not logged until it works again)", e);
			colorContextSampleFailing = true;
		}
	}

	/** Whether BTA's autosave writes players' changes first ({@code save-player-changes-first}); off while BlueMap isn't loaded. */
	public static boolean isSavePlayerChangesFirst() {
		BlueMapServer host = instance;
		BlueMapService blueMap = host != null && host.plugin.isLoaded() ? host.plugin.getBlueMap() : null;
		return blueMap != null && blueMap.getConfig().getPluginConfig().isSavePlayerChangesFirst();
	}

	private int playerUpdateInterval() {
		BlueMapService blueMap = plugin.isLoaded() ? plugin.getBlueMap() : null;
		return blueMap != null ? blueMap.getConfig().getPluginConfig().getPlayerUpdateInterval() : 1000;
	}

	private void refreshLoadedWorlds(MinecraftServer server) {
		Path folder = worldFolder;
		if (folder == null || server.dimensionWorlds == null) return;
		List<ServerWorld> worlds = new ArrayList<>();
		for (WorldServer world : server.dimensionWorlds.values()) {
			worlds.add(new BtaServerWorld(folder, world.dimension.languageKey));
		}
		loadedWorlds = Collections.unmodifiableList(worlds);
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
	 * the resource packs in the config's packs folder (made with the Exporter mod).
	 */
	@Override
	public Optional<Path> getModsFolder() {
		return Optional.empty();
	}

	@Override
	public Collection<ServerWorld> getLoadedServerWorlds() {
		return loadedWorlds;
	}

	/**
	 * The folder the server loaded its world from: the command-line world argument, else {@code level-name}.
	 */
	private static Path computeWorldFolder(MinecraftServer server) {
		String levelName = server.argWorld != null ?
				server.argWorld :
				server.propertyManager.getStringProperty("level-name", "world");
		return server.getFile(levelName).toPath().normalize();
	}

	@Override
	public Map<UUID, Player> getOnlinePlayers() {
		return players.getOnlinePlayers();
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
