package com.gabeo.chunkfloor;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Turns a {@link FloorPlan} into vanilla commands for players with OP on a server that doesn't run this mod.
 * Every /fill uses {@code replace minecraft:air}, so blocks that already exist are never replaced.
 *
 * To keep the command count low, layers that are missing completely are done in four steps:
 * 1. cave spaces are reserved with structure_void, 2. one big /fill puts the main block (deepslate below
 * Y 0, stone above) into all remaining air, 3. water, lava and other blocks replace the main block at
 * their spots (only spots that were air a moment ago), 4. the structure_void turns back into air,
 * which opens the caves.
 * Partly missing layers are filled box by box. Ores are /place feature commands at the end.
 */
public final class FillCommands {

    private static final BlockState VOID = Blocks.STRUCTURE_VOID.defaultBlockState();

    public static List<String> build(FloorPlan p) {
        List<String> out = new ArrayList<>();
        int baseX = p.chunkX * 16, baseZ = p.chunkZ * 16;

        // Layers (from the floor up) where every block is to be filled.
        int fullTop = p.minY - 1;
        for (int y = p.minY; y < p.top; y++) {
            boolean full = true;
            for (int i = 0; i < 256 && full; i++) full = p.masked(i & 15, y, i >> 4);
            if (!full) break;
            fullTop = y;
        }

        BitSet done = new BitSet(256 * p.height());
        if (fullTop >= p.minY) {
            // Split the full layers into bands that share one main block (e.g. deepslate below 0, stone above).
            int y = p.minY;
            while (y <= fullTop) {
                BlockState main = mainBlock(p, y);
                int y2 = y;
                while (y2 + 1 <= fullTop && mainBlock(p, y2 + 1).equals(main)) y2++;
                final int bandLo = y, bandHi = y2;
                // 1. reserve cave air
                boxes(p, done, out, baseX, baseZ, bandLo, bandHi, (x, yy, z) -> p.get(x, yy, z) == null ? VOID : null);
                done.clear(idx(p, 0, bandLo, 0), idx(p, 0, bandHi + 1, 0));
                // 2. the main block into all remaining air
                out.add(fill(baseX, bandLo, baseZ, baseX + 15, bandHi, baseZ + 15, main));
                // 3. swap in everything that isn't the main block (water, lava, ...); bedrock above the floor stays main
                int before = out.size();
                boxes(p, done, out, baseX, baseZ, bandLo, bandHi, (x, yy, z) -> {
                    BlockState s = p.get(x, yy, z);
                    if (s == null || s.equals(main) || (s.is(Blocks.BEDROCK) && yy > p.minY)) return null;
                    return s;
                });
                String mainId = BlockStateParser.serialize(main);
                for (int k = before; k < out.size(); k++) {
                    out.set(k, out.get(k).replace(" replace minecraft:air", " replace " + mainId));
                }
                // 4. open the caves again
                if (hasAir(p, bandLo, bandHi)) {
                    out.add("fill " + baseX + " " + bandLo + " " + baseZ + " " + (baseX + 15) + " " + bandHi + " " + (baseZ + 15)
                            + " minecraft:air replace minecraft:structure_void");
                }
                for (int yy = bandLo; yy <= bandHi; yy++)
                    for (int i = 0; i < 256; i++) done.set(idx(p, i & 15, yy, i >> 4));
                y = y2 + 1;
            }
        }
        // Partly missing layers: plain boxes of each block.
        boxes(p, done, out, baseX, baseZ, Math.max(p.minY, fullTop + 1), p.top - 1,
                (x, yy, z) -> p.masked(x, yy, z) ? p.get(x, yy, z) : null);

        for (FloorPlan.Ore o : p.ores) {
            out.add("place feature " + o.feature() + " " + o.x() + " " + o.y() + " " + o.z());
        }
        return out;
    }

    @FunctionalInterface
    private interface CellFn {
        BlockState at(int x, int y, int z);
    }

    /** The most common block in a layer (bedrock above the very bottom doesn't count). */
    private static BlockState mainBlock(FloorPlan p, int y) {
        Map<BlockState, Integer> n = new HashMap<>();
        for (int i = 0; i < 256; i++) {
            BlockState s = p.get(i & 15, y, i >> 4);
            if (s == null || (s.is(Blocks.BEDROCK) && y > p.minY)) continue;
            n.merge(s, 1, Integer::sum);
        }
        BlockState best = null;
        int bestN = -1;
        for (Map.Entry<BlockState, Integer> e : n.entrySet()) {
            if (e.getValue() > bestN) {
                best = e.getKey();
                bestN = e.getValue();
            }
        }
        if (best != null) return best;
        return y < 0 ? Blocks.DEEPSLATE.defaultBlockState() : Blocks.STONE.defaultBlockState();
    }

    private static boolean hasAir(FloorPlan p, int lo, int hi) {
        for (int y = lo; y <= hi; y++)
            for (int i = 0; i < 256; i++) if (p.get(i & 15, y, i >> 4) == null) return true;
        return false;
    }

    /** Greedy merge of equal cells into boxes, one /fill per box. */
    private static void boxes(FloorPlan p, BitSet done, List<String> out, int baseX, int baseZ, int lo, int hi, CellFn f) {
        for (int y = lo; y <= hi; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState st = f.at(x, y, z);
                    if (st == null || done.get(idx(p, x, y, z))) continue;
                    int x2 = x;
                    while (x2 + 1 < 16 && same(p, done, f, x2 + 1, y, z, st)) x2++;
                    int z2 = z;
                    while (z2 + 1 < 16 && rowSame(p, done, f, x, x2, y, z2 + 1, st)) z2++;
                    int y2 = y;
                    while (y2 + 1 <= hi && layerSame(p, done, f, x, x2, y2 + 1, z, z2, st)) y2++;
                    for (int yy = y; yy <= y2; yy++)
                        for (int zz = z; zz <= z2; zz++)
                            for (int xx = x; xx <= x2; xx++) done.set(idx(p, xx, yy, zz));
                    out.add(fill(baseX + x, y, baseZ + z, baseX + x2, y2, baseZ + z2, st));
                }
            }
        }
    }

    private static String fill(int x1, int y1, int z1, int x2, int y2, int z2, BlockState st) {
        return "fill " + x1 + " " + y1 + " " + z1 + " " + x2 + " " + y2 + " " + z2 + " "
                + BlockStateParser.serialize(st) + " replace minecraft:air";
    }

    private static int idx(FloorPlan p, int x, int y, int z) {
        return ((y - p.minY) * 16 + z) * 16 + x;
    }

    private static boolean same(FloorPlan p, BitSet done, CellFn f, int x, int y, int z, BlockState st) {
        return !done.get(idx(p, x, y, z)) && st.equals(f.at(x, y, z));
    }

    private static boolean rowSame(FloorPlan p, BitSet done, CellFn f, int x1, int x2, int y, int z, BlockState st) {
        for (int x = x1; x <= x2; x++) if (!same(p, done, f, x, y, z, st)) return false;
        return true;
    }

    private static boolean layerSame(FloorPlan p, BitSet done, CellFn f, int x1, int x2, int y, int z1, int z2, BlockState st) {
        for (int z = z1; z <= z2; z++) if (!rowSame(p, done, f, x1, x2, y, z, st)) return false;
        return true;
    }

    private FillCommands() {}
}
