package bluemapbta.client.mixin;

import bluemapbta.client.BlueMapClient;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Halplibe has no client tick event. The pack export runs in small slices on the main thread every tick.
 */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftMixin {

	@Inject(method = "runTick", at = @At("TAIL"))
	private void bluemapbta$afterRunTick(CallbackInfo ci) {
		BlueMapClient.onClientTick((Minecraft) (Object) this);
	}

}
