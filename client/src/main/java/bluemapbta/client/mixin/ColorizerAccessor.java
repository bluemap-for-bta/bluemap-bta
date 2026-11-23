package bluemapbta.client.mixin;

import net.minecraft.client.render.colorizer.Colorizer;
import net.minecraft.client.render.texturepack.TexturePack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * A colorizer only returns colours once {@code Colorizer.setup} has picked the texture pack its colormaps come from,
 * and {@code setup} needs a loaded world. The exporter runs at the title screen, so it sets the pack itself.
 */
@Mixin(value = Colorizer.class, remap = false)
public interface ColorizerAccessor {

	@Accessor("texturePack")
	void bluemapbta$setTexturePack(TexturePack texturePack);

}
