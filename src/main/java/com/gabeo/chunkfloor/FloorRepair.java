package com.gabeo.chunkfloor;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.RandomState;

/**
 * Regenerates the bottom of a chunk (floor .. checkBelowY-1) from the world's own generator.
 *
 * Only blocks that are actually missing are filled: whole empty sections, columns that are pure air
 * all the way to the floor, and the bedrock floor layer. Anything players built below Y 12 in a section
 * that still has blocks is left alone.
 */
public final class FloorRepair {

    /** Returns the number of blocks placed. */
    public static int repair(ServerLevel level, ChunkAccess chunk) {
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        long seed = level.getSeed();
        boolean overworld = Level.OVERWORLD.equals(level.dimension());
        boolean bedrockFloor = FloorDetector.expectsBedrock(level.dimension());

        int minY = chunk.getMinY();
        int ceiling = Math.min(FloorConfig.checkBelowY, minY + chunk.getHeight());
        if (ceiling <= minY) return 0;
        // never place anything above repairMaxY
        int fillTop = Math.min(ceiling, FloorConfig.repairMaxY + 1);

        LevelChunkSection[] sections = chunk.getSections();
        int nSec = sections.length;
        boolean[] sectionVoid = new boolean[nSec];
        for (int i = 0; i < nSec; i++) {
            int bottom = minY + i * 16;
            if (bottom >= ceiling) break;
            LevelChunkSection s = sections[i];
            sectionVoid[i] = (s == null || s.hasOnlyAir());
        }

        int baseX = chunk.getPos().getMinBlockX();
        int baseZ = chunk.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int placed = 0;
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

        for (int lx = 0; lx < 16; lx++) {
            for (int lz = 0; lz < 16; lz++) {
                int wx = baseX + lx, wz = baseZ + lz;

                boolean columnVoid = true;
                for (int y = minY; y < ceiling; y++) {
                    if (!chunk.getBlockState(pos.set(wx, y, wz)).isAir()) {
                        columnVoid = false;
                        break;
                    }
                }
                boolean anySectionVoid = false;
                for (int i = 0; i < nSec && minY + i * 16 < ceiling; i++) {
                    if (sectionVoid[i]) {
                        anySectionVoid = true;
                        break;
                    }
                }
                BlockState floorNow = chunk.getBlockState(pos.set(wx, minY, wz));
                boolean floorMissing = bedrockFloor && !floorNow.is(Blocks.BEDROCK) && isNaturalOrEmpty(floorNow);

                if (!columnVoid && !anySectionVoid && !floorMissing) continue;

                NoiseColumn col = generator.getBaseColumn(wx, wz, level, randomState);

                for (int y = minY; y < fillTop; y++) {
                    int idx = (y - minY) >> 4;
                    boolean fill = columnVoid || (idx < nSec && sectionVoid[idx]);
                    boolean isFloor = y == minY;
                    if (!fill && !(isFloor && floorMissing)) continue;

                    pos.set(wx, y, wz);
                    BlockState current = chunk.getBlockState(pos);
                    if (!fill && !isNaturalOrEmpty(current)) continue;

                    BlockState gen = col.getBlock(y);
                    gen = postProcess(gen, wx, y, wz, minY, seed, overworld, bedrockFloor);
                    if (gen.isAir() && current.isAir()) continue;
                    if (!current.isAir() && fill && !(isFloor && floorMissing)) continue; // never overwrite existing blocks
                    if (gen.equals(current)) continue;
                    if (level.setBlock(pos.immutable(), gen, flags)) placed++;
                }
            }
        }
        return placed;
    }

    private static boolean isNaturalOrEmpty(BlockState s) {
        return s.isAir() || s.is(Blocks.STONE) || s.is(Blocks.DEEPSLATE) || s.is(Blocks.NETHERRACK)
                || s.is(Blocks.WATER) || s.is(Blocks.LAVA) || s.is(Blocks.TUFF);
    }

    /** Applies the parts of vanilla surface rules that matter below Y 12: bedrock floor and deepslate. */
    private static BlockState postProcess(BlockState gen, int x, int y, int z, int minY, long seed,
                                          boolean overworld, boolean bedrockFloor) {
        if (bedrockFloor && y < minY + 5) {
            // vanilla "bedrock_floor": always at minY, fading out by minY+5
            double chance = (double) (minY + 5 - y) / 5.0;
            if (y == minY || rand(seed, x, y, z, 0x5BEDL) < chance) return Blocks.BEDROCK.defaultBlockState();
        }
        if (overworld && gen.is(Blocks.STONE) && y < 8) {
            // vanilla deepslate gradient: always below 0, fading out by Y 8
            double chance = y < 0 ? 1.0 : (8.0 - y) / 8.0;
            if (rand(seed, x, y, z, 0xDEE95L) < chance) return Blocks.DEEPSLATE.defaultBlockState();
        }
        return gen;
    }

    private static double rand(long seed, int x, int y, int z, long salt) {
        long h = seed ^ salt;
        h ^= x * 0x9E3779B97F4A7C15L;
        h ^= y * 0xC2B2AE3D27D4EB4FL;
        h ^= z * 0x165667B19E3779F9L;
        h ^= (h >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= (h >>> 33);
        return (h >>> 11) * 0x1.0p-53;
    }

    private FloorRepair() {}
}
