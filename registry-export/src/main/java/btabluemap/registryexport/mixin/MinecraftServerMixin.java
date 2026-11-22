package btabluemap.registryexport.mixin;

import btabluemap.registryexport.RegistryExport;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Halplibe's AFTER_SERVER_START fires before the worlds are loaded, so the export hooks the end of
 * {@code startServer()} instead, where every dimension world exists.
 */
@Mixin(value = MinecraftServer.class, remap = false)
public abstract class MinecraftServerMixin {

	@Inject(method = "startServer", at = @At("RETURN"))
	private void btabluemap$afterStartServer(CallbackInfoReturnable<Boolean> cir) {
		if (Boolean.TRUE.equals(cir.getReturnValue())) RegistryExport.export((MinecraftServer) (Object) this);
	}

}
