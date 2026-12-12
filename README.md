# BlueMap for BTA

![BlueMap for BTA](docs/banner.png)

A live 3D web map for [Better than Adventure!](https://www.betterthanadventure.net/) servers, built on
[BlueMap](https://github.com/BlueMap-Minecraft/BlueMap) 5.31. The server renders its worlds and serves the map in a
browser; players join with their normal client, no mod needed.

![The web map: a freshly generated BTA world, with a player's marker on the beach](docs/screenshot-map.png)

Unofficial: not affiliated with or endorsed by the BlueMap or Better than Adventure projects. Please don't report
issues with this mod to them; use this repository's [issues](https://github.com/bluemap-for-bta/bluemap-bta/issues).

**AI disclosure:** this mod and its BlueMap fork are developed with assistance from Claude, an AI model by Anthropic.

## For players

Nothing to install: your server's admin gives you a link (something like `http://<server address>:8100`), and you
open it in your browser. You can fly over the world, switch between the overworld, the nether and the Drift, and see
who's online and where. To hide players from the map, the admin can turn player markers off, or hide players who
are sneaking or in the dark (`config/bluemap-bta/plugin.conf`); players can't hide themselves.

The rest of this page is for server admins.

## How it works

BlueMap for BTA draws every block exactly the way your game does: BTA's own models, textures, connections and colours,
and those of **every content mod on your server**. Nobody has to write map support for a mod. To make that possible,
the blocks are exported once from a real BTA client that has the server's mods installed. That's why there are two
jars:

- `bluemap-bta-server-<version>.jar`: the **server mod**. Renders the map and runs the web server.
- `bluemap-bta-exporter-<version>.jar`: a small **client mod** for whoever sets up the map. Started once, it saves
  the blocks as a resource pack (a zip file) for the server. Players don't need it.

So setting up takes one extra step compared to other map mods: **export the pack once from your own game and copy
it to the server.** Until then the map already works, but shows blocks as flat placeholder colours, and both the map
page and the server console show what to do.

The export needs a normal BTA client with a window: it draws the blocks the way the game does, so it can't run on a
headless machine. BlueMap for BTA is for multiplayer servers only; singleplayer worlds aren't supported.

## What you need

- A Better than Adventure! **8.0.1** server running the BTA Fabric loader (Babric) 0.18.4-bta.11 or newer, with
  Java 17 or newer. Babric is what lets BTA load mods; if your server already runs mods, you have it. To set it up,
  see [Turnip Labs' BTA Fabric instance](https://github.com/Turnip-Labs/bta-fabric-instance-repo).
- A BTA 8.0.1 client with the same loader that you can install mods into (e.g. an instance in MultiMC or Prism
  Launcher). It only has to start up once; you won't need to join the server during BlueMap's rendering step.
- Some spare memory on the server: BlueMap for BTA needs about 0.5 GB on top of what the server already uses
  (measured with six content mods and five maps). Give the server at least 1 GB more than before, e.g. `-Xmx3G`
  instead of `-Xmx2G` in its start command or script (on a rented server: the panel's memory setting).
- A port for the map's web page (8100 by default) that players can reach. On a rented server, see
  [Hosted servers](#hosted-servers).

Download both jars from the [releases page](https://github.com/bluemap-for-bta/bluemap-bta/releases), and
[Halplibe 6.2.0](https://github.com/Turnip-Labs/bta-halplibe), a library both jars need.

### Before you start: the same content mods on both sides

A content mod is one that adds or changes blocks or items, e.g. Signal Industries or Potato Logistics. Install your
content mods first, so that the server and the client both start and work with them: **every content mod goes into
both `mods/` folders, in the same versions.** The map can only draw the blocks the client knows.

Other client mods can stay (minimaps, HUD and the like), and server-only mods that add no blocks don't matter.
Texture packs and a few video settings in the client change how blocks look on the map too: see
[Keeping the pack up to date](#keeping-the-pack-up-to-date).

## Setting up

The client comes first: it makes the pack, then the server gets the pack and the mod together.

**Quick version:** exporter jar + Halplibe into the client, start it, wait on the title screen until
`BlueMap: map resources ready` → copy `bluemap-bta/packs/bluemap-bta-resources-<hash>.zip` from the client's game
folder into a `bluemap-bta/packs/` folder in the server's main folder → server jar + Halplibe into the server's `mods/`, start it
→ map at port 8100. Coming from BlueMap on other platforms? See
[what's different](docs/differences-from-bluemap.md) (settings, removed features such as SQL storage and addons).
The steps in detail:

### 1. Export the pack from your client

Put `bluemap-bta-exporter-<version>.jar` and Halplibe into the client's `mods/` folder (skip Halplibe if a content
mod already brought it). Start the client and **wait on the title screen**. A status line in the top-right corner
shows `BlueMap: preparing map resources... 42%`. It takes about a minute, a few minutes with large content mods. You
can keep playing meanwhile, but it's faster on the title screen.

![The title screen with the status line in the top-right corner](docs/screenshot-title-exporting.png)

**You'll see:** `BlueMap: map resources ready` when it's done. The pack is saved in the client's game folder (the
one that contains its `mods/` folder) as `bluemap-bta/packs/bluemap-bta-resources-<hash>.zip`. In MultiMC or Prism
Launcher, right-click the instance and choose **Folder** to find it.

### 2. Copy the pack to the server

In the server's main folder (your ".minecraft" folder, the one with `mods/`), make a folder `bluemap-bta/` with a
folder `packs/` in it, and copy `bluemap-bta-resources-<hash>.zip` into `bluemap-bta/packs/`. Copy the zip as it is;
don't unpack it. On a rented server, use the host's file manager or SFTP. When you're done, the server's main folder
has `mods/` and, next to it, `bluemap-bta/packs/bluemap-bta-resources-<hash>.zip`.

### 3. Install the server mod

Put `bluemap-bta-server-<version>.jar` and Halplibe into the server's `mods/` folder (again, skip Halplibe if it's already
there) and start the server.

**You'll see:** the console logs `Using the BTA resource pack bluemap-bta-resources-<hash>.zip`. The map is at
`http://<your server's address>:8100` and fills in while it renders, areas near players first. If the server runs
on the computer you're at, `http://localhost:8100` opens it right away. A first render of a large world can take a
while; players can play meanwhile.

**That's it.** The exporter can stay installed or be removed. On later starts it only checks whether anything that
affects the blocks changed, and exports again only if so.

**Started the server before it had the pack?** That's fine too: the map works, but draws blocks as flat
placeholder colours, and the map page and the console say what to do. Copy the pack into the server's `bluemap-bta/packs/`
folder (the server has made it by now) and run **`/bluemap reload`** (type it in the server console, or in chat
as an operator). The map is then redrawn with the real blocks: areas near players first, the rest over the next minutes
to hours depending on the size of the world. Until it's done, the map page shows a notice and `/bluemap` shows the
progress.

## Hosted servers

Most of the setup is the same on a rented server with a web panel. Two things differ:

- **Uploading the pack** (step 2): use the panel's file manager or SFTP. The `bluemap-bta/` folder goes in the
  server's main folder, next to `mods/`.
- **The map's port:** the map is served on its own port (8100 by default), not on the game port. Many hosts only
  open the game port. Ask your host for an extra port (often called an "allocation" or "additional port"), then set
  it as `port` in `config/bluemap-bta/webserver.conf` and restart. The map is then at
  `http://<your server's address>:<that port>`. To serve the map from your own website or domain instead, see
  BlueMap's wiki on [reverse proxies](https://bluemap.bluecolored.de/wiki/webserver/ReverseProxy.html).

## Keeping the pack up to date

You don't need this section for the first setup; come back when you change mods, texture packs or video settings.

After adding or updating content mods on the server, do the same in the client, start it to export a new pack, copy
the pack over and run `/bluemap reload`. When the server loads a pack,
it warns about:

- server blocks the pack doesn't cover (`... block(s) of this server aren't in ...`): those stay placeholders until
  you export again from a client with the server's mods;
- mods whose versions differ between the pack and the server: their blocks may look different on the map.

The pack shows the blocks the way that client draws them, so these client choices are part of it: Connected Glass,
Biome Water, Tree Shadows, Text Outline Quality, 3D items, the font, texture packs and installed mods. Change any of
them and the next start exports again. If the blocks come out different, that's a new pack with a new name: copy it
over, and the server redraws its maps. Otherwise the pack keeps its name, and there's nothing to do. Leaves are
always drawn Fancy, whatever the Leaves Quality setting.

Older packs are kept on both sides, and the log says which ones can be deleted. With several packs in its folder,
the server uses the one that fits its worlds best.

Updating BlueMap for BTA itself: install the new version of both jars. If a release needs a new export, its notes
say so.

The pack contains textures from BTA and your content mods. Use it for your own server and don't share it publicly;
anyone who needs one can make it from their own game.

## Troubleshooting

**The map shows placeholder colours.**
Check the console after starting the server (or after `/bluemap reload`). Without the line `Using the BTA resource pack ...`, the server didn't find the
zip: it must be in the server's `bluemap-bta/packs/` folder (not in `bluemap-bta/` itself, `mods/` or `config/`), still zipped, and its name must
start with `bluemap-bta-resources-`. With the line, the map is redrawing: areas near players come first, the rest
follows (watch the progress with `/bluemap`; the console says when the redraw is finished).

**Some blocks stay placeholders.**
Those blocks come from a mod the exporting client didn't have, or had in another version. The server's warning after
loading the pack lists them. Install that mod in the client in the server's version, start the client to export again,
copy the new zip over and run `/bluemap reload`.

**The status line never appears in the client.**
Check that `bluemap-bta-exporter-<version>.jar` and Halplibe are in the client's `mods/` folder and that the client
is BTA 8.0.1. If it says `BlueMap: preparing map resources failed (see the log)`, the client's log
(`logs/latest.log` in its game folder) has the reason; please include it when you open an issue.

**The map page doesn't load.**
Check that the web server started (the console says `WebServer bound to all network interfaces on port 8100`, or
your port), that you use the right port
(`config/bluemap-bta/webserver.conf`), and that the port is open: on a rented server, see
[Hosted servers](#hosted-servers); on your own machine, allow it in the firewall and forward it in your router for
players outside your network.

**Changes take a while to show on the map.** The map sees a change once the server saves it. BTA saves at most
`maxChunksSavedPerAutosave` chunks per autosave (in `server.properties`); changes near players go first, but on a busy
server the rest can wait. Raising it gets changes onto the map sooner, at the cost of more disk writes per autosave.
To see where the time goes, set `live-update-stats: true` in `config/bluemap-bta/core.conf`: the log then gets a
summary every 10 minutes in which something changed.

**Something else.**
Open an [issue](https://github.com/bluemap-for-bta/bluemap-bta/issues) with the server's log
(`logs/latest.log`), and the client's log if the export is involved.

## Files on the server

| Where | What |
|---|---|
| `config/bluemap-bta/core.conf` | Render threads, update timing, data folder |
| `config/bluemap-bta/plugin.conf` | Player markers (which players are shown, how often positions update), pausing while nobody is online |
| `config/bluemap-bta/webserver.conf` | Port (default 8100), web server on/off |
| `config/bluemap-bta/webapp.conf` | Web app defaults (view distances, zoom) |
| `config/bluemap-bta/maps/*.conf` | One file per map: world, dimension, name, colours, cave removal, light |
| `config/bluemap-bta/bta-registry.json` | Written on every start: BTA's blocks, biomes and dimensions for the renderer |
| `bluemap-bta/packs/` | The resource pack(s) exported by the client |
| `bluemap-bta/` | Rendered tiles, the web app, generated files |

Map files are created for the overworld, the nether and the Drift, and for any dimension added later (e.g. by a
content mod) when the server next starts. The map page lists a dimension's map once a player has been there (reload
the page to see it); `list-maps` in `plugin.conf` can list them by explored chunks instead, or always. To not get a map for a dimension, delete its file and list the dimension in
`skip-new-dimensions` in `core.conf`. A world folder no map uses yet (e.g. after changing the server's
`level-name`) also gets maps, with a warning in the log that names the new files; delete them if you don't want them. Caves below sea level are hidden on the overworld map, the nether map hides the
roof; see the comments in each file.

## Commands

`/bluemap` commands are for operators (and the console):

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

## What the map shows

Blocks with their real models, textures, connections, biome and season colours (the map follows the world's season)
and corner shading; signs with their text and pictures, flags, statues with poses, armour and held items, jars,
lanterns, spawners with their mob, gold meshes with their item. Players appear live with their nickname colour and
skin. Map changes show up a few seconds after the server saves them. Worlds of a retro type show blocks that look
different there (e.g. the Aether's dungeon doors) with their retro look.

Content mods' blocks are drawn the way the game draws them, including their tile entities' looks and multiblock
previews (only where the structure's blocks are still missing). Tested with Signal Industries, Potato Logistics,
Quite Better than Adventure, Better with Aether and Useless Numerical.

Not shown (yet): moving things (flag wind, spawner mob spin, item bobbing), entities, smooth lighting at night, tinted
glass darkening what's behind it, what mods' tile entities hold in their saved data (tank levels, items on display,
wires between connectors, machines' active look), and singleplayer worlds.

## Versions

Each release is built for one BTA version: `0.1.0+8.0.1` is version 0.1.0 for BTA 8.0.1. Versions stay below 1.0 for
now: a new minor version (0.2.0, 0.3.0, ...) may need a new pack export (its release notes say so), and patch
versions (0.1.1) only fix bugs.

## More

- General BlueMap usage (settings, web app, markers, reverse proxies) is on [BlueMap's wiki](https://bluemap.bluecolored.de/wiki/).
  Where BlueMap for BTA differs, see [docs/differences-from-bluemap.md](docs/differences-from-bluemap.md).
- For developers: changes to BlueMap's code, removed features and the exported pack's format are documented in the
  [BlueMap fork](https://github.com/bluemap-for-bta/bluemap)'s `docs/` folder.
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
