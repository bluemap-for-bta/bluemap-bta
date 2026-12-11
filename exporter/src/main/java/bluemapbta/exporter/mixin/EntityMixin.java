package bluemapbta.exporter.mixin;

import bluemapbta.exporter.export.PackExporter;
import net.minecraft.client.world.WorldEmpty;
import net.minecraft.core.entity.Entity;
import net.minecraft.core.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Random;

/**
 * While the pack is exported, every new entity in the export's empty world (a spawner's mob, an item on display, a
 * mod's entity drawn by its tile entity) gets the same random seed, so random looks (pose, size, variant) come out the same in every export: the
 * pack is named by its content, and an export that only differs by chance would get a new name and make the server
 * redraw its maps for nothing.
 */
@Mixin(value = Entity.class, remap = false)
public abstract class EntityMixin {

	@Shadow
	protected Random random;

	@Inject(method = "<init>(Lnet/minecraft/core/world/World;)V", at = @At("RETURN"))
	private void bluemapbta$seedRandomDuringExport(World world, CallbackInfo ci) {
		if (world == WorldEmpty.INSTANCE && PackExporter.isRunning() && random != null) random.setSeed(0x5EED);
	}

}
