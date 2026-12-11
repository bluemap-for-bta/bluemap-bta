package bluemapbta.server.mixin;

import bluemapbta.server.BlueMapServer;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Halplibe has no server-stop or tick events. BlueMap is unloaded at the start of {@code stopServer()}, before the
 * worlds are saved and closed, and updates its player snapshots and samples the colour seasons at the end of each tick.
 */
@Mixin(value = MinecraftServer.class, remap = false)
public abstract class MinecraftServerMixin {

	@Inject(method = "stopServer", at = @At("HEAD"))
	private void bluemapbta$beforeStopServer(CallbackInfo ci) {
		BlueMapServer.handleServerStopping((MinecraftServer) (Object) this);
	}

	@Inject(method = "doTick", at = @At("TAIL"))
	private void bluemapbta$afterTick(CallbackInfo ci) {
		BlueMapServer.handleServerTick((MinecraftServer) (Object) this);
	}

}
