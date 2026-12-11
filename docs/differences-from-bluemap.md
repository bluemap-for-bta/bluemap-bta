# Differences from BlueMap

BlueMap for BTA is built on BlueMap 5.31, so most of [BlueMap's wiki](https://bluemap.bluecolored.de/wiki/) applies:
the settings, the web app, markers, running behind a reverse proxy. This page lists where it doesn't. When the wiki
and this page disagree, this page is right for BlueMap for BTA.

## Installing and resource packs

- Install as described in this project's [README](../README.md), not the wiki's installation page. There is one
  server mod for BTA's Babric loader; no Bukkit, Paper, Spigot, Sponge, Forge, NeoForge or modern Fabric version.
- BlueMap doesn't download Minecraft's client jar, so there's no `accept-download` setting and no EULA prompt.
  Blocks come from the resource pack the exporter client mod makes; the wiki's advice on Minecraft resource packs
  doesn't apply. Without a pack, blocks are drawn as flat colours, and the map page, the console and `/bluemap`
  show the setup steps.
- When the pack changes (added, replaced or removed), each map redraws itself after `/bluemap reload` or a
  restart; no `force-update` needed.
- `scan-for-mod-resources` (`core.conf`) is off by default. The exported pack already holds every installed mod's
  blocks the way BTA draws them, and BTA mods' own model files aren't in a format BlueMap reads.

## Settings

The files are the same as on the wiki's [Configs](https://bluemap.bluecolored.de/wiki/configs/) pages, but live in
`config/bluemap-bta/`.

| Setting | File | Difference |
|---|---|---|
| `update-cooldown` | `core.conf` | Default 10 s (BlueMap: 60 s), half of it near online players. The first change to an area shows after about a second; further changes in the cooldown are collected into one update. |
| `skip-new-dimensions` | `core.conf` | New. Dimensions that shouldn't get a map automatically (see below). |
| `live-update-stats` | `core.conf` | New, default off. A log line every 10 minutes (only when something changed) on how quickly changes reach the map, including BTA's autosaves. |
| `metrics` | `core.conf` | Removed; nothing is reported anywhere. |
| `accept-download` | `core.conf` | Removed (see above). |
| `pause-checks-while-empty` | `plugin.conf` | New, default on. While nobody is online, the regular full check for changes pauses. Saved changes still show up. |
| `player-update-interval` | `plugin.conf` | New, default 1000 ms. How often player positions on the map update. |
| `save-player-changes-first` | `plugin.conf` | New, default on. BTA's autosave writes chunks players changed first (see Rendering). |
| `list-maps` | `plugin.conf` | New, default `visited`. The map page lists a dimension's map once a player has been there (`explored`: once it has chunks outside the spawn area BTA generates in every dimension; `always`: like BlueMap). The overworld is always listed. |
| `ambient-light` | `maps/*.conf` | New maps default to 0.1 (overworld, Drift) and 0.3 (nether). Night and dark places are darker than in BlueMap, following BTA's light curve. |
| `min-inhabited-time`, `ignore-missing-light-data` | `maps/*.conf` | Not in new map files: BTA doesn't save how long players stayed in a chunk (any `min-inhabited-time` above 0 hides the whole map), and its chunks always count as lit. |
| Storage | `storages/` | Only file storage. The SQL storages (MySQL, MariaDB, PostgreSQL, SQLite) were removed, so the wiki's SQL pages don't apply. |

**Maps for new dimensions:** BlueMap writes map files only on its first start. Here, every start (and
`/bluemap reload`) also adds a map for any dimension that doesn't have one yet, for example one a content mod adds.
To get rid of such a map, delete its file and list the dimension in `skip-new-dimensions`.

## Rendering

- Only BTA worlds. Modern Minecraft worlds can't be loaded.
- Blocks, block entities, biome and season colours come from the exported pack and follow BTA's rules. The map
  switches its colours when the world's season changes (a full re-render, areas near players first).
- Entities (mobs, items, paintings) aren't drawn.
- Changes show up within seconds of BTA saving them. Areas near online players are updated first, nearest first,
  ahead of a running full render, and with half the `update-cooldown`.
- BTA's autosave writes chunks players changed first (nearest first), so they reach the map at the next autosave
  instead of waiting behind other chunks. Only the order changes: the same chunks, at most `maxChunksSavedPerAutosave`
  per autosave, at the same times. `save-player-changes-first: false` keeps BTA's order; so does another mod replacing
  BTA's saving (`live-update-stats` reports it).
- Corner shading follows BTA (e.g. leaves shade less than stone).

## Web app

- The web app is branded "BlueMap for BTA".
- Player names are shown as plain text with their BTA nickname colour. BlueMap allowed HTML in names; this doesn't,
  since BTA players choose their own nicknames.
- After an update of the mod, the web app's files are replaced with the new version. Changes you made to the
  shipped files are overwritten; files you added stay.
- The built-in web server tells browsers to check for changed map files instead of caching them for a day.

## Commands and permissions

The commands are listed in the [README](../README.md#commands). They're for operators and the console; BTA has no
permission plugins, so the wiki's permission nodes don't apply.

## Add-ons

- BlueMap's add-on loader (jar files in the `packs/` folder) was removed. Other mods can use BlueMapAPI, which is
  included, as normal Fabric mods.
- Add-ons and tools from the wiki's list are written for BlueMap on modern Minecraft and haven't been tested here.

## For developers

What changed in BlueMap's code, how to bring back removed features, and what the exported pack format adds to
BlueMap's resource packs is documented in the BlueMap fork's `docs/` folder.
