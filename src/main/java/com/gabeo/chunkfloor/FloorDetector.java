package com.gabeo.chunkfloor;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Looks at the bottom of a chunk (world floor up to {@link FloorConfig#checkBelowY}) and decides whether
 * it looks broken: whole 16x16x16 sections missing/empty, columns that are pure air all the way down,
 * or a missing bedrock floor.
 */
public final class FloorDetector {

    public static final int FLAG_VOID_SECTION = 1;
    public static final int FLAG_VOID_COLUMNS = 2;
    public static final int FLAG_NO_BEDROCK = 4;

    /** Result of checking one chunk. */
    public record Result(int chunkX, int chunkZ, int flags, int voidSections, int voidColumns,
                         int missingBedrock, int voidSectionMask, long checkedAt) {
        public boolean bad() {
            return flags != 0;
        }

        public String describe() {
            StringBuilder sb = new StringBuilder();
            if ((flags & FLAG_VOID_SECTION) != 0) sb.append(voidSections).append(" empty section(s)");
            if ((flags & FLAG_VOID_COLUMNS) != 0) {
                if (!sb.isEmpty()) sb.append(", ");
                sb.append(voidColumns).append("/256 void columns");
            }
            if ((flags & FLAG_NO_BEDROCK) != 0) {
                if (!sb.isEmpty()) sb.append(", ");
                sb.append(missingBedrock).append("/256 missing bedrock");
            }
            return sb.isEmpty() ? "ok" : sb.toString();
        }
    }

    /** Whether this dimension is one we know has a solid floor (the End is skipped: it is supposed to be void). */
    public static boolean shouldCheck(ResourceKey<Level> dim) {
        return !Level.END.equals(dim);
    }

    /** Whether the floor of this dimension is expected to be bedrock. */
    public static boolean expectsBedrock(ResourceKey<Level> dim) {
        return Level.OVERWORLD.equals(dim) || Level.NETHER.equals(dim);
    }

    /**
     * Checks a chunk. Returns null if the chunk should not be judged (End, or the chunk is completely empty,
     * e.g. a void/skyblock world or a chunk that hasn't received data yet).
     */
    public static Result check(ChunkAccess chunk, ResourceKey<Level> dim) {
        if (!shouldCheck(dim)) return null;

        LevelChunkSection[] sections = chunk.getSections();
        int minY = chunk.getMinY();
        int ceiling = Math.min(FloorConfig.checkBelowY, minY + chunk.getHeight());
        if (ceiling <= minY) return null;

        // Skip chunks with no blocks at all (void worlds / not yet filled).
        boolean anyBlocks = false;
        for (LevelChunkSection s : sections) {
            if (s != null && !s.hasOnlyAir()) {
                anyBlocks = true;
                break;
            }
        }
        if (!anyBlocks) return null;

        int voidSections = 0;
        int voidSectionMask = 0;
        // Empty sections counted only when they start at the world floor and run upward without a gap.
        // A fully-air section higher up with a solid floor below it is a natural cave, not missing terrain.
        for (int i = 0; i < sections.length && i < 31; i++) {
            int bottom = minY + i * 16;
            if (bottom + 16 > ceiling) break;
            LevelChunkSection s = sections[i];
            if (s == null || s.hasOnlyAir()) {
                voidSections++;
                voidSectionMask |= 1 << i;
            } else {
                break;
            }
        }

        boolean bedrockFloor = expectsBedrock(dim);
        int voidColumns = 0;
        int missingBedrock = 0;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                boolean allAir = true;
                for (int y = minY; y < ceiling; y++) {
                    int idx = (y - minY) >> 4;
                    LevelChunkSection s = idx < sections.length ? sections[idx] : null;
                    if (s == null || s.hasOnlyAir()) {
                        // skip to the top of this section
                        y = minY + idx * 16 + 15;
                        continue;
                    }
                    BlockState st = s.getBlockState(x, (y - minY) & 15, z);
                    if (!st.isAir()) {
                        allAir = false;
                        break;
                    }
                }
                if (allAir) voidColumns++;

                if (bedrockFloor) {
                    LevelChunkSection s0 = sections.length > 0 ? sections[0] : null;
                    BlockState floor = (s0 == null) ? Blocks.AIR.defaultBlockState() : s0.getBlockState(x, 0, z);
                    if (!floor.is(Blocks.BEDROCK)) missingBedrock++;
                }
            }
        }

        int flags = 0;
        if (voidSections > 0) flags |= FLAG_VOID_SECTION;
        if (voidColumns >= FloorConfig.voidColumnThreshold) flags |= FLAG_VOID_COLUMNS;
        if (bedrockFloor && missingBedrock >= FloorConfig.missingBedrockThreshold) flags |= FLAG_NO_BEDROCK;

        return new Result(chunk.getPos().x(), chunk.getPos().z(), flags, voidSections, voidColumns,
                missingBedrock, voidSectionMask, System.currentTimeMillis());
    }

    private FloorDetector() {}
}
