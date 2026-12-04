# Chunk Floor Check

A Fabric mod for **Minecraft 26.3** that finds chunks with missing or void terrain at the bottom of the world and rebuilds it with **real caves, water and lava pockets, and vanilla ores**. Repairs never place blocks above **Y 6** and never replace a block that already exists.

**Requires:** Fabric Loader 0.20+ and Fabric API. Put the jar from [Releases](../../releases) in your `mods` folder.

## Commands

**Anyone can use these:**

| Command | What it does |
| --- | --- |
| `/floorcheck` | Shows status and the command list |
| `/floorcheck here` | Checks the chunk you're standing in |
| `/floorcheck scan` | Checks all loaded chunks |
| `/floorcheck scanall` | Checks every chunk saved in the world (when you host it; otherwise loaded chunks) |
| `/floorcheck list` | Lists bad chunks, nearest first |
| `/floorcheck alerts false` | Turns off chat alerts |
| `/floorcheck clear` | Clears the bad-chunk list |

**Repairs** (`fix` and `repair` are the same command). Need OP on a server, or work right away in singleplayer / a world you host:

| Command | What it does |
| --- | --- |
| `/floorcheck repair here` | Repairs the chunk you're in |
| `/floorcheck repair 5` | Repairs bad chunks within 5 chunks of you |
| `/floorcheck repair` | Repairs every recorded bad chunk (loaded ones, on someone else's server) |
| `/floorcheck repair all` | Host only: repairs every bad chunk saved in the world |
| `/floorcheck stop` | Stops a running repair or scan |
| `/floorcheck seed <number>` | Sets the world seed used for repairs on this server |

Server-side equivalents for hosts and server admins: `/floorfix scanall`, `/floorfix repair`, `/floorfix stop`.

## What counts as a bad chunk

Below Y 12, a chunk is flagged when the bottom of the world is gone: empty 16-block sections starting at the bedrock floor, 16 or more columns of pure air down to the floor, or more than half the bedrock floor missing. Large natural caves higher up are not flagged. The End is skipped.

## How repairs work

- **In singleplayer or on a world you host**, the repair runs on the server with the world's own terrain generator, so caves, water and lava line up with the original world. Vanilla ore features are then placed in the rebuilt area.
- **On someone else's server where you have OP**, the mod reads the seed with `/seed`, rebuilds the same vanilla terrain on your computer, and sends it as `/fill ... replace minecraft:air` boxes plus `/place feature` commands for the ores. If it can't read the seed, caves still look natural but won't line up exactly; set it with `/floorcheck seed <number>`.

Ores: diamond, iron, gold, redstone, lapis, copper, coal, plus tuff, gravel, granite, diorite, andesite and dirt blobs, with vanilla counts and heights. Only ores whose whole blob stays at or below Y 6 are placed.

Back up your world before large repairs.

## Settings

`config/chunkfloorcheck.properties`: `checkBelowY` (default 12), `repairMaxY` (default 6), `opCommandsPerTick` (default 10), plus alert and scan-speed options.

## Building

Minecraft 26.x ships unobfuscated, so the mod compiles with plain `javac` (JDK 21 or newer) against the Minecraft 26.3 client jar, its libraries, Fabric Loader 0.20.1 and the Fabric API 0.166.2+26.3 module jars. Package the classes with `src/main/resources/fabric.mod.json` at the jar root.
