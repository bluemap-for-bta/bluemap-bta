package bluemapbta.server.mixin;

import bluemapbta.server.BlueMapServer;
import net.minecraft.server.entity.player.PlayerServer;
import net.minecraft.server.net.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Halplibe has no player join/leave events.
 */
@Mixin(value = PlayerList.class, remap = false)
public abstract class PlayerListMixin {

	@Inject(method = "playerLoggedIn", at = @At("TAIL"))
	private void bluemapbta$afterPlayerLoggedIn(PlayerServer player, CallbackInfo ci) {
		BlueMapServer.handlePlayerJoin(player);
	}

	@Inject(method = "playerLoggedOut", at = @At("HEAD"))
	private void bluemapbta$beforePlayerLoggedOut(PlayerServer player, CallbackInfo ci) {
		BlueMapServer.handlePlayerLeave(player);
	}

}
