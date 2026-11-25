package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.BlockEntityRecorder;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.client.render.tessellator.TessellatorFont;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;

/**
 * Text: glyphs drawn right away ({@code draw}) are recorded while a tile entity is; glyphs compiled into a buffer
 * ({@code record}, e.g. sign text meshes, which BTA caches) are kept with the buffer for when it is rendered.
 */
@Mixin(value = TessellatorFont.class, remap = false)
public abstract class TessellatorFontMixin {

	@Shadow private ByteBuffer data;
	@Shadow @Final private IntArrayList renderRanges;
	@Shadow private int texture;
	@Shadow private int start;
	@Shadow private int vertexCount;
	@Shadow private boolean drawing;

	@Inject(method = "draw", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$record(CallbackInfo ci) {
		if (!BlockEntityRecorder.isActive() || !drawing) return;
		ci.cancel();
		drawing = false;
		int[] ranges = new int[renderRanges.size() + (texture != -1 ? 3 : 0)];
		for (int i = 0; i < renderRanges.size(); i++) ranges[i] = renderRanges.getInt(i);
		if (texture != -1) {
			ranges[ranges.length - 3] = texture;
			ranges[ranges.length - 2] = start;
			ranges[ranges.length - 1] = vertexCount;
		}
		BlockEntityRecorder.addGlyphs(data.duplicate().order(data.order()).flip(), ranges);
	}

	@Inject(method = "record", at = @At("RETURN"))
	private void bluemapbta$keep(int vao, int vbo, CallbackInfoReturnable<TessellatorFont.FontRenderBuffer> cir) {
		BlockEntityRecorder.fontBufferCreated(cir.getReturnValue(), data);
	}

}
