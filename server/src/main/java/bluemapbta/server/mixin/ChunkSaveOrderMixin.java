package bluemapbta.server.mixin;

import bluemapbta.server.ChunkSaveOrder;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.entity.player.Player;
import net.minecraft.core.world.chunk.Chunk;
import net.minecraft.server.world.WorldServer;
import net.minecraft.server.world.chunk.provider.ChunkProviderServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

/**
 * The map sees a change once BTA writes the chunk to its region file. An autosave writes the loaded chunks that need
 * it in load order, at most {@code maxChunksSavedPerAutosave} per dimension, so players' changes can wait many
 * autosaves behind other chunks (e.g. ones with entities, which are re-saved every 30 s). This changes only the order:
 * chunks with block changes within {@link #NEAR_PLAYER_CHUNKS} of a player come first, nearest first, then the rest in
 * BTA's order. Same chunks, same limit, same timing; BTA's own chunk list is not touched (a sorted copy is walked).
 * <p>
 * Optional ({@code require = 0}): if another mod replaces {@code saveChunks}, this doesn't apply and BTA's order stays
 * ({@code live-update-stats} in core.conf reports it). {@code @WrapOperation} chains with other mods' wrappers.
 */
@Mixin(value = ChunkProviderServer.class, remap = false)
public abstract class ChunkSaveOrderMixin {

	private static final int NEAR_PLAYER_CHUNKS = 16;

	@Shadow @Final private WorldServer world;

	@WrapOperation(method = "saveChunks", at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;"),
			require = 0)
	private Iterator<Chunk> bluemapbta$playersFirst(List<Chunk> chunks, Operation<Iterator<Chunk>> original) {
		ChunkSaveOrder.hookRan = true;
		List<Player> players = world.players;
		if (players.isEmpty()) return original.call(chunks);

		int playerCount = players.size();
		int[] px = new int[playerCount], pz = new int[playerCount];
		for (int i = 0; i < playerCount; i++) {
			Player player = players.get(i);
			px[i] = (int) Math.floor(player.x) >> 4;
			pz[i] = (int) Math.floor(player.z) >> 4;
		}

		List<Chunk> near = new ArrayList<>();
		List<Integer> nearDistance = new ArrayList<>();
		List<Chunk> rest = new ArrayList<>(chunks.size());
		for (Chunk chunk : chunks) {
			int distance = Integer.MAX_VALUE;
			if (chunk.isModified) {
				for (int i = 0; i < playerCount; i++) {
					int d = Math.max(Math.abs(chunk.pos.x - px[i]), Math.abs(chunk.pos.z - pz[i]));
					if (d < distance) distance = d;
				}
			}
			if (distance <= NEAR_PLAYER_CHUNKS) {
				near.add(chunk);
				nearDistance.add(distance);
			} else {
				rest.add(chunk);
			}
		}
		if (near.isEmpty()) return original.call(chunks);

		Integer[] order = new Integer[near.size()];
		for (int i = 0; i < order.length; i++) order[i] = i;
		Arrays.sort(order, Comparator.comparingInt(nearDistance::get)); // stable: BTA's order on ties
		List<Chunk> sorted = new ArrayList<>(chunks.size());
		for (int i : order) sorted.add(near.get(i));
		sorted.addAll(rest);
		ChunkSaveOrder.lastOrderPlayersFirst = true;
		return original.call(sorted);
	}

}
