package com.gabeo.chunkfloor;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Vanilla Overworld underground ore placements (counts and height ranges copied from Minecraft 26.3's
 * placed features), used to pick where ore features go inside a repaired area.
 *
 * Each entry names the vanilla feature that does the actual placing, so ore shapes, sizes and the
 * stone/deepslate variants are exactly vanilla. Spots are only kept if the whole ore blob stays at or
 * below {@link FloorConfig#repairMaxY}.
 */
public final class OreTable {

    private record Entry(String feature, int count, int rarity, boolean triangle, int min, int max, int radius) {}

    private static final Entry[] ENTRIES = {
            new Entry("minecraft:ore_coal_buried", 20, 0, true, 0, 192, 2),
            new Entry("minecraft:ore_iron", 10, 0, true, -24, 56, 2),
            new Entry("minecraft:ore_iron_small", 10, 0, false, -64, 72, 1),
            new Entry("minecraft:ore_gold_buried", 4, 0, true, -64, 32, 2),
            new Entry("minecraft:ore_gold_buried", 0, 2, false, -64, -48, 2),
            new Entry("minecraft:ore_redstone", 4, 0, false, -64, 15, 2),
            new Entry("minecraft:ore_redstone", 8, 0, true, -96, -32, 2),
            new Entry("minecraft:ore_diamond_small", 7, 0, true, -144, 16, 1),
            new Entry("minecraft:ore_diamond_medium", 2, 0, false, -64, -4, 2),
            new Entry("minecraft:ore_diamond_large", 0, 9, true, -144, 16, 2),
            new Entry("minecraft:ore_diamond_buried", 4, 0, true, -144, 16, 2),
            new Entry("minecraft:ore_lapis", 2, 0, true, -32, 32, 2),
            new Entry("minecraft:ore_lapis_buried", 4, 0, false, -64, 64, 2),
            new Entry("minecraft:ore_copper_small", 16, 0, true, -16, 112, 2),
            new Entry("minecraft:ore_tuff", 2, 0, false, -64, 0, 4),
            new Entry("minecraft:ore_gravel", 14, 0, false, -64, 320, 3),
            new Entry("minecraft:ore_granite", 2, 0, false, 0, 60, 4),
            new Entry("minecraft:ore_diorite", 2, 0, false, 0, 60, 4),
            new Entry("minecraft:ore_andesite", 2, 0, false, 0, 60, 4),
            new Entry("minecraft:ore_dirt", 7, 0, false, 0, 160, 3),
    };

    /** Fills {@code plan.ores}. The ore spot must be a stone/deepslate block the plan is putting back. */
    static void plan(FloorPlan plan, long seed) {
        RandomSource rnd = plan.chunkRandom(seed, 0x0E5L);
        int baseX = plan.chunkX * 16, baseZ = plan.chunkZ * 16;
        for (Entry e : ENTRIES) {
            int n = e.rarity > 0 ? (rnd.nextInt(e.rarity) == 0 ? 1 : 0) : e.count;
            for (int k = 0; k < n; k++) {
                int lx = rnd.nextInt(16), lz = rnd.nextInt(16);
                int y = e.triangle ? triangle(rnd, e.min, e.max) : between(rnd, e.min, e.max);
                if (y + e.radius > FloorConfig.repairMaxY) continue;
                if (!plan.masked(lx, y, lz)) continue;
                BlockState st = plan.get(lx, y, lz);
                if (st == null || !(st.is(Blocks.STONE) || st.is(Blocks.DEEPSLATE) || st.is(Blocks.TUFF))) continue;
                plan.ores.add(new FloorPlan.Ore(e.feature, baseX + lx, y, baseZ + lz));
            }
        }
    }

    private static int between(RandomSource r, int min, int max) {
        return min + r.nextInt(max - min + 1);
    }

    /** Vanilla trapezoid height with no plateau (a triangle peaking in the middle). */
    private static int triangle(RandomSource r, int min, int max) {
        int d = max - min;
        int e = d / 2;
        int f = d - e;
        return min + between(r, 0, f) + between(r, 0, e);
    }

    private OreTable() {}
}
