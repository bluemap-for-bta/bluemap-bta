package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.ExportLook;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.core.block.Block;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** While exporting, the export answers whether the world is a retro one (see {@link ExportLook}). */
@Mixin(value = BlockModel.class, remap = false)
public abstract class BlockModelMixin {

	@Shadow @Final public Block<?> block;

	@Inject(method = "isRetro()Z", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$exportRetro(CallbackInfoReturnable<Boolean> cir) {
		Boolean retro = ExportLook.isRetro(block);
		if (retro != null) cir.setReturnValue(retro);
	}

}
