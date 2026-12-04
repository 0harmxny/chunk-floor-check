package com.gabeo.chunkfloor.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.gabeo.chunkfloor.ChunkFloorMod;
import com.gabeo.chunkfloor.FillCommands;
import com.gabeo.chunkfloor.FloorConfig;
import com.gabeo.chunkfloor.FloorDetector;
import com.gabeo.chunkfloor.FloorPlan;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Repairs bad chunks on ANY server where the player has OP (permission level 2+), even if the server does not
 * run this mod.
 *
 * 1. Reads the world seed with /seed (or uses one set with /floorcheck seed).
 * 2. On a background thread, rebuilds vanilla's underground terrain for the missing area from that seed
 *    (stone, deepslate, caves, water/lava pockets, bedrock floor) and picks vanilla ore spots.
 * 3. Sends it as /fill ... replace minecraft:air boxes plus /place feature commands for the ores, so blocks
 *    that already exist are never replaced and nothing goes above repairMaxY.
 */
final class OpCommandRepair {

    private static final Set<String> HIDDEN_KEYS = Set.of(
            "commands.fill.success", "commands.fill.failed", "commands.fill.toobig",
            "commands.place.feature.success", "commands.place.feature.failed", "commands.place.feature.invalid",
            "argument.pos.unloaded", "argument.pos.outofworld");
    private static final Set<String> NO_PERMISSION_KEYS = Set.of(
            "command.unknown.command", "commands.help.failed", "command.unknown.argument");
    private static final Pattern NUMBER = Pattern.compile("-?\\d+");

    private enum Phase { IDLE, WAIT_SEED, RUNNING }

    private static Phase phase = Phase.IDLE;
    private static final Map<String, Long> SEEDS = new HashMap<>();
    private static List<FloorPlan> plans = new ArrayList<>();
    private static ResourceKey<Level> dim;
    private static int minY, height, seedWait;
    private static String serverKey;
    private static long seed;
    private static boolean seedGuessed;

    private static final ConcurrentLinkedQueue<String> QUEUE = new ConcurrentLinkedQueue<>();
    private static final AtomicBoolean cancel = new AtomicBoolean();
    private static volatile boolean planningDone;
    private static volatile String planningError;
    private static final AtomicInteger planned = new AtomicInteger();
    private static final AtomicInteger queuedTotal = new AtomicInteger();
    private static final LongArrayList CHUNKS = new LongArrayList();
    private static int sent, ok, failed, unloaded, ores;
    private static long lastReport, hideUntil;
    private static int recheckDelay = -1;

    static boolean running() {
        return phase != Phase.IDLE;
    }

    static boolean hasOp(Minecraft mc) {
        return mc.player != null && Commands.LEVEL_GAMEMASTERS.check(mc.player.permissions());
    }

    /** Remembers a seed for this server (from /floorcheck seed). */
    static void setSeed(String key, long s) {
        SEEDS.put(key, s);
    }

    static Long knownSeed(String key) {
        return SEEDS.get(key);
    }

    static Component start(Minecraft mc, ClientLevel level, String key, List<FloorDetector.Result> targets) {
        if (running()) {
            return Component.literal("[FloorCheck] A repair is already running. /floorcheck fix stop to cancel.")
                    .withStyle(ChatFormatting.RED);
        }
        if (!hasOp(mc)) {
            return Component.literal("[FloorCheck] You need OP (permission level 2) on this server to repair chunks. "
                    + "Ask the host/admin to /op you, then try again.").withStyle(ChatFormatting.RED);
        }
        List<FloorPlan> list = new ArrayList<>();
        int notLoaded = 0;
        for (FloorDetector.Result old : targets) {
            Object raw = level.getChunkSource().getChunk(old.chunkX(), old.chunkZ(), ChunkStatus.FULL, false);
            if (!(raw instanceof LevelChunk chunk) || chunk.isEmpty()) {
                notLoaded++;
                continue;
            }
            FloorPlan p = FloorPlan.mask(chunk, level.dimension(), FloorDetector.check(chunk, level.dimension()));
            if (p != null) list.add(p);
        }
        if (list.isEmpty()) {
            return Component.literal("[FloorCheck] Nothing to repair in loaded chunks"
                    + (notLoaded > 0 ? " (" + notLoaded + " recorded chunk(s) aren't loaded right now - go near them first)" : "")
                    + ".").withStyle(ChatFormatting.YELLOW);
        }
        plans = list;
        dim = level.dimension();
        minY = level.getMinY();
        height = level.getHeight();
        serverKey = key;
        CHUNKS.clear();
        for (FloorPlan p : list) CHUNKS.add(ChunkPos.pack(p.chunkX, p.chunkZ));
        sent = ok = failed = unloaded = ores = 0;

        Long s = SEEDS.get(key);
        if (s != null) {
            seed = s;
            seedGuessed = false;
            begin(mc);
        } else {
            phase = Phase.WAIT_SEED;
            seedWait = 100;
            hideUntil = System.currentTimeMillis() + 6000;
            mc.getConnection().sendCommand("seed");
        }
        return Component.literal("[FloorCheck] Repairing " + list.size() + " chunk(s) with real terrain (caves, ores) up to Y "
                + FloorConfig.repairMaxY + ". Only air is filled."
                + (notLoaded > 0 ? " " + notLoaded + " recorded chunk(s) skipped because they aren't loaded." : "")
                + " /floorcheck fix stop to cancel.").withStyle(ChatFormatting.AQUA);
    }

    private static void begin(Minecraft mc) {
        phase = Phase.RUNNING;
        cancel.set(false);
        planningDone = false;
        planningError = null;
        planned.set(0);
        queuedTotal.set(0);
        QUEUE.clear();
        lastReport = System.currentTimeMillis();
        final List<FloorPlan> work = plans;
        final ResourceKey<Level> d = dim;
        final long sd = seed;
        final int my = minY, h = height;
        if (mc.player != null && seedGuessed) {
            mc.player.sendSystemMessage(Component.literal("[FloorCheck] Couldn't read the world seed, so caves won't line up "
                    + "exactly with the originals. Set it with /floorcheck seed <number> for an exact match.")
                    .withStyle(ChatFormatting.GOLD));
        }
        Thread t = new Thread(() -> {
            try {
                LocalTerrain terrain = LocalTerrain.create(d, sd, my, h);
                FloorPlan.ColumnSource src = terrain == null ? null : terrain.columns();
                for (FloorPlan p : work) {
                    if (cancel.get()) break;
                    p.generate(src, sd);
                    List<String> cmds = FillCommands.build(p);
                    QUEUE.addAll(cmds);
                    queuedTotal.addAndGet(cmds.size());
                    planned.incrementAndGet();
                }
            } catch (Throwable e) {
                ChunkFloorMod.LOG.error("Chunk floor planning failed", e);
                planningError = e.toString();
            } finally {
                planningDone = true;
            }
        }, "ChunkFloorCheck planner");
        t.setDaemon(true);
        t.start();
    }

    static Component stop() {
        if (!running()) return Component.literal("[FloorCheck] No repair running.");
        cancel.set(true);
        QUEUE.clear();
        finish(Minecraft.getInstance(), true);
        return Component.literal("[FloorCheck] Repair stopped. Blocks already placed stay.");
    }

    static void tick(Minecraft mc) {
        if (recheckDelay >= 0 && --recheckDelay < 0) {
            ChunkFloorClient.recheck(CHUNKS.toLongArray());
        }
        if (phase == Phase.IDLE) return;
        if (mc.getConnection() == null || mc.player == null) {
            cancel.set(true);
            QUEUE.clear();
            phase = Phase.IDLE;
            return;
        }
        if (phase == Phase.WAIT_SEED) {
            if (--seedWait <= 0) {
                seed = System.nanoTime();
                seedGuessed = true;
                begin(mc);
            }
            return;
        }
        int perTick = FloorConfig.clientOpCommandsPerTick;
        for (int i = 0; i < perTick; i++) {
            String c = QUEUE.poll();
            if (c == null) break;
            if (c.startsWith("place ")) ores++;
            mc.getConnection().sendCommand(c);
            sent++;
        }
        hideUntil = System.currentTimeMillis() + 5000;
        long now = System.currentTimeMillis();
        if (now - lastReport > 2000) {
            lastReport = now;
            mc.player.sendOverlayMessage(Component.literal("Repairing chunks: " + planned.get() + "/" + plans.size()
                    + " planned, " + sent + "/" + queuedTotal.get() + " commands sent").withStyle(ChatFormatting.AQUA));
        }
        if (planningError != null) {
            mc.player.sendSystemMessage(Component.literal("[FloorCheck] Terrain planning failed: " + planningError
                    + ". Sending what was planned.").withStyle(ChatFormatting.RED));
            planningError = null;
        }
        if (planningDone && QUEUE.isEmpty()) finish(mc, false);
    }

    private static void finish(Minecraft mc, boolean stopped) {
        phase = Phase.IDLE;
        recheckDelay = 60; // re-check ~3 s later, once the server has sent the new blocks
        if (mc.player != null && !stopped) {
            mc.player.sendSystemMessage(Component.literal("[FloorCheck] Done: sent " + sent + " commands ("
                    + ores + " ore features) for " + plans.size() + " chunk(s). Re-checking them...")
                    .withStyle(ChatFormatting.GREEN));
        }
    }

    /** Captures the /seed answer and hides the flood of /fill and /place messages while repairing. */
    static boolean allowGameMessage(Component message) {
        if (phase == Phase.WAIT_SEED && hasKey(message, Set.of("commands.seed.success"))) {
            Matcher m = NUMBER.matcher(message.getString());
            Long found = null;
            while (m.find()) {
                try {
                    found = Long.parseLong(m.group());
                } catch (NumberFormatException ignored) {
                }
            }
            if (found != null) {
                seed = found;
                seedGuessed = false;
                SEEDS.put(serverKey, found);
                begin(Minecraft.getInstance());
                return false;
            }
        }
        if (phase == Phase.IDLE && System.currentTimeMillis() > hideUntil) return true;
        if (hasKey(message, NO_PERMISSION_KEYS)) {
            if (phase == Phase.WAIT_SEED) {
                seed = System.nanoTime();
                seedGuessed = true;
                begin(Minecraft.getInstance());
                return false;
            }
            if (phase == Phase.RUNNING) {
                cancel.set(true);
                QUEUE.clear();
                phase = Phase.IDLE;
                Minecraft mc = Minecraft.getInstance();
                if (mc.player != null) mc.player.sendSystemMessage(Component.literal(
                        "[FloorCheck] The server rejected the repair commands (no OP, or /fill or /place is blocked). Repair stopped.")
                        .withStyle(ChatFormatting.RED));
            }
            return true;
        }
        if (hasKey(message, Set.of("commands.fill.success", "commands.place.feature.success"))) {
            ok++;
            return false;
        }
        if (hasKey(message, Set.of("argument.pos.unloaded", "argument.pos.outofworld"))) {
            unloaded++;
            return false;
        }
        if (hasKey(message, HIDDEN_KEYS)) {
            failed++;
            return false;
        }
        return true;
    }

    static String stats() {
        return ok + " commands placed blocks, " + failed + " had nothing to do, " + unloaded + " hit unloaded chunks";
    }

    private static boolean hasKey(Component c, Set<String> keys) {
        if (c.getContents() instanceof TranslatableContents t) {
            if (keys.contains(t.getKey())) return true;
            for (Object arg : t.getArgs()) if (arg instanceof Component ac && hasKey(ac, keys)) return true;
        }
        for (Component s : c.getSiblings()) if (hasKey(s, keys)) return true;
        return false;
    }

    private OpCommandRepair() {}
}
