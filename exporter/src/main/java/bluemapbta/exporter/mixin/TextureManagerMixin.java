package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.TileEntityRecorder;
import net.minecraft.client.render.TextureManager;
import net.minecraft.client.render.texture.Texture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Tells the tile entity recorder which file a texture was loaded from, and about raw OpenGL texture binds. */
@Mixin(value = TextureManager.class, remap = false)
public abstract class TextureManagerMixin {

	@Inject(method = "loadTexture", at = @At("RETURN"))
	private void bluemapbta$rememberTexturePath(String path, CallbackInfoReturnable<Texture> cir) {
		if (TileEntityRecorder.isActive()) TileEntityRecorder.rememberTextureName(path, cir.getReturnValue());
	}

	@Inject(method = "bindTexture(I)V", at = @At("HEAD"))
	private void bluemapbta$trackRawGlBind(int glTexture, CallbackInfo ci) {
		TileEntityRecorder.glTextureBound(glTexture);
	}

}
