package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.FontBufferCache;
import bluemapbta.exporter.export.TileEntityRecorder;
import net.minecraft.client.render.tessellator.TessellatorFont;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A compiled text mesh rendered while a tile entity is recorded: its glyphs go to the recorder. */
@Mixin(value = TessellatorFont.FontRenderBuffer.class, remap = false)
public abstract class FontRenderBufferMixin {

	@Shadow @Final private int[] metadata;

	@Inject(method = "render", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$recordBufferGlyphs(CallbackInfo ci) {
		if (!TileEntityRecorder.isActive()) return;
		ci.cancel();
		FontBufferCache.bufferRendered(this, metadata);
	}

}
