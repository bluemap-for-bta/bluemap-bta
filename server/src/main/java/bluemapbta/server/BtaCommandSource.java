package bluemapbta.server;

import com.flowpowered.math.vector.Vector3d;
import de.bluecolored.bluemap.common.serverinterface.CommandSource;
import de.bluecolored.bluemap.common.serverinterface.ServerWorld;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.core.entity.player.Player;
import net.minecraft.core.net.command.TextFormatting;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Optional;

/**
 * A BTA command sender (player or console) as seen by BlueMap's commands.
 */
public class BtaCommandSource implements CommandSource {

	/**
	 * BlueMap's messages use vanilla's colour names; BTA's chat codes are in dye order (e.g. {@code §a} is purple
	 * in BTA but green in vanilla), so each colour maps to the closest BTA colour by name.
	 */
	private static final Map<NamedTextColor, TextFormatting> COLORS = Map.ofEntries(
			Map.entry(NamedTextColor.BLACK, TextFormatting.BLACK),
			Map.entry(NamedTextColor.DARK_BLUE, TextFormatting.BLUE),
			Map.entry(NamedTextColor.DARK_GREEN, TextFormatting.GREEN),
			Map.entry(NamedTextColor.DARK_AQUA, TextFormatting.CYAN),
			Map.entry(NamedTextColor.DARK_RED, TextFormatting.RED),
			Map.entry(NamedTextColor.DARK_PURPLE, TextFormatting.PURPLE),
			Map.entry(NamedTextColor.GOLD, TextFormatting.ORANGE),
			Map.entry(NamedTextColor.GRAY, TextFormatting.LIGHT_GRAY),
			Map.entry(NamedTextColor.DARK_GRAY, TextFormatting.GRAY),
			Map.entry(NamedTextColor.BLUE, TextFormatting.LIGHT_BLUE),
			Map.entry(NamedTextColor.GREEN, TextFormatting.LIME),
			Map.entry(NamedTextColor.AQUA, TextFormatting.LIGHT_BLUE),
			Map.entry(NamedTextColor.RED, TextFormatting.RED),
			Map.entry(NamedTextColor.LIGHT_PURPLE, TextFormatting.MAGENTA),
			Map.entry(NamedTextColor.YELLOW, TextFormatting.YELLOW),
			Map.entry(NamedTextColor.WHITE, TextFormatting.WHITE)
	);

	private final MinecraftServer server;
	private final net.minecraft.core.net.command.CommandSource delegate;

	public BtaCommandSource(MinecraftServer server, net.minecraft.core.net.command.CommandSource delegate) {
		this.server = server;
		this.delegate = delegate;
	}

	@Override
	public void sendMessage(Component text) {
		StringBuilder out = new StringBuilder();
		append(text, Style.empty(), out);
		// send line by line: BTA's chat doesn't show multi-line messages
		for (String line : out.toString().split("\n", -1)) {
			delegate.sendMessage(line);
		}
	}

	private static void append(Component component, Style parentStyle, StringBuilder out) {
		Style style = parentStyle.merge(component.style(), Style.Merge.Strategy.IF_ABSENT_ON_TARGET);
		if (component instanceof TextComponent textComponent && !textComponent.content().isEmpty()) {
			String[] lines = textComponent.content().split("\n", -1);
			for (int i = 0; i < lines.length; i++) {
				if (i > 0) out.append('\n');
				if (!lines[i].isEmpty()) out.append(formatting(style)).append(lines[i]);
			}
		}
		for (Component child : component.children()) {
			append(child, style, out);
		}
	}

	private static String formatting(Style style) {
		StringBuilder codes = new StringBuilder();
		codes.append(TextFormatting.RESET);
		TextColor color = style.color();
		if (color != null) codes.append(COLORS.get(NamedTextColor.nearestTo(color)));
		if (style.hasDecoration(TextDecoration.BOLD)) codes.append(TextFormatting.BOLD);
		if (style.hasDecoration(TextDecoration.ITALIC)) codes.append(TextFormatting.ITALIC);
		if (style.hasDecoration(TextDecoration.UNDERLINED)) codes.append(TextFormatting.UNDERLINE);
		if (style.hasDecoration(TextDecoration.STRIKETHROUGH)) codes.append(TextFormatting.STRIKETHROUGH);
		if (style.hasDecoration(TextDecoration.OBFUSCATED)) codes.append(TextFormatting.OBFUSCATED);
		return codes.toString();
	}

	/**
	 * BTA operators (and the console). Upstream's Fabric version allows moderators and up when no permissions
	 * mod is installed, which on a plain server also means operators.
	 */
	@Override
	public boolean hasPermission(String permission) {
		return delegate.hasAdmin();
	}

	@Override
	public Optional<Vector3d> getPosition() {
		Player player = sender();
		if (player == null) return Optional.empty();
		return Optional.of(new Vector3d(player.x, player.y, player.z));
	}

	@Override
	public Optional<ServerWorld> getWorld() {
		Player player = sender();
		if (player == null || player.world == null) return Optional.empty();
		return Optional.of(new BtaServerWorld(BlueMapServer.getWorldFolder(server), player.world.dimension.languageKey));
	}

	private @Nullable Player sender() {
		return delegate.getSender();
	}

}
