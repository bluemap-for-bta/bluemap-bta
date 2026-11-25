package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.BlockEntityRecorder;
import net.minecraft.client.render.tileentity.TileEntityRendererFlag;
import net.minecraft.core.world.World;
import net.minecraft.core.world.wind.WindProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Flags on the map hang in a fixed direction without sway (user choice for now; see PLAN.md, Deferred ideas):
 * while a flag is recorded, BTA's wind reads as direction 0, intensity 0.
 */
@Mixin(value = TileEntityRendererFlag.class, remap = false)
public abstract class TileEntityRendererFlagMixin {

	@Redirect(method = "doRender(Lnet/minecraft/client/render/tessellator/TessellatorGeneral;Lnet/minecraft/core/block/entity/TileEntityFlag;DDDF)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/core/world/wind/WindProvider;getWindDirection(Lnet/minecraft/core/world/World;FFF)F"))
	private float bluemapbta$windDirection(WindProvider wind, World world, float x, float y, float z) {
		return BlockEntityRecorder.isActive() ? 0f : wind.getWindDirection(world, x, y, z);
	}

	@Redirect(method = "doRender(Lnet/minecraft/client/render/tessellator/TessellatorGeneral;Lnet/minecraft/core/block/entity/TileEntityFlag;DDDF)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/core/world/wind/WindProvider;getWindIntensity(Lnet/minecraft/core/world/World;FFF)F"))
	private float bluemapbta$windIntensity(WindProvider wind, World world, float x, float y, float z) {
		return BlockEntityRecorder.isActive() ? 0f : wind.getWindIntensity(world, x, y, z);
	}

}
