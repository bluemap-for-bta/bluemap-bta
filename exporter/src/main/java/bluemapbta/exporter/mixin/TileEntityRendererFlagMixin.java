package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.TileEntityRecorder;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.render.tileentity.TileEntityRendererFlag;
import net.minecraft.core.world.World;
import net.minecraft.core.world.wind.WindProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Flags on the map hang in a fixed direction without sway: while a flag is recorded, BTA's wind reads as direction 0,
 * intensity 0.
 */
@Mixin(value = TileEntityRendererFlag.class, remap = false)
public abstract class TileEntityRendererFlagMixin {

	@WrapOperation(method = "doRender(Lnet/minecraft/client/render/tessellator/TessellatorGeneral;Lnet/minecraft/core/block/entity/TileEntityFlag;DDDF)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/core/world/wind/WindProvider;getWindDirection(Lnet/minecraft/core/world/World;FFF)F"))
	private float bluemapbta$calmWindDirection(WindProvider wind, World world, float x, float y, float z, Operation<Float> original) {
		return TileEntityRecorder.isActive() ? 0f : original.call(wind, world, x, y, z);
	}

	@WrapOperation(method = "doRender(Lnet/minecraft/client/render/tessellator/TessellatorGeneral;Lnet/minecraft/core/block/entity/TileEntityFlag;DDDF)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/core/world/wind/WindProvider;getWindIntensity(Lnet/minecraft/core/world/World;FFF)F"))
	private float bluemapbta$calmWindIntensity(WindProvider wind, World world, float x, float y, float z, Operation<Float> original) {
		return TileEntityRecorder.isActive() ? 0f : original.call(wind, world, x, y, z);
	}

}
