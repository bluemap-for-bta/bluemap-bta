package bluemapbta.server;

/**
 * State shared by the autosave mixins (mixin classes can't be referenced at runtime), set during one autosave on the
 * server thread and read at its end.
 */
public final class ChunkSaveOrder {

	private ChunkSaveOrder() {}

	/** The players-first hook ran (false: it didn't apply, e.g. another mod replaces BTA's saving). */
	public static volatile boolean hookRan;
	/** The autosave walked players' changes first. */
	public static volatile boolean lastOrderPlayersFirst;

}
