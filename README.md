# BlueMap for BTA

![BlueMap for BTA](docs/banner.png)

A live 3D web map for [Better than Adventure!](https://www.betterthanadventure.net/) servers, built on
[BlueMap](https://github.com/BlueMap-Minecraft/BlueMap) 5.31. Every block is drawn the way the game draws it, content
mods included. Players just open the map in a browser.

![The web map: a freshly generated BTA world, with a player's marker on the beach](docs/screenshot-map.png)

Unofficial: not affiliated with or endorsed by BlueMap or Better than Adventure; please report issues
[here](https://github.com/bluemap-for-bta/bluemap-bta/issues), not to them. **AI disclosure:** developed with
assistance from Claude, an AI model by Anthropic.

## What you need

- **Server:** Better than Adventure! **8.0.1** with the BTA Fabric loader (Babric) 0.18.4-bta.11 or newer, Java 17+.
  If it already runs mods, you have Babric; otherwise see
  [Turnip Labs' BTA Fabric instance](https://github.com/Turnip-Labs/bta-fabric-instance-repo).
- **About 1 GB more memory** for the server, e.g. `-Xmx3G` instead of `-Xmx2G` (on a rented server: the panel's
  memory setting). BlueMap for BTA uses about 0.5 GB.
- **A port for the map** (8100 by default) that players can reach. Rented server: see [Hosted servers](#hosted-servers).
- **A BTA 8.0.1 client** with the same loader (e.g. a MultiMC or Prism Launcher instance) and **the server's content
  mods in the same versions**. A content mod is one that adds blocks or items. Other client mods can stay, and
  server-only mods without blocks don't matter. The client needs a window (no headless machine), and only has to
  start once.
- **Downloads:** both jars from the [releases page](https://github.com/bluemap-for-bta/bluemap-bta/releases), and
  [Halplibe 6.2.0](https://github.com/Turnip-Labs/bta-halplibe) (skip it where a mod already brought it).

## Setup

1. **Client:** put `bluemap-bta-exporter-<version>.jar` and Halplibe into the client's `mods/`, start it, and wait on
   the title screen until the top-right corner says `BlueMap: map resources ready` (about a minute; a few with large
   content mods; you can play meanwhile, but the title screen is faster).

   ![The title screen with the status line in the top-right corner](docs/screenshot-title-exporting.png)

2. **Copy the pack:** from the client's game folder (the one with its `mods/`; in MultiMC or Prism: right-click the
   instance → **Folder**), copy `bluemap-bta/packs/bluemap-bta-resources-<hash>.zip` into the **same path in the
   server's main folder**: `bluemap-bta/packs/`, next to the server's `mods/`. Keep it zipped.
3. **Server:** put `bluemap-bta-server-<version>.jar` and Halplibe into the server's `mods/` and start it. The console
   says `Using the BTA resource pack bluemap-bta-resources-<hash>.zip`.
4. **Open the map** at `http://<your server's address>:8100` (`http://localhost:8100` on the same computer). It fills
   in while it renders, areas near players first; players can play meanwhile.

Done. The exporter can stay installed (it only exports again when something that affects the blocks changes) or be
removed.

**Started the server before copying the pack?** The map then shows flat placeholder colours, and the console and the
map page say what to do: copy the pack into `bluemap-bta/packs/` and run `/bluemap reload` (console, or in chat as an
operator). The map is redrawn with the real blocks, near players first; that can take minutes to hours depending on
the world's size. Until then the map page shows a notice and `/bluemap` shows the progress.

### Hosted servers

- **Upload the pack** with the host's file manager or SFTP: `bluemap-bta/packs/` goes in the server's main folder,
  next to `mods/`.
- **The map needs its own port** (not the game port), and many hosts only open the game port. Ask for an extra port
  (often called an "allocation" or "additional port"), set it as `port` in `config/bluemap-bta/webserver.conf` and
  restart. To serve the map from your own domain, see BlueMap's
  [reverse proxy guide](https://bluemap.bluecolored.de/wiki/webserver/ReverseProxy.html).

## When you change mods, textures or settings

- **Added or updated content mods?** Do the same in the client, start it (it exports a new pack), copy the pack over
  and run `/bluemap reload`.
- **The pack shows blocks the way that client draws them**, so texture packs, the font, installed mods and these
  video settings are part of it: Connected Glass, Biome Water, Tree Shadows, Text Outline Quality, 3D items. Change
  one and the client exports again. If the blocks look different, the pack gets a new name: copy it over and the
  server redraws its maps. Otherwise nothing to do. (Leaves are always drawn Fancy.)
- **Updating BlueMap for BTA:** install the new version of both jars. If a release needs a new export, its notes say
  so.
- **Old packs** stay on both sides; the log says which can be deleted. With several packs, the server uses the one
  that fits its worlds best.
- **Don't share the pack publicly:** it contains textures from BTA and your content mods. Anyone can make their own.

## Troubleshooting

**The map shows placeholder colours.** No `Using the BTA resource pack ...` line in the console (after starting or
`/bluemap reload`)? Then the server didn't find the zip: it must be in `bluemap-bta/packs/` (not `bluemap-bta/`,
`mods/` or `config/`), still zipped, with its name starting `bluemap-bta-resources-`. With the line, the map is still
redrawing: watch `/bluemap`; the console says when it's finished.

**Some blocks stay placeholders.** The server's warning after loading the pack lists them: they come from a mod the
client didn't have, or had in another version. Install it in the client in the server's version, let it export
again, copy the new zip and run `/bluemap reload`. Mods with different versions on both sides are warned about too
(their blocks may look different).

**The status line never appears in the client.** Check that the exporter jar and Halplibe are in the client's `mods/`
and that it's BTA 8.0.1. If it says `BlueMap: preparing map resources failed (see the log)`, the reason is in the
client's `logs/latest.log`; please include it in an issue.

**The map page doesn't load.** Check that the console says `WebServer bound to all network interfaces on port 8100`
(or your port), that you use that port (`config/bluemap-bta/webserver.conf`), and that it's open: on a rented server
see [Hosted servers](#hosted-servers); at home, allow it in the firewall and forward it in your router for players
outside your network.

**Changes take a while to show.** The map sees a change once the server saves it, and BTA saves at most
`maxChunksSavedPerAutosave` chunks per autosave (`server.properties`). Changes near players go first; raising the
value gets the rest onto the map sooner, at the cost of more disk writes. For details, set `live-update-stats: true`
in `config/bluemap-bta/core.conf` (a log summary every 10 minutes in which something changed).

**Something else?** Open an [issue](https://github.com/bluemap-for-bta/bluemap-bta/issues) with the server's
`logs/latest.log` (and the client's, if the export is involved).

## Reference

### How it works

The map draws BTA's own block models, textures, connections and colours, and those of every content mod, without
anyone writing map support for a mod. For that, the blocks are exported once from a real BTA client with the server's
mods, hence two jars:

- `bluemap-bta-server-<version>.jar`: the **server mod**. Renders the map and runs the web server.
- `bluemap-bta-exporter-<version>.jar`: a small **client mod** for whoever sets up the map. It saves the blocks as a
  resource pack (a zip) for the server. Players don't need it.

Singleplayer worlds aren't supported yet. Coming from BlueMap on other platforms? See
[what's different](docs/differences-from-bluemap.md) (settings, removed features such as SQL storage and addons).

### Files on the server

| Where | What |
|---|---|
| `config/bluemap-bta/core.conf` | Render threads, update timing, data folder |
| `config/bluemap-bta/plugin.conf` | Player markers (hide all, or players sneaking or in the dark; players can't hide themselves), how often positions update, pausing while nobody is online, which maps are listed |
| `config/bluemap-bta/webserver.conf` | Port (default 8100), web server on/off |
| `config/bluemap-bta/webapp.conf` | Web app defaults (view distances, zoom) |
| `config/bluemap-bta/maps/*.conf` | One file per map: world, dimension, name, colours, cave removal, light |
| `config/bluemap-bta/bta-registry.json` | Written on every start: BTA's blocks, biomes and dimensions for the renderer |
| `bluemap-bta/packs/` | The resource pack(s) exported by the client |
| `bluemap-bta/` | Rendered tiles, the web app, generated files |

- **Maps** are created for the overworld, the nether and the Drift, and for dimensions added later (e.g. by a content
  mod) at the next start. The overworld map hides caves below sea level, the nether map hides the roof (see the
  comments in each file).
- **The map page lists a dimension's map once a player has been there** (reload the page to see it).
  `list-maps` in `plugin.conf` can list them by explored chunks instead, or always.
- **To not get a map for a dimension,** delete its file and list the dimension in `skip-new-dimensions` in
  `core.conf`. A world folder no map uses yet (e.g. after changing `level-name`) also gets maps, with a log warning
  naming the new files; delete them if you don't want them.

### Commands

For operators and the console:

| Command | What it does |
|---|---|
| `/bluemap` | Status: maps, render progress (and what to do while the resource pack is missing) |
| `/bluemap maps` | List the maps |
| `/bluemap reload` | Reload settings and the resource pack |
| `/bluemap update [map] [radius]` | Render changed areas |
| `/bluemap force-update [map] [radius]` | Re-render everything (or around you) |
| `/bluemap freeze <map>`, `unfreeze <map>` | Stop / resume updates of a map |
| `/bluemap purge <map>` | Delete a map's rendered tiles |
| `/bluemap stop`, `start` | Pause / resume all rendering |
| `/bluemap tasks` | Show or cancel running renders |
| `/bluemap version`, `help` | |

### What the map shows

- **Shown:** blocks with their real models, textures, connections, biome and season colours (following the world's
  season) and corner shading; signs with text and pictures, flags, statues with poses, armour and held items, jars,
  lanterns, spawners with their mob, gold meshes with their item; players live with their nickname colour and skin.
  Changes appear a few seconds after the server saves them. Retro world types show blocks with their retro look
  (e.g. the Aether's dungeon doors).
- **Content mods** are drawn the way the game draws them, including their tile entities' looks and multiblock
  previews (only where the structure's blocks are still missing). Tested with Signal Industries, Potato Logistics,
  Quite Better than Adventure, Better with Aether and Useless Numerical.
- **Not shown (yet):** moving things (flag wind, spawner mob spin, item bobbing), entities, smooth lighting at night,
  tinted glass darkening what's behind it, what mods' tile entities hold in their saved data (tank levels, items on
  display, wires between connectors, machines' active look).

### Versions

Each release is built for one BTA version: `0.1.0+8.0.1` is version 0.1.0 for BTA 8.0.1. Below 1.0, a new minor
version (0.2.0, ...) may need a new pack export (its release notes say so); patch versions (0.1.1) only fix bugs.

### More

- General BlueMap usage (settings, web app, markers, reverse proxies): [BlueMap's wiki](https://bluemap.bluecolored.de/wiki/).
  Where BlueMap for BTA differs: [docs/differences-from-bluemap.md](docs/differences-from-bluemap.md).
- For developers: changes to BlueMap's code, removed features and the exported pack's format are documented in the
  [BlueMap fork](https://github.com/bluemap-for-bta/bluemap)'s `docs/` folder.
- Licence: MIT (`LICENSE`). Includes BlueMap (MIT, Copyright (c) Blue and contributors) and third-party libraries;
  their notices are in the jar (`LICENSE_BlueMap`, `THIRD_PARTY_NOTICES`, `licenses/`) and in this repository
  (`THIRD_PARTY_NOTICES`, `licenses/`).

## Building from source

You need JDK 21 to run Gradle and JDK 17 for the build itself; Gradle downloads Node.js for the web app. The mod
builds the BlueMap fork from the folders next to it, so clone these side by side:

```sh
git clone https://github.com/bluemap-for-bta/bluemap-bta
git clone -b bta --recurse-submodules https://github.com/bluemap-for-bta/bluemap
git clone -b bta https://github.com/bluemap-for-bta/bluenbt
cd bluemap-bta
./gradlew build
```

Both jars are in `build/libs/`. (`bluemap` includes the BlueMapAPI fork, `bluemap-api`, as a submodule.)

GitHub Actions does the same on every push and pull request (`.github/workflows/build.yml`) and keeps both jars as a
download on the run's page. Pushing a tag `v<version>` also creates a draft release with both jars attached.
