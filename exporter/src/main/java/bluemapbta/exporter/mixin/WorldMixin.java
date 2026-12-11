package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.TileEntityRecorder;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.entity.TileEntity;
import net.minecraft.core.world.World;
import net.minecraft.core.world.pos.TilePosc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * While a tile entity is recorded in the empty world, the world answers for the recorded block's own position with
 * that block, its meta and the tile entity: some renderers read their block from the world instead of the tile
 * entity (e.g. Quite Better's wall flags read the flag's direction there). Everywhere else nothing changes.
 */
@Mixin(value = World.class, remap = false)
public abstract class WorldMixin {

	@Inject(method = "getBlockType(Lnet/minecraft/core/world/pos/TilePosc;)Lnet/minecraft/core/block/Block;", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$overrideRecordedBlockType(TilePosc pos, CallbackInfoReturnable<Block<?>> cir) {
		Block<?> block = TileEntityRecorder.recordedBlockAt(this, pos);
		if (block != null) cir.setReturnValue(block);
	}

	@Inject(method = "getBlockData(Lnet/minecraft/core/world/pos/TilePosc;)I", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$overrideRecordedBlockData(TilePosc pos, CallbackInfoReturnable<Integer> cir) {
		if (TileEntityRecorder.recordedBlockAt(this, pos) != null) cir.setReturnValue(TileEntityRecorder.recordedBlockMeta());
	}

	@Inject(method = "getTileEntity(Lnet/minecraft/core/world/pos/TilePosc;)Lnet/minecraft/core/block/entity/TileEntity;", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$overrideRecordedTileEntity(TilePosc pos, CallbackInfoReturnable<TileEntity> cir) {
		if (TileEntityRecorder.recordedBlockAt(this, pos) != null) cir.setReturnValue(TileEntityRecorder.recordedTile());
	}

}
