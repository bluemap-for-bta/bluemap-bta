package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.TileEntityRecorder;
import net.minecraft.client.render.block.color.BlockColorCustom;
import net.minecraft.client.render.colorizer.Colorizer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Items like grass and leaves are coloured from the world's loaded colour map, which is empty at the title screen.
 * While the exporter records them, the colour is a marker for the colour map instead (the map colours them by season).
 */
@Mixin(value = BlockColorCustom.class, remap = false)
public abstract class BlockColorCustomMixin {

	@Shadow @Final public Colorizer colorizer;

	@Inject(method = "getFallbackColor", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$useColorizerMarker(int meta, int tintIndex, CallbackInfoReturnable<Integer> cir) {
		Integer color = TileEntityRecorder.markerColorFor(colorizer);
		if (color != null) cir.setReturnValue(color);
	}

}
