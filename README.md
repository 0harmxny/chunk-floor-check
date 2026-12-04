# Chunk Floor Check

A Fabric mod for **Minecraft 26.3** that finds chunks with missing or void terrain at the bottom of the world (from Y -64 up to Y 11) and fills them back in. Repairs never place blocks above **Y 6**.

**Requires:** Fabric Loader 0.20+ and Fabric API. Put the jar from [Releases](../../releases) in your `mods` folder.

## Commands

**Anyone can use these:**

| Command | What it does |
| --- | --- |
| `/floorcheck` | Shows status and the command list |
| `/floorcheck here` | Checks the chunk you're standing in |
| `/floorcheck scan` | Checks all loaded chunks |
| `/floorcheck list` | Lists bad chunks, nearest first |
| `/floorcheck alerts false` | Turns off chat alerts |
| `/floorcheck clear` | Clears the bad-chunk list |

**Needs OP** (works on any server, even without the mod on the server):

| Command | What it does |
| --- | --- |
| `/floorcheck fix here` | Fixes the chunk you're in |
| `/floorcheck fix 5` | Fixes bad chunks within 5 chunks of you |
| `/floorcheck fix` | Fixes every bad chunk loaded around you |
| `/floorcheck fix stop` | Stops a running fix |

**World host only** (needs cheats or OP):

| Command | What it does |
| --- | --- |
| `/floorfix scanall` | Checks every saved chunk in the world |
| `/floorfix repair` | Rebuilds bad chunks with real terrain |
| `/floorfix stop` | Stops a scan or repair |

## What counts as a bad chunk

Below Y 12, a chunk is flagged when a whole 16-block-tall section is empty, 16 or more columns are pure air down to the floor, or more than half the bedrock floor is missing. The End is skipped.

## How repairs work

- `/floorcheck fix` sends ordinary `/fill ... replace minecraft:air` commands, so existing blocks are never overwritten. It places bedrock on the floor, deepslate below Y 0 and stone up to Y 6 (netherrack in the Nether). It does not recreate caves or ores.
- `/floorfix repair` runs on the computer hosting the world and rebuilds the missing area with the world's own terrain generator, including caves and underground water.

Back up your world before large repairs.

## Settings

`config/chunkfloorcheck.properties`: `checkBelowY` (default 12), `repairMaxY` (default 6), plus alert and speed options.

## Building

Minecraft 26.x ships unobfuscated, so the mod compiles with plain `javac` (JDK 21 or newer) against the Minecraft 26.3 client jar, its libraries, Fabric Loader 0.20.1 and the Fabric API 0.166.2+26.3 module jars. Package the classes with `src/main/resources/fabric.mod.json` at the jar root.
