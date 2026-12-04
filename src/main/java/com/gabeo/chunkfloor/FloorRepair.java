package com.gabeo.chunkfloor;

import java.util.Optional;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.feature.Feature;

/**
 * Server-side repair (singleplayer, LAN host, or a server with the mod): rebuilds the missing bottom of a
 * chunk with the world's own generator, so caves, water and lava pockets match the world, then places
 * vanilla ore features. Only air blocks at or below {@link FloorConfig#repairMaxY} are ever changed.
 */
public final class FloorRepair {

    /** Returns the number of blocks placed (ores not counted). */
    public static int repair(ServerLevel level, ChunkAccess chunk) {
        FloorDetector.Result r = FloorDetector.check(chunk, level.dimension());
        FloorPlan plan = FloorPlan.mask(chunk, level.dimension(), r);
        if (plan == null) return 0;

        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        long seed = level.getSeed();
        plan.generate((x, z) -> generator.getBaseColumn(x, z, level, randomState), seed);

        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        int placed = 0;
        int baseX = plan.chunkX * 16, baseZ = plan.chunkZ * 16;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int y = plan.minY; y < plan.top; y++) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    BlockState st = plan.masked(lx, y, lz) ? plan.get(lx, y, lz) : null;
                    if (st == null) continue;
                    pos.set(baseX + lx, y, baseZ + lz);
                    if (!level.getBlockState(pos).isAir()) continue; // never overwrite anything
                    if (level.setBlock(pos.immutable(), st, flags)) placed++;
                }
            }
        }

        RandomSource rnd = plan.chunkRandom(seed, 0x0BE5L);
        var features = level.registryAccess().lookupOrThrow(Registries.FEATURE);
        for (FloorPlan.Ore ore : plan.ores) {
            try {
                Optional<Holder.Reference<Feature>> f = features.get(
                        ResourceKey.create(Registries.FEATURE, Identifier.parse(ore.feature())));
                f.ifPresent(h -> h.value().place(level, generator, rnd, new BlockPos(ore.x(), ore.y(), ore.z())));
            } catch (Exception e) {
                ChunkFloorMod.LOG.debug("Could not place {} at {} {} {}", ore.feature(), ore.x(), ore.y(), ore.z(), e);
            }
        }
        return placed;
    }

    private FloorRepair() {}
}
