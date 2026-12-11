package bluemapbta.server;

import bluemapbta.registryexport.RegistryExport;
import de.bluecolored.bluecommands.brigadier.BrigadierBridge;
import de.bluecolored.bluemap.common.BlueMapService;
import de.bluecolored.bluemap.common.commands.BrigadierExecutionHandler;
import de.bluecolored.bluemap.common.commands.Commands;
import de.bluecolored.bluemap.common.plugin.BtaColorSeasons;
import de.bluecolored.bluemap.common.plugin.Plugin;
import de.bluecolored.bluemap.common.serverinterface.Player;
import de.bluecolored.bluemap.common.serverinterface.Server;
import de.bluecolored.bluemap.common.serverinterface.ServerEventListener;
import de.bluecolored.bluemap.common.serverinterface.ServerWorld;
import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.map.hires.block.color.BtaColorizerCalculator;
import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.world.BlockState;
import de.bluecolored.bluemap.core.world.bta.BtaColorSeason;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.minecraft.core.Global;
import net.minecraft.core.net.command.CommandManager;
import net.minecraft.core.world.noise.ImprovedPerlinNoise;
import net.minecraft.core.world.season.Season;
import net.minecraft.core.world.season.Seasons;
import net.minecraft.core.world.type.WorldType;
import net.minecraft.core.world.type.WorldTypes;
import net.minecraft.core.world.type.tag.WorldTypeTags;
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
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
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

	/** BTA's colour noise for tall grass and autumn oak leaves (same seed as BTA's block colours). */
	private static final ImprovedPerlinNoise COLOR_NOISE = new ImprovedPerlinNoise(new Random(0L));
	private static final int COLOR_SEASON_INTERVAL_TICKS = 20;

	private final Plugin plugin;
	private final Map<UUID, Player> onlinePlayers = new ConcurrentHashMap<>();
	private final List<BtaPlayer> onlinePlayerList = Collections.synchronizedList(new ArrayList<>());
	private int playerUpdateIndex = 0;
	private final List<ServerEventListener> listeners = new CopyOnWriteArrayList<>();
	private volatile @Nullable MinecraftServer server;
	/** The worlds' colour seasons by dimension, sampled on the server thread (see {@link #sampleColorSeasons}). */
	private final Map<Key, BtaColorSeason> colorSeasons = new ConcurrentHashMap<>();
	private int colorSeasonTicks = 0;

	public BlueMapServer() {
		Logger.global.clear();
		Logger.global.put(new Slf4jLogger(LoggerFactory.getLogger(Plugin.PLUGIN_NAME)));
		this.plugin = new Plugin("bta", this);
	}

	@Override
	public void onInitializeServer() {
		instance = this;
		RegistryExport.afterExport(this::onServerStarted);
		BtaColorSeasons.setProvider(colorSeasons::get);
		BtaColorizerCalculator.setNoise(COLOR_NOISE::getValue);

		// BTA's own (Brigadier) command registration; commands only work once the server has started
		CommandManager.registerServerCommand(dispatcher -> BrigadierBridge.createCommandNodes(
				Commands.create(plugin),
				new BrigadierExecutionHandler(plugin),
				(net.minecraft.core.net.command.CommandSource source) -> new BtaCommandSource(server, source)
		).forEach(dispatcher.getRoot()::addChild));
	}

	private void onServerStarted(MinecraftServer server) {
		this.server = server;
		sampleColorSeasons(server); // before BlueMap loads: its first renders already use the season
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

	public static void onServerStopping(MinecraftServer server) {
		BlueMapServer host = instance;
		if (host == null || host.server != server) return;
		host.plugin.unload();
		host.server = null;
		host.onlinePlayers.clear();
		host.onlinePlayerList.clear();
		Logger.global.logInfo("BlueMap unloaded!");
	}

	public static void onPlayerJoin(PlayerServer player) {
		BlueMapServer host = instance;
		MinecraftServer server = host != null ? host.server : null;
		if (server == null) return;

		BtaPlayer btaPlayer = new BtaPlayer(server, player, getWorldFolder(server));
		// the same account may log in again while its old session is still connected: replace it
		host.onlinePlayerList.removeIf(p -> p.getUuid().equals(btaPlayer.getUuid()));
		host.onlinePlayers.put(btaPlayer.getUuid(), btaPlayer);
		host.onlinePlayerList.add(btaPlayer);
		for (ServerEventListener listener : host.listeners) listener.onPlayerJoin(btaPlayer.getUuid());
	}

	public static void onPlayerLeave(PlayerServer player) {
		BlueMapServer host = instance;
		if (host == null) return;

		UUID uuid = player.uuid;

		// When the same account logs in twice, BTA disconnects the old session after the new one has joined:
		// keep tracking the player if another entity with this UUID is still online.
		MinecraftServer server = host.server;
		if (server != null) {
			for (PlayerServer other : server.playerList.playerEntities) {
				if (other != player && uuid.equals(other.uuid)) return;
			}
		}

		host.onlinePlayers.remove(uuid);
		host.onlinePlayerList.removeIf(p -> p.getUuid().equals(uuid));
		for (ServerEventListener listener : host.listeners) listener.onPlayerLeave(uuid);
	}

	public static void onServerTick(MinecraftServer server) {
		BlueMapServer host = instance;
		if (host == null || host.server != server) return;
		try {
			host.updateSomePlayers();
		} catch (RuntimeException e) {
			Logger.global.logError("Exception trying to update players", e);
		}
		if (++host.colorSeasonTicks >= COLOR_SEASON_INTERVAL_TICKS) {
			host.colorSeasonTicks = 0;
			try {
				host.sampleColorSeasons(server);
			} catch (RuntimeException e) {
				Logger.global.logError("Exception trying to read the seasons", e);
			}
		}
	}

	/**
	 * Reads what decides each world's colour maps, like BTA's {@code Colorizer}: the current season, the special
	 * overworld types with their own maps (hell, winter), the dimension, and whether it's a retro world type.
	 */
	private void sampleColorSeasons(MinecraftServer server) {
		if (server.dimensionWorlds == null) return;
		for (WorldServer world : server.dimensionWorlds.values()) {
			Season current = world.getSeasonManager() == null ? null : world.getSeasonManager().getCurrentSeason();
			String season = current == null || current == Seasons.NULL ? null
					: current.getId().replace('.', '_').toLowerCase(Locale.ROOT);
			WorldType type = world.getWorldType();
			String worldType = type == WorldTypes.OVERWORLD_HELL ? "hell" : type == WorldTypes.OVERWORLD_WINTER ? "winter" : null;
			String dimension = world.dimension.languageKey.replace('.', '_').toLowerCase(Locale.ROOT);
			boolean retro = type != null && type.hasTag(WorldTypeTags.RETRO);
			colorSeasons.put(new Key("minecraft", world.dimension.languageKey),
					new BtaColorSeason(season, worldType, dimension, retro));
		}
	}

	/**
	 * Updates a few players each tick, so every player is updated once per {@code player-update-interval}
	 * (plugin.conf, default 1 s = 20 ticks) without a spike on one tick. Same scheme as upstream's Fabric
	 * implementation, which uses a fixed 20 ticks.
	 */
	private void updateSomePlayers() {
		int ticksPerRound = Math.max(playerUpdateInterval() / 50, 1);
		synchronized (onlinePlayerList) {
			int onlinePlayerCount = onlinePlayerList.size();
			if (onlinePlayerCount == 0) return;

			int playersToBeUpdated = Math.max(onlinePlayerCount / ticksPerRound, 1);
			for (int i = 0; i < playersToBeUpdated; i++) {
				playerUpdateIndex++;
				if (playerUpdateIndex >= ticksPerRound && playerUpdateIndex >= onlinePlayerCount) playerUpdateIndex = 0;
				if (playerUpdateIndex < onlinePlayerCount) onlinePlayerList.get(playerUpdateIndex).update();
			}
		}
	}

	private int playerUpdateInterval() {
		BlueMapService blueMap = plugin.isLoaded() ? plugin.getBlueMap() : null;
		return blueMap != null ? blueMap.getConfig().getPluginConfig().getPlayerUpdateInterval() : 1000;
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
	static Path getWorldFolder(MinecraftServer server) {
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
