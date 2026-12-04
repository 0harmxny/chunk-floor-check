package com.gabeo.chunkfloor;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

import net.minecraft.resources.ResourceKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * What to put back into one broken chunk.
 *
 * Step 1, {@link #mask}: on the game thread, mark which AIR blocks may be filled: missing sections from the
 * floor up, columns that are air all the way down, and an air floor. Never anything above
 * {@link FloorConfig#repairMaxY}, never a block that isn't air.
 *
 * Step 2, {@link #generate}: on any thread, ask a terrain generator what belongs in those blocks (stone,
 * deepslate, caves, water/lava pockets), add the bedrock floor and deepslate layer, then pick ore spots.
 */
public final class FloorPlan {

    /** Gives the world generator's base terrain for one x/z column. */
    @FunctionalInterface
    public interface ColumnSource {
        NoiseColumn column(int x, int z);
    }

    /** One ore feature to place, at block coordinates. */
    public record Ore(String feature, int x, int y, int z) {}

    public final int chunkX, chunkZ, minY, top; // top is exclusive
    public final ResourceKey<Level> dim;
    private final BitSet mask;
    private final BlockState[] cells;
    public final List<Ore> ores = new ArrayList<>();
    private int filled;

    private FloorPlan(int chunkX, int chunkZ, int minY, int top, ResourceKey<Level> dim) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.minY = minY;
        this.top = top;
        this.dim = dim;
        int n = 256 * (top - minY);
        this.mask = new BitSet(n);
        this.cells = new BlockState[n];
    }

    private int idx(int lx, int y, int lz) {
        return ((y - minY) * 16 + lz) * 16 + lx;
    }

    public int height() {
        return top - minY;
    }

    public boolean masked(int lx, int y, int lz) {
        return y >= minY && y < top && mask.get(idx(lx, y, lz));
    }

    /** The block to place, or null to leave the spot as air (a cave). */
    public BlockState get(int lx, int y, int lz) {
        return cells[idx(lx, y, lz)];
    }

    public int maskedCount() {
        return mask.cardinality();
    }

    public int filledCount() {
        return filled;
    }

    /** Step 1. Returns null when there is nothing to fill. Must run where the chunk can be read safely. */
    public static FloorPlan mask(ChunkAccess chunk, ResourceKey<Level> dim, FloorDetector.Result r) {
        if (r == null || !r.bad()) return null;
        int minY = chunk.getMinY();
        int ceiling = Math.min(FloorConfig.checkBelowY, minY + chunk.getHeight());
        int top = Math.min(ceiling, FloorConfig.repairMaxY + 1);
        if (top <= minY) return null;

        FloorPlan p = new FloorPlan(chunk.getPos().x(), chunk.getPos().z(), minY, top, dim);
        LevelChunkSection[] sections = chunk.getSections();
        boolean bedrockFloor = FloorDetector.expectsBedrock(dim);

        for (int lx = 0; lx < 16; lx++) {
            for (int lz = 0; lz < 16; lz++) {
                boolean columnVoid = true;
                for (int y = minY; y < ceiling && columnVoid; y++) {
                    int si = (y - minY) >> 4;
                    LevelChunkSection s = si < sections.length ? sections[si] : null;
                    if (s == null || s.hasOnlyAir()) {
                        y = minY + si * 16 + 15;
                        continue;
                    }
                    if (!s.getBlockState(lx, (y - minY) & 15, lz).isAir()) columnVoid = false;
                }
                for (int y = minY; y < top; y++) {
                    int si = (y - minY) >> 4;
                    boolean want = columnVoid
                            || (si < 31 && ((r.voidSectionMask() >> si) & 1) != 0)
                            || (y == minY && bedrockFloor);
                    if (!want) continue;
                    LevelChunkSection s = si < sections.length ? sections[si] : null;
                    boolean air = s == null || s.hasOnlyAir() || s.getBlockState(lx, (y - minY) & 15, lz).isAir();
                    if (air) p.mask.set(p.idx(lx, y, lz));
                }
            }
        }
        return p.mask.isEmpty() ? null : p;
    }

    /**
     * Step 2. {@code source} may be null (unknown generator): then solid stone/deepslate is used, like before.
     * Safe to call off the game thread: it only touches this plan and the generator.
     */
    public void generate(ColumnSource source, long seed) {
        boolean overworld = Level.OVERWORLD.equals(dim);
        boolean nether = Level.NETHER.equals(dim);
        boolean bedrockFloor = FloorDetector.expectsBedrock(dim);
        int baseX = chunkX * 16, baseZ = chunkZ * 16;
        filled = 0;
        for (int lx = 0; lx < 16; lx++) {
            for (int lz = 0; lz < 16; lz++) {
                boolean any = false;
                for (int y = minY; y < top && !any; y++) any = mask.get(idx(lx, y, lz));
                if (!any) continue;
                int wx = baseX + lx, wz = baseZ + lz;
                NoiseColumn col = source == null ? null : source.column(wx, wz);
                for (int y = minY; y < top; y++) {
                    int i = idx(lx, y, lz);
                    if (!mask.get(i)) continue;
                    BlockState gen;
                    if (col != null) gen = col.getBlock(y);
                    else gen = nether ? Blocks.NETHERRACK.defaultBlockState() : Blocks.STONE.defaultBlockState();
                    gen = postProcess(gen, wx, y, wz, minY, seed, overworld, bedrockFloor);
                    if (!gen.isAir()) {
                        cells[i] = gen;
                        filled++;
                    }
                }
            }
        }
        ores.clear();
        if (overworld) OreTable.plan(this, seed);
    }

    /** The parts of vanilla surface rules that matter down here: the bedrock floor and the deepslate layer. */
    static BlockState postProcess(BlockState gen, int x, int y, int z, int minY, long seed,
                                  boolean overworld, boolean bedrockFloor) {
        if (bedrockFloor && y < minY + 5) {
            double chance = (double) (minY + 5 - y) / 5.0;
            if (y == minY || rand(seed, x, y, z, 0x5BEDL) < chance) return Blocks.BEDROCK.defaultBlockState();
        }
        if (overworld && gen.is(Blocks.STONE) && y < 8) {
            double chance = y < 0 ? 1.0 : (8.0 - y) / 8.0;
            if (rand(seed, x, y, z, 0xDEE95L) < chance) return Blocks.DEEPSLATE.defaultBlockState();
        }
        return gen;
    }

    static double rand(long seed, int x, int y, int z, long salt) {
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

    /** A random source that is the same every time for this chunk and world seed. */
    public RandomSource chunkRandom(long seed, long salt) {
        return RandomSource.create(seed ^ (chunkX * 341873128712L + chunkZ * 132897987541L) ^ salt);
    }
}
