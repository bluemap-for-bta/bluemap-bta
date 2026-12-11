package bluemapbta.server;

import de.bluecolored.bluemap.common.serverinterface.Player;
import de.bluecolored.bluemap.common.serverinterface.ServerEventListener;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.entity.player.PlayerServer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The online players as BlueMap sees them: join and leave, and the round-robin that refreshes their snapshots on
 * the server thread.
 */
final class PlayerTracker {

	private final List<ServerEventListener> listeners;
	private final Map<UUID, Player> onlinePlayers = new ConcurrentHashMap<>();
	/** The same players in join order, for the round-robin update. */
	private final List<BtaPlayer> updateQueue = Collections.synchronizedList(new ArrayList<>());
	private int updateIndex = 0;

	PlayerTracker(List<ServerEventListener> listeners) {
		this.listeners = listeners;
	}

	Map<UUID, Player> getOnlinePlayers() {
		return onlinePlayers;
	}

	void join(MinecraftServer server, PlayerServer player, Path worldFolder) {
		BtaPlayer btaPlayer = new BtaPlayer(server, player, worldFolder);
		// the same account may log in again while its old session is still connected: replace it
		updateQueue.removeIf(p -> p.getUuid().equals(btaPlayer.getUuid()));
		onlinePlayers.put(btaPlayer.getUuid(), btaPlayer);
		updateQueue.add(btaPlayer);
		for (ServerEventListener listener : listeners) listener.onPlayerJoin(btaPlayer.getUuid());
	}

	void leave(MinecraftServer server, PlayerServer player) {
		UUID uuid = player.uuid;

		// When the same account logs in twice, BTA disconnects the old session after the new one has joined:
		// keep tracking the player if another entity with this UUID is still online.
		for (PlayerServer other : server.playerList.playerEntities) {
			if (other != player && uuid.equals(other.uuid)) return;
		}

		onlinePlayers.remove(uuid);
		updateQueue.removeIf(p -> p.getUuid().equals(uuid));
		for (ServerEventListener listener : listeners) listener.onPlayerLeave(uuid);
	}

	void clear() {
		onlinePlayers.clear();
		updateQueue.clear();
	}

	/**
	 * Updates a few players each tick, so every player is updated once per {@code intervalMillis} (plugin.conf
	 * {@code player-update-interval}, default 1 s = 20 ticks) without a spike on one tick. Same scheme as upstream's
	 * Fabric implementation, which uses a fixed 20 ticks.
	 */
	void updateSome(int intervalMillis) {
		int ticksPerRound = Math.max(intervalMillis / 50, 1);
		synchronized (updateQueue) {
			int onlinePlayerCount = updateQueue.size();
			if (onlinePlayerCount == 0) return;

			int playersToBeUpdated = Math.max(onlinePlayerCount / ticksPerRound, 1);
			for (int i = 0; i < playersToBeUpdated; i++) {
				updateIndex++;
				if (updateIndex >= ticksPerRound && updateIndex >= onlinePlayerCount) updateIndex = 0;
				if (updateIndex < onlinePlayerCount) updateQueue.get(updateIndex).update();
			}
		}
	}

}
