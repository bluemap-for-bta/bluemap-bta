package bluemapbta.server.mixin;

import bluemapbta.server.ChunkSaveOrder;
import de.bluecolored.bluemap.common.rendermanager.LiveUpdateStats;
import net.minecraft.core.world.chunk.Chunk;
import net.minecraft.server.world.WorldServer;
import net.minecraft.server.world.chunk.provider.ChunkProviderServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Feeds BTA's autosaves into {@link LiveUpdateStats} (only while the admin has turned it on): chunks written, whether
 * the limit per autosave was reached, whether players' changes went first ({@link ChunkSaveOrderMixin}), and how
 * many chunks still wait. The map sees a change only once BTA writes the chunk. Reads only.
 */
@Mixin(value = ChunkProviderServer.class, remap = false)
public abstract class ChunkProviderServerMixin {

	@Shadow @Final private List<Chunk> chunkList;
	@Shadow @Final private WorldServer world;

	private int bluemapbta$waitingBefore = -1;

	@Inject(method = "saveChunks", at = @At("HEAD"))
	private void bluemapbta$beforeSave(boolean force, net.minecraft.core.world.ProgressListener progress,
	                                   CallbackInfoReturnable<Boolean> cir) {
		ChunkSaveOrder.hookRan = false;
		ChunkSaveOrder.lastOrderPlayersFirst = false;
		bluemapbta$waitingBefore = !force && LiveUpdateStats.isEnabled() ? bluemapbta$countWaiting() : -1;
	}

	@Inject(method = "saveChunks", at = @At("RETURN"))
	private void bluemapbta$afterSave(boolean force, net.minecraft.core.world.ProgressListener progress,
	                                  CallbackInfoReturnable<Boolean> cir) {
		if (bluemapbta$waitingBefore <= 0) return; // a full save, stats off, or nothing to write
		int waiting = bluemapbta$countWaiting();
		LiveUpdateStats.autosave(world.dimension.languageKey, bluemapbta$waitingBefore - waiting,
				!cir.getReturnValueZ(), // false: stopped at maxChunksSavedPerAutosave
				ChunkSaveOrder.lastOrderPlayersFirst, ChunkSaveOrder.hookRan, waiting);
	}

	private int bluemapbta$countWaiting() {
		int waiting = 0;
		for (Chunk chunk : chunkList) {
			if (chunk.needsSaving(false)) waiting++;
		}
		return waiting;
	}

}
