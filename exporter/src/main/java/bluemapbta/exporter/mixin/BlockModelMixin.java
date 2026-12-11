package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.ExportSettings;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.core.block.Block;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * While exporting, the export answers whether the world is a retro one (see {@link ExportSettings}). Model classes
 * that override {@code isRetro()} themselves (e.g. in mods) bypass this, so the export never sees them ask.
 */
@Mixin(value = BlockModel.class, remap = false)
public abstract class BlockModelMixin {

	@Shadow @Final public Block<?> block;

	@Inject(method = "isRetro()Z", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$answerIsRetro(CallbackInfoReturnable<Boolean> cir) {
		Boolean retro = ExportSettings.answerIsRetro(block);
		if (retro != null) cir.setReturnValue(retro);
	}

}
