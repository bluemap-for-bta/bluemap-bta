package bluemapbta.server.mixin;

import bluemapbta.server.BlueMapServer;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Halplibe has no server-stop event, so BlueMap is unloaded at the start of {@code stopServer()},
 * before the worlds are saved and closed.
 */
@Mixin(value = MinecraftServer.class, remap = false)
public abstract class MinecraftServerMixin {

	@Inject(method = "stopServer", at = @At("HEAD"))
	private void bluemapbta$beforeStopServer(CallbackInfo ci) {
		BlueMapServer.onServerStopping((MinecraftServer) (Object) this);
	}

}
