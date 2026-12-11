package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.TileEntityRecorder;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.render.EntityRendererDispatcher;
import net.minecraft.client.render.tessellator.TessellatorGeneral;
import net.minecraft.client.render.tileentity.TileEntityRendererMobSpawner;
import net.minecraft.core.entity.Entity;
import net.minecraft.core.entity.Mob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A spawner's mob picks a random look (e.g. one of the pig skins). On the map it always has the first one: while a
 * spawner is recorded, its mob is drawn with skin variant 0 (the game's own spawner keeps its variant).
 */
@Mixin(value = TileEntityRendererMobSpawner.class, remap = false)
public abstract class TileEntityRendererMobSpawnerMixin {

	@WrapOperation(method = "doRender(Lnet/minecraft/client/render/tessellator/TessellatorGeneral;Lnet/minecraft/core/block/entity/TileEntityMobSpawner;DDDF)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/EntityRendererDispatcher;renderEntityWithPosYaw(Lnet/minecraft/client/render/tessellator/TessellatorGeneral;Lnet/minecraft/core/entity/Entity;DDDFF)V"))
	private void bluemapbta$useSkinVariantZero(EntityRendererDispatcher dispatcher, TessellatorGeneral tessellator, Entity entity,
									  double x, double y, double z, float yaw, float partialTick, Operation<Void> original) {
		if (!TileEntityRecorder.isActive() || !(entity instanceof Mob mob)) {
			original.call(dispatcher, tessellator, entity, x, y, z, yaw, partialTick);
			return;
		}
		int variant = mob.getSkinVariant();
		mob.setSkinVariant(0);
		try {
			original.call(dispatcher, tessellator, entity, x, y, z, yaw, partialTick);
		} finally {
			mob.setSkinVariant(variant);
		}
	}

}
