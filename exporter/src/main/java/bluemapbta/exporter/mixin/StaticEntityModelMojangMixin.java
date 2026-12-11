package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.TileEntityRecorder;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.useless.dragonfly.data.entity.mojang.Bone;
import org.useless.dragonfly.models.entity.mojang.StaticEntityModelMojang;

import java.nio.ByteBuffer;

/**
 * While a tile entity is being recorded, an entity model's {@code render()} hands its geometry to the recorder
 * instead of drawing it. The model's compiled GPU buffer can't be read back, so the bones are tessellated again on
 * the CPU (the same code that built the buffer), and the bone transforms the shader would apply are applied here.
 */
@Mixin(value = StaticEntityModelMojang.class, remap = false)
public abstract class StaticEntityModelMojangMixin {

	@Shadow @Final private static StaticEntityModelMojang.TessellatorEntity entityTessellator;
	@Shadow @Final public StaticEntityModelMojang.BoneEntry[] bones;

	@Shadow protected abstract void renderBone(StaticEntityModelMojang.TessellatorEntity tessellator, StaticEntityModelMojang.BoneEntry entry);
	@Shadow protected abstract boolean boneTransform(Bone bone, Matrix4f dest);

	/** Bytes per vertex in {@code TessellatorEntity}: position 3f, uv 2f, normal 3b, bone index 1f. */
	@Unique private static final int bluemapbta$STRIDE = 27;

	@Inject(method = "render", at = @At("HEAD"), cancellable = true)
	private void bluemapbta$recordModelGeometry(CallbackInfo ci) {
		if (!TileEntityRecorder.isActive()) return;
		ci.cancel();
		Matrix4f[] boneMatrices = new Matrix4f[bones.length];
		for (StaticEntityModelMojang.BoneEntry entry : bones) {
			Matrix4f m = new Matrix4f();
			boneMatrices[entry.index()] = boneTransform(entry.bone(), m) ? null : m; // null: hidden
		}
		StaticEntityModelMojang.TessellatorEntity t = entityTessellator;
		t.startDrawingQuads();
		try {
			for (StaticEntityModelMojang.BoneEntry entry : bones) renderBone(t, entry);
		} finally {
			t.drawing = false;
		}
		ByteBuffer data = t.data;
		int count = t.vertexCount;
		float[] xyz = new float[count * 3];
		float[] uv = new float[count * 2];
		int[] colors = new int[count];
		int kept = 0;
		Vector3f p = new Vector3f();
		for (int quad = 0; quad + 5 < count; quad += 6) {
			int bone = (int) data.getFloat(quad * bluemapbta$STRIDE + 23);
			Matrix4f m = bone >= 0 && bone < boneMatrices.length ? boneMatrices[bone] : null;
			if (m == null) continue;
			for (int i = quad; i < quad + 6; i++) {
				int at = i * bluemapbta$STRIDE;
				m.transformPosition(data.getFloat(at), data.getFloat(at + 4), data.getFloat(at + 8), p);
				xyz[kept * 3] = p.x;
				xyz[kept * 3 + 1] = p.y;
				xyz[kept * 3 + 2] = p.z;
				uv[kept * 2] = data.getFloat(at + 12);
				uv[kept * 2 + 1] = data.getFloat(at + 16);
				colors[kept] = 0xFFFFFFFF;
				kept++;
			}
		}
		TileEntityRecorder.addTriangles(xyz, uv, colors, kept, "model");
	}

}
