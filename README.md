# BlueMap for BTA

![BlueMap for BTA](docs/banner.png)

A live 3D web map for [Better than Adventure!](https://www.betterthanadventure.net/) servers, built on
[BlueMap](https://github.com/BlueMap-Minecraft/BlueMap) 5.29. The server renders its worlds and serves the map in a
browser; players with an unmodded client can join as usual.

Unofficial: not affiliated with or endorsed by the BlueMap or Better than Adventure projects. Please don't report
issues with this mod to them.

**AI disclosure:** this mod and its BlueMap fork are developed with assistance from Claude, an AI model by Anthropic.

## How it works

BlueMap for BTA draws every block exactly the way your game does: BTA's own models, textures, connections and colours,
and those of **every content mod on your server**. Nobody has to write map support for a mod. To make that possible,
the blocks are exported once from a real BTA client that has the server's mods installed. So there are two jars:

- `bluemap-bta-<version>.jar`: the **server mod**. Renders the map and runs the web server.
- `bluemap-bta-exporter-<version>.jar`: a small **client mod** for whoever sets up the map. Started once, it saves the
  blocks as a resource pack for the server. Players don't need it.

Until the server has that pack, the map works but shows blocks as flat placeholder colours, and the map page and the
server console show the steps below.

## What you need

- Better than Adventure! **8.0.1**. Each release of this mod is built for one BTA version (e.g. `0.1.0+8.0.1`).
  Versions stay below 1.0 for now: each minor version (0.2.0, 0.3.0, ...) may change things that need a new
  resource pack export, and patch versions (0.1.1) only fix bugs. The part after `+` is the BTA version.
- Fabric Loader for BTA (Babric) 0.18.4-bta.11 or newer, Halplibe 6.2.0, Java 17 or newer.
- Memory: BlueMap for BTA needs about 0.5 GB on top of what the server already uses (measured with six content
  mods and five maps). Give the server at least 1 GB more than before, e.g. `-Xmx3G` instead of `-Xmx2G`.
- For the one-time export: a BTA client (Babric) you can install mods into.

## Setting up

1. **Server:** put `bluemap-bta-<version>.jar` and Halplibe into the server's `mods/` folder and start the server.
   The map is at `http://<server>:8100` and fills in with placeholder colours while it renders.
2. **Client:** put `bluemap-bta-exporter-<version>.jar` and Halplibe into a BTA client's `mods/` folder, together
   with the **same content mods the server runs**, in the same versions.
3. **Export:** start that client and wait on the title screen. A status line shows the progress; it takes about a
   minute, a few minutes with large content mods. The pack is saved in the game folder as
   `bluemap-bta/bluemap-bta-resources-<hash>.zip`.
4. **Copy** that zip into the server's `bluemap-bta/` folder (next to `mods/`, created in step 1).
5. Run **`/bluemap reload`** on the server (or restart it). The map redraws itself with the real blocks, areas near
   players first.

That's it. The exporter can stay installed or be removed; it only exports again when something in the client changed.

### Keeping the pack up to date

Make a new pack (steps 2 to 5) after adding or updating content mods on the server. The server logs the pack it
uses, any server blocks the pack doesn't cover (those stay placeholders), and mods whose versions differ between the
pack and the server.

The pack shows the blocks the way that client draws them, so these client choices are part of it: Connected Glass,
Biome Water, Tree Shadows, Text Outline Quality, 3D items, the font, texture packs and installed mods. Change any of
them and the next start exports again; if the blocks come out different, that's a new pack with a new name (the
server redraws its maps once you copy it over), otherwise the pack keeps its name. Older packs are kept, and the log
says which ones can be deleted. With several packs in its folder, the server picks the one that fits its worlds best.

The pack contains textures from BTA and your content mods. Use it for your own server and don't share it publicly;
anyone who needs one can make it from their own game.

## Files on the server

| Where | What |
|---|---|
| `config/bluemap-bta/core.conf` | Render threads, update timing, data folder |
| `config/bluemap-bta/plugin.conf` | Player markers (which players are shown, how often positions update), pausing while nobody is online |
| `config/bluemap-bta/webserver.conf` | Port (default 8100), web server on/off |
| `config/bluemap-bta/webapp.conf` | Web app defaults (view distances, zoom) |
| `config/bluemap-bta/maps/*.conf` | One file per map: world, dimension, name, colours, cave removal, light |
| `config/bluemap-bta/bta-registry.json` | Written on every start: BTA's blocks, biomes and dimensions for the renderer |
| `bluemap-bta/` | Resource packs, rendered tiles, the web app |

Map files are created for the overworld, the nether and the Drift, and for any dimension added later (e.g. by a
content mod) when the server next starts. To not get a map for a dimension, delete its file and list the dimension in
`skip-new-dimensions` in `core.conf`. Caves below sea level are hidden on the overworld
map, the nether map hides the roof; see the comments in each file.

## Commands

`/bluemap` commands are for operators (and the console):

| Command | What it does |
|---|---|
| `/bluemap` | Status: maps, render progress |
| `/bluemap maps` | List the maps |
| `/bluemap reload` | Reload settings and the resource pack |
| `/bluemap update [map] [radius]` | Render changed areas |
| `/bluemap force-update [map] [radius]` | Re-render everything (or around you) |
| `/bluemap freeze <map>`, `unfreeze <map>` | Stop / resume updates of a map |
| `/bluemap purge <map>` | Delete a map's rendered tiles |
| `/bluemap stop`, `start` | Pause / resume all rendering |
| `/bluemap tasks` | Show or cancel running renders |
| `/bluemap version`, `help` | |

## What the map shows

Blocks with their real models, textures, connections, biome and season colours (the map follows the world's season)
and corner shading; signs with their text and pictures, flags, statues with poses, armour and held items, jars,
lanterns, spawners with their mob, gold meshes with their item. Players appear live with their nickname colour and
skin. Map changes show up a few seconds after the server saves them.

Content mods' blocks are drawn the way the game draws them, including their tile entities' looks and multiblock
previews (only where the structure's blocks are still missing). Tested with Signal Industries, Potato Logistics and
Quite Better than Adventure.

Not shown (yet): moving things (flag wind, spawner mob spin, item bobbing), entities, smooth lighting at night, tinted
glass darkening what's behind it, what mods' tile entities hold in their saved data (tank levels, items on display,
wires between connectors, machines' active look), and singleplayer worlds.

## More

- General BlueMap usage (settings, web app, markers, reverse proxies) is on [BlueMap's wiki](https://bluemap.bluecolored.de/wiki/).
  Where BlueMap for BTA differs, see [docs/differences-from-bluemap.md](docs/differences-from-bluemap.md).
- For developers: changes to BlueMap's code, removed features and the exported pack's format are documented in the
  BlueMap fork's `docs/` folder.
- Licence: MIT (`LICENSE`). Includes BlueMap (MIT, Copyright (c) Blue and contributors) and third-party
  libraries; their notices are in the jar (`LICENSE_BlueMap`, `THIRD_PARTY_NOTICES`, `licenses/`) and in this repository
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

GitHub Actions does the same on every push and pull request (`.github/workflows/build.yml`) and keeps both jars
as a download on the run's page. Pushing a tag `v<version>` also creates a draft release with both jars attached.
