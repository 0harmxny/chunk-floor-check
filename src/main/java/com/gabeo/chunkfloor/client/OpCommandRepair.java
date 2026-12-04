package com.gabeo.chunkfloor.client;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;

import com.gabeo.chunkfloor.FloorConfig;
import com.gabeo.chunkfloor.FloorDetector;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Repairs bad chunks on ANY server where the player has OP (permission level 2+), even if the server
 * does not have this mod: it sends ordinary /fill commands that only fill air, so nothing that exists
 * is overwritten.
 *
 * Fill material: bedrock on the floor layer, deepslate below Y 0 and stone from Y 0 up (Overworld),
 * netherrack in the Nether. It does not recreate caves or ores (the client doesn't have the world generator).
 */
final class OpCommandRepair {

    private static final Set<String> FILL_KEYS = Set.of(
            "commands.fill.success", "commands.fill.failed", "commands.fill.toobig");
    private static final Set<String> UNLOADED_KEYS = Set.of("argument.pos.unloaded", "argument.pos.outofworld");
    private static final Set<String> NO_PERMISSION_KEYS = Set.of(
            "command.unknown.command", "commands.help.failed", "command.unknown.argument");

    private static final ArrayDeque<String> COMMANDS = new ArrayDeque<>();
    private static final LongArrayList CHUNKS = new LongArrayList();
    private static boolean running;
    private static int chunkCount, sent, ok, failed, unloaded;
    private static long lastReport, hideUntil;
    private static int recheckDelay = -1;

    static boolean running() {
        return running;
    }

    static boolean hasOp(Minecraft mc) {
        return mc.player != null && Commands.LEVEL_GAMEMASTERS.check(mc.player.permissions());
    }

    /** Builds the command list for the given chunks and starts sending. Returns a message for the player. */
    static Component start(Minecraft mc, ClientLevel level, List<FloorDetector.Result> targets) {
        if (running) return Component.literal("[FloorCheck] A repair is already running. /floorcheck fix stop to cancel.").withStyle(ChatFormatting.RED);
        if (!hasOp(mc)) {
            return Component.literal("[FloorCheck] You need OP (permission level 2) on this server to repair chunks. "
                    + "Ask the host/admin to /op you, then try again.").withStyle(ChatFormatting.RED);
        }
        COMMANDS.clear();
        CHUNKS.clear();
        int skippedNotLoaded = 0;
        for (FloorDetector.Result old : targets) {
            Object raw = level.getChunkSource().getChunk(old.chunkX(), old.chunkZ(), ChunkStatus.FULL, false);
            if (!(raw instanceof LevelChunk chunk) || chunk.isEmpty()) {
                skippedNotLoaded++;
                continue;
            }
            FloorDetector.Result r = FloorDetector.check(chunk, level.dimension());
            if (r == null || !r.bad()) continue;
            int before = COMMANDS.size();
            buildCommands(chunk, level.dimension(), r);
            if (COMMANDS.size() > before) CHUNKS.add(ChunkPos.pack(r.chunkX(), r.chunkZ()));
        }
        chunkCount = CHUNKS.size();
        if (COMMANDS.isEmpty()) {
            return Component.literal("[FloorCheck] Nothing to repair in loaded chunks"
                    + (skippedNotLoaded > 0 ? " (" + skippedNotLoaded + " recorded chunk(s) aren't loaded right now - go near them first)" : "")
                    + ".").withStyle(ChatFormatting.YELLOW);
        }
        sent = ok = failed = unloaded = 0;
        running = true;
        lastReport = System.currentTimeMillis();
        int perTick = FloorConfig.clientOpCommandsPerTick;
        double seconds = COMMANDS.size() / (perTick * 20.0);
        return Component.literal("[FloorCheck] Repairing " + chunkCount + " chunk(s) with " + COMMANDS.size()
                + " /fill commands (~" + Math.max(1, Math.round(seconds)) + "s). Only air is filled. "
                + (skippedNotLoaded > 0 ? skippedNotLoaded + " recorded chunk(s) skipped because they aren't loaded. " : "")
                + "/floorcheck fix stop to cancel.").withStyle(ChatFormatting.AQUA);
    }

    static Component stop() {
        if (!running) return Component.literal("[FloorCheck] No repair running.");
        COMMANDS.clear();
        finish(Minecraft.getInstance(), true);
        return Component.literal("[FloorCheck] Repair stopped.");
    }

    private static void buildCommands(net.minecraft.world.level.chunk.ChunkAccess chunk, net.minecraft.resources.ResourceKey<Level> dim, FloorDetector.Result r) {
        int minY = chunk.getMinY();
        int ceiling = Math.min(FloorConfig.checkBelowY, minY + chunk.getHeight());
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        int x1 = x0 + 15, z1 = z0 + 15;
        LevelChunkSection[] sections = chunk.getSections();

        // 1) bedrock floor (only where the floor is air)
        if (FloorDetector.expectsBedrock(dim) && r.missingBedrock() > 0) {
            COMMANDS.add(fill(x0, minY, z0, x1, minY, z1, "minecraft:bedrock"));
        }

        // 2) whole chunk is void below the ceiling -> one big fill (split at Y 0 for deepslate/stone)
        if (r.voidColumns() >= 256) {
            fillRange(x0, z0, x1, z1, minY + 1, ceiling - 1, dim);
            return;
        }

        // 3) empty 16x16x16 sections
        boolean[] sectionDone = new boolean[sections.length];
        for (int i = 0; i < sections.length; i++) {
            int bottom = minY + i * 16;
            if (bottom + 16 > ceiling) break;
            if ((r.voidSectionMask() & (1 << i)) != 0) {
                fillRange(x0, z0, x1, z1, Math.max(bottom, minY + 1), bottom + 15, dim);
                sectionDone[i] = true;
            }
        }

        // 4) columns that are pure air all the way down (outside the sections already filled)
        if (r.voidColumns() > 0) {
            for (int lx = 0; lx < 16; lx++) {
                for (int lz = 0; lz < 16; lz++) {
                    boolean allAir = true;
                    for (int y = minY; y < ceiling && allAir; y++) {
                        int idx = (y - minY) >> 4;
                        LevelChunkSection s = sections[idx];
                        if (s == null || s.hasOnlyAir()) continue;
                        BlockState st = s.getBlockState(lx, (y - minY) & 15, lz);
                        if (!st.isAir()) allAir = false;
                    }
                    if (!allAir) continue;
                    // fill the parts of this column not covered by a filled section
                    int runStart = Integer.MIN_VALUE;
                    for (int y = minY + 1; y <= ceiling; y++) {
                        boolean covered = y < ceiling && sectionDone[(y - minY) >> 4];
                        boolean want = y < ceiling && !covered;
                        if (want && runStart == Integer.MIN_VALUE) runStart = y;
                        if (!want && runStart != Integer.MIN_VALUE) {
                            fillRange(x0 + lx, z0 + lz, x0 + lx, z0 + lz, runStart, y - 1, dim);
                            runStart = Integer.MIN_VALUE;
                        }
                    }
                }
            }
        }
    }

    /** Adds fill commands for a Y range, choosing deepslate below 0 and stone above in the Overworld. */
    private static void fillRange(int x0, int z0, int x1, int z1, int yFrom, int yTo, net.minecraft.resources.ResourceKey<Level> dim) {
        yTo = Math.min(yTo, FloorConfig.repairMaxY); // never touch anything above repairMaxY
        if (yTo < yFrom) return;
        if (Level.NETHER.equals(dim)) {
            COMMANDS.add(fill(x0, yFrom, z0, x1, yTo, z1, "minecraft:netherrack"));
        } else if (Level.OVERWORLD.equals(dim)) {
            if (yFrom < 0) COMMANDS.add(fill(x0, yFrom, z0, x1, Math.min(yTo, -1), z1, "minecraft:deepslate"));
            if (yTo >= 0) COMMANDS.add(fill(x0, Math.max(yFrom, 0), z0, x1, yTo, z1, "minecraft:stone"));
        } else {
            COMMANDS.add(fill(x0, yFrom, z0, x1, yTo, z1, "minecraft:stone"));
        }
    }

    private static String fill(int x0, int y0, int z0, int x1, int y1, int z1, String block) {
        return "fill " + x0 + " " + y0 + " " + z0 + " " + x1 + " " + y1 + " " + z1 + " " + block + " replace minecraft:air";
    }

    static void tick(Minecraft mc) {
        if (recheckDelay >= 0 && --recheckDelay < 0) {
            ChunkFloorClient.recheck(CHUNKS.toLongArray());
            CHUNKS.clear();
        }
        if (!running) return;
        if (mc.getConnection() == null || mc.player == null) {
            COMMANDS.clear();
            running = false;
            return;
        }
        for (int i = 0; i < FloorConfig.clientOpCommandsPerTick && !COMMANDS.isEmpty(); i++) {
            mc.getConnection().sendCommand(COMMANDS.poll());
            sent++;
        }
        hideUntil = System.currentTimeMillis() + 4000;
        long now = System.currentTimeMillis();
        if (now - lastReport > 3000 && !COMMANDS.isEmpty()) {
            lastReport = now;
            mc.player.sendOverlayMessage(Component.literal("Repairing chunks: " + sent + "/" + (sent + COMMANDS.size())
                    + " commands sent").withStyle(ChatFormatting.AQUA));
        }
        if (COMMANDS.isEmpty()) finish(mc, false);
    }

    private static void finish(Minecraft mc, boolean stopped) {
        running = false;
        recheckDelay = 60; // re-check the chunks ~3 s later, once the server has sent the new blocks
        if (mc.player != null && !stopped) {
            mc.player.sendSystemMessage(Component.literal("[FloorCheck] Sent " + sent + " /fill commands for "
                    + chunkCount + " chunk(s). Re-checking them in a few seconds...").withStyle(ChatFormatting.GREEN));
        }
    }

    /** Hides the flood of "Successfully filled" / "No blocks were filled" messages while repairing. */
    static boolean allowGameMessage(Component message) {
        if (!running && System.currentTimeMillis() > hideUntil) return true;
        if (hasKey(message, NO_PERMISSION_KEYS)) {
            if (running) {
                COMMANDS.clear();
                running = false;
                Minecraft mc = Minecraft.getInstance();
                if (mc.player != null) mc.player.sendSystemMessage(Component.literal(
                        "[FloorCheck] The server rejected /fill (no OP or the command is blocked). Repair stopped.")
                        .withStyle(ChatFormatting.RED));
            }
            return true;
        }
        if (hasKey(message, FILL_KEYS)) {
            if (hasKey(message, Set.of("commands.fill.success"))) ok++;
            else failed++;
            return false;
        }
        if (hasKey(message, UNLOADED_KEYS)) {
            unloaded++;
            return false;
        }
        return true;
    }

    static String stats() {
        return ok + " fills placed blocks, " + failed + " had nothing to fill, " + unloaded + " hit unloaded chunks";
    }

    private static boolean hasKey(Component c, Set<String> keys) {
        if (c.getContents() instanceof TranslatableContents t && keys.contains(t.getKey())) return true;
        for (Component s : c.getSiblings()) if (hasKey(s, keys)) return true;
        if (c.getContents() instanceof TranslatableContents t) {
            for (Object arg : t.getArgs()) if (arg instanceof Component ac && hasKey(ac, keys)) return true;
        }
        return false;
    }

    private OpCommandRepair() {}
}
