package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.TileEntityRecorder;
import net.minecraft.client.render.texture.Texture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Tells the tile entity recorder which texture is bound. */
@Mixin(value = Texture.class, remap = false)
public abstract class TextureMixin {

	@Inject(method = "bind", at = @At("HEAD"))
	private void bluemapbta$trackBoundTexture(CallbackInfoReturnable<Boolean> cir) {
		TileEntityRecorder.textureBound((Texture) (Object) this);
	}

}
