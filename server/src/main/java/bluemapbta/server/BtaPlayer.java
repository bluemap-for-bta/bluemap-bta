package bluemapbta.server;

import com.flowpowered.math.vector.Vector3d;
import de.bluecolored.bluemap.common.plugin.text.Text;
import de.bluecolored.bluemap.common.serverinterface.Gamemode;
import de.bluecolored.bluemap.common.serverinterface.Player;
import de.bluecolored.bluemap.common.serverinterface.ServerWorld;
import de.bluecolored.bluemap.core.util.Key;
import net.minecraft.core.enums.LightLayer;
import net.minecraft.core.net.command.TextFormatting;
import net.minecraft.core.world.World;
import net.minecraft.core.world.pos.TilePos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.entity.player.PlayerServer;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.UUID;

/**
 * A snapshot of an online BTA player for BlueMap. {@link #update()} copies the values from the player entity and
 * must run on the server thread; BlueMap reads them from its own threads.
 * <p>
 * The entity is looked up by UUID on each update, because BTA replaces it on respawn and dimension changes
 * ({@code PlayerList.recreatePlayerEntity}).
 */
public class BtaPlayer extends Player {

	/**
	 * BTA's chat colours (codes 0-f, in dye order), from the client's {@code textures/misc/colors_chat.png}.
	 * The server can't see a client resource pack that changes them, so these are the defaults.
	 */
	private static final String[] CHAT_COLORS = {
			"#ffffff", "#ffaa00", "#fc26a3", "#5ed2ff", "#fff152", "#65ea13", "#ff7fec", "#6e6e6e",
			"#b3b3b3", "#09a0ae", "#7824ff", "#0d4dff", "#8f5224", "#268217", "#e82020", "#303030"
	};

	private final UUID uuid;
	private final Path worldFolder;
	private final MinecraftServer server;

	private volatile Text name;
	private volatile @Nullable String nameColor;
	private volatile ServerWorld world;
	private volatile Vector3d position = Vector3d.ZERO;
	private volatile Vector3d rotation = Vector3d.ZERO;
	private volatile int skyLight, blockLight;
	private volatile boolean sneaking;
	private volatile Gamemode gamemode = Gamemode.SURVIVAL;

	public BtaPlayer(MinecraftServer server, PlayerServer player, Path worldFolder) {
		this.uuid = player.uuid;
		this.worldFolder = worldFolder;
		this.server = server;
		update(player);
	}

	public void update() {
		for (PlayerServer player : server.playerList.playerEntities) {
			if (uuid.equals(player.uuid)) {
				update(player);
				return;
			}
		}
	}

	private void update(PlayerServer player) {
		String nickname = player.nickname;
		String displayName = nickname != null && !nickname.isEmpty() ? nickname : player.username;
		this.name = Text.of(TextFormatting.removeAllFormatting(displayName));
		this.nameColor = chatColor(player.chatColor);

		World btaWorld = player.world;
		if (btaWorld != null) {
			Key dimension = BtaServerWorld.dimensionKey(btaWorld.dimension.languageKey);
			if (world == null || !world.getDimension().equals(dimension)) this.world = new BtaServerWorld(worldFolder, btaWorld.dimension.languageKey);
			TilePos pos = new TilePos((int) Math.floor(player.x), (int) Math.floor(player.y), (int) Math.floor(player.z));
			this.skyLight = btaWorld.getSavedLightValue(LightLayer.Sky, pos);
			this.blockLight = btaWorld.getSavedLightValue(LightLayer.Block, pos);
		}

		this.position = new Vector3d(player.x, player.y, player.z);
		this.rotation = new Vector3d(player.xRot, player.yRot, 0);
		this.sneaking = player.isSneaking();
		this.gamemode = gamemode(player.getGamemode());
	}

	/**
	 * White (code 0) is BTA's default chat colour, so it maps to the web app's default name style.
	 */
	private static @Nullable String chatColor(byte code) {
		if (code <= 0 || code >= CHAT_COLORS.length) return null;
		return CHAT_COLORS[code];
	}

	/**
	 * BTA ids look like {@code minecraft:gamemode/survival}; hardcore is shown as survival.
	 */
	private static Gamemode gamemode(net.minecraft.core.player.gamemode.@Nullable Gamemode gamemode) {
		if (gamemode == null) return Gamemode.SURVIVAL;
		String id = gamemode.getId();
		String name = id.substring(id.lastIndexOf('/') + 1);
		return switch (name) {
			case "creative" -> Gamemode.CREATIVE;
			case "adventure" -> Gamemode.ADVENTURE;
			case "spectator" -> Gamemode.SPECTATOR;
			default -> Gamemode.SURVIVAL;
		};
	}

	@Override
	public UUID getUuid() {
		return uuid;
	}

	@Override
	public Text getName() {
		return name;
	}

	@Override
	public @Nullable String getNameColor() {
		return nameColor;
	}

	@Override
	public ServerWorld getWorld() {
		return world;
	}

	@Override
	public Vector3d getPosition() {
		return position;
	}

	@Override
	public Vector3d getRotation() {
		return rotation;
	}

	@Override
	public int getSkyLight() {
		return skyLight;
	}

	@Override
	public int getBlockLight() {
		return blockLight;
	}

	@Override
	public boolean isSneaking() {
		return sneaking;
	}

	/**
	 * BTA has no invisibility effect.
	 */
	@Override
	public boolean isInvisible() {
		return false;
	}

	@Override
	public Gamemode getGamemode() {
		return gamemode;
	}

}
