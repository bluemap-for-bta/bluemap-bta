package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.TileEntityRecorder;
import net.minecraft.client.render.renderer.DrawMode;
import net.minecraft.client.render.tessellator.TessellatorShader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;

/** While a tile entity is being recorded, the shader tessellator hands what it would draw to the recorder. */
@Mixin(value = TessellatorShader.class, remap = false)
public abstract class TessellatorShaderMixin {

	@Inject(method = "draw", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$recordDraw(CallbackInfo ci) {
		if (!TileEntityRecorder.isActive()) return;
		ci.cancel();
		TessellatorShader t = (TessellatorShader) (Object) this;
		// startDrawing() resets the vertex count and the buffer (checked in BTA 8.0.1), so skipping draw() leaves nothing stale
		t.drawing = false;
		int count = t.vertexCount;
		if (count == 0) return;
		if (t.drawMode != DrawMode.TRIANGLES) {
			TileEntityRecorder.addNote("tessellator: draw mode " + t.drawMode + " not recorded");
			return;
		}
		boolean color = (t.config & 1) != 0, texture = (t.config & 2) != 0, light = (t.config & 4) != 0, normal = (t.config & 8) != 0;
		int stride = 12 + (color ? 4 : 0) + (texture ? 8 : 0) + (light ? 1 : 0) + (normal ? 3 : 0);
		ByteBuffer data = t.data;
		float[] xyz = new float[count * 3];
		float[] uv = new float[count * 2];
		int[] colors = new int[count];
		for (int i = 0; i < count; i++) {
			int at = i * stride;
			xyz[i * 3] = data.getFloat(at);
			xyz[i * 3 + 1] = data.getFloat(at + 4);
			xyz[i * 3 + 2] = data.getFloat(at + 8);
			at += 12;
			if (color) {
				int r = data.get(at) & 0xFF, g = data.get(at + 1) & 0xFF, b = data.get(at + 2) & 0xFF, a = data.get(at + 3) & 0xFF;
				colors[i] = a << 24 | r << 16 | g << 8 | b;
				at += 4;
			} else {
				colors[i] = 0xFFFFFFFF;
			}
			if (texture) {
				uv[i * 2] = data.getFloat(at);
				uv[i * 2 + 1] = data.getFloat(at + 4);
			}
		}
		if (!texture) TileEntityRecorder.addNote("tessellator: untextured draw");
		TileEntityRecorder.addTriangles(xyz, uv, colors, count, "tessellator");
	}

}
