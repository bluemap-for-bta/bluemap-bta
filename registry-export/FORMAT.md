# `bta-registry.json` format (version 1)

Written by the `registry-export` module to `config/bluemap-bta/bta-registry.json` each time the server finishes starting, after all dimension worlds have loaded. The file is replaced atomically.

**Why it exists:** BTA saves store blocks as numeric IDs plus metadata, but don't record which ID belongs to which block. Mods can assign IDs per server, so the table has to come from the running game. BlueMap's BTA world loader reads this file.

```jsonc
{
  "format": 1,                       // bumped on incompatible changes
  "game": {
    "version": "8.0.1",              // net.minecraft.core.Global.VERSION
    "saveVersion": 19135,
    "chunkVersion": 3
  },
  "mods": [ { "id": "halplibe", "version": "6.2.0+8.0.1" }, ... ],   // sorted by id; all loaded mods
  "blocks": [                        // sorted by id; every registered block, mods included
    {
      "id": 1,                       // numeric ID as stored in chunk "Blocks" arrays
      "key": "minecraft:block/stone",// BTA NamespaceID; also the block ID used inside BlueMap
      "translationKey": "tile.stone",
      "logic": "net.minecraft.core.block.BlockLogicStone",  // BlockLogic class (hints at model/behaviour type)
      "solid": true,                 // Blocks.solid[id]
      "translucent": false,          // Blocks.translucent[id]
      "lightBlock": 255,             // Blocks.lightBlock[id]: how much light the block blocks
      "lightEmission": 0,            // Blocks.lightEmission[id]: 0-15
      "hasTileEntity": false,        // Blocks.isEntityTile[id]
      "mapColor": {
        "default": "#707070",        // BTA map colour for metadata 0; null = BTA's "none" colour (not drawn on maps)
        "byMeta": { "1": "#e87126" } // optional: only metadata values (1-255) whose colour differs from default
      }
    }
  ],
  "biomes": [
    { "key": "minecraft:overworld.forest", "numericId": 4, "temperature": 0.7, "humidity": 0.8, "color": "#..." }
  ],
  "dimensions": [                    // sorted by id
    {
      "id": 0,                       // folder world/dimensions/<id>
      "languageKey": "overworld",
      "worldScale": 1.0,
      "defaultWorldType": "minecraft:overworld.default",
      "loaded": true,
      "world": {                     // present when the dimension's world is loaded: values for THIS world
        "worldType": "minecraft:overworld.extended",
        "minY": 0, "maxY": 255, "heightBlocks": 256,
        "oceanY": 128, "hasCeiling": false, "hasFloor": true
      }
    }
  ]
}
```

Notes:
- Biome IDs in chunks are **not** global. Each chunk carries its own ID-to-key table (`Registries.Biomes`). The `numericId` here is the live registry's own ID and is for reference only.
- World height comes from the world type and the loaded world (`WorldType.getMinY/getMaxY(world)`), so it can differ between worlds.
