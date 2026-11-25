package bluemapbta.exporter.mixin;

import bluemapbta.exporter.BlueMapClient;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Halplibe has no per-frame event. At the end of each frame (where BTA draws its own resource download progress),
 * the pack export does a small slice of work and its progress is drawn.
 */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftMixin {

	@Inject(method = "run", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;screenshotListener()V"))
	private void bluemapbta$endOfFrame(CallbackInfo ci) {
		BlueMapClient.onFrame((Minecraft) (Object) this);
	}

}
