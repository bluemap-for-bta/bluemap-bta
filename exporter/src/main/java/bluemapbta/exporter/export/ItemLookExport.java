package bluemapbta.exporter.export;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.*;

/**
 * Item looks as statues hold them: records every item (damage 0-15) as model quads, one recording per export step, for
 * the attachments in {@code btaBlockEntities.json} to pick from.
 */
final class ItemLookExport {

	private final HeldItemLooks heldItems;
	private final SavedFieldExport savedFields;

	/** Item looks as statues hold them: model by {@code <item id>} or {@code <item id>/<damage>} (if that looks different). */
	final JsonObject models = new JsonObject();
	/** The recordings still to do (one per step); null until some block holds items. */
	Deque<Runnable> work;

	ItemLookExport(HeldItemLooks heldItems, SavedFieldExport savedFields) {
		this.heldItems = heldItems;
		this.savedFields = savedFields;
	}

	/** Queues recording every item's look (once per export), damage 0-15, one recording per step. */
	void queueItemLooks() {
		if (work != null) return;
		work = new ArrayDeque<>();
		for (net.minecraft.core.item.Item item : net.minecraft.core.item.Item.itemsList) {
			if (item == null) continue;
			String[] first = new String[1];
			for (int damage = 0; damage < 16; damage++) {
				int d = damage;
				work.add(() -> {
					if (d > 0 && first[0] == null) return; // damage 0 failed: skip the item
					JsonArray quads;
					try {
						quads = heldItems.itemQuads(new net.minecraft.core.item.ItemStack(item, 1, d));
					} catch (RuntimeException e) {
						// a damage value the item's model doesn't handle (e.g. a rotatable block's texture table
						// only covers its real states): it never occurs in the game, the item keeps its damage-0 look
						if (d > 0) return;
						throw e;
					}
					if (quads.isEmpty()) return;
					String look = BlockEntityLooks.lookKey(quads);
					if (d == 0) first[0] = look;
					else if (look.equals(first[0])) return;
					models.addProperty(d == 0 ? Integer.toString(item.id) : item.id + "/" + d, savedFields.sharedModel(quads));
				});
			}
		}
	}

}
