package bluemapbta.server.mixin;

import bluemapbta.server.BlueMapServer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import de.bluecolored.bluemap.common.rendermanager.LiveUpdateStats;
import net.minecraft.core.entity.player.Player;
import net.minecraft.core.world.ProgressListener;
import net.minecraft.core.world.chunk.Chunk;
import net.minecraft.server.world.WorldServer;
import net.minecraft.server.world.chunk.provider.ChunkProviderServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

/**
 * BTA's autosave, which decides when the map sees a change: it sees one once BTA writes the chunk to its region file.
 * <p>
 * Players' changes first: an autosave writes the loaded chunks that need it in load order, at most
 * {@code maxChunksSavedPerAutosave} per dimension, so players' changes can wait many autosaves behind other chunks
 * (e.g. ones with entities, which are re-saved every 30 s). This changes only the order: chunks with block changes
 * within {@link #NEAR_PLAYER_CHUNKS} of a player come first, nearest first, then the rest in BTA's order. Same chunks,
 * same limit, same timing; BTA's own chunk list is not touched (a sorted copy is walked).
 * <p>
 * Stats: while the admin has turned on {@code live-update-stats} (core.conf), each autosave is reported to
 * {@link LiveUpdateStats}: chunks written, whether the limit was reached, whether players' changes went first, and how
 * many chunks still wait.
 * <p>
 * The admin can turn the order off ({@code save-player-changes-first} in plugin.conf); it is also off while BlueMap
 * isn't loaded. The stats then say the order wasn't applied.
 * <p>
 * All optional ({@code require = 0}): if another mod replaces {@code saveChunks}, BTA's order stays and the server
 * starts as usual (the stats then say so). {@code @WrapOperation} chains with other mods' wrappers.
 */
@Mixin(value = ChunkProviderServer.class, remap = false)
public abstract class ChunkProviderServerMixin {

	@Unique
	private static final int NEAR_PLAYER_CHUNKS = 16;

	@Shadow @Final private List<Chunk> chunkList;
	@Shadow @Final private WorldServer world;

	/** Per autosave: whether the order hook ran, and whether it put players' changes first. */
	@Unique private boolean bluemapbta$orderHookRan, bluemapbta$putPlayersFirst;
	/** Chunks waiting to be saved before the autosave, or -1 if not counted (stats off, or a full save). */
	@Unique private int bluemapbta$waitingBefore = -1;

	@Inject(method = "saveChunks", at = @At("HEAD"), require = 0)
	private void bluemapbta$beforeSave(boolean force, ProgressListener progress, CallbackInfoReturnable<Boolean> cir) {
		bluemapbta$orderHookRan = false;
		bluemapbta$putPlayersFirst = false;
		bluemapbta$waitingBefore = !force && LiveUpdateStats.isEnabled() ? bluemapbta$countWaiting() : -1;
	}

	@WrapOperation(method = "saveChunks", at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;"),
			require = 0)
	private Iterator<Chunk> bluemapbta$orderPlayersFirst(List<Chunk> chunks, Operation<Iterator<Chunk>> original) {
		if (!BlueMapServer.isSavePlayerChangesFirst()) return original.call(chunks);
		bluemapbta$orderHookRan = true;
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
		bluemapbta$putPlayersFirst = true;
		return original.call(sorted);
	}

	@Inject(method = "saveChunks", at = @At("RETURN"), require = 0)
	private void bluemapbta$afterSave(boolean force, ProgressListener progress, CallbackInfoReturnable<Boolean> cir) {
		if (bluemapbta$waitingBefore <= 0) return; // a full save, stats off, or nothing to write
		int waiting = bluemapbta$countWaiting();
		LiveUpdateStats.recordAutosave(world.dimension.languageKey, bluemapbta$waitingBefore - waiting,
				!cir.getReturnValueZ(), // false: stopped at maxChunksSavedPerAutosave
				bluemapbta$putPlayersFirst, bluemapbta$orderHookRan, waiting);
	}

	@Unique
	private int bluemapbta$countWaiting() {
		int waiting = 0;
		for (Chunk chunk : chunkList) {
			if (chunk.needsSaving(false)) waiting++;
		}
		return waiting;
	}

}
