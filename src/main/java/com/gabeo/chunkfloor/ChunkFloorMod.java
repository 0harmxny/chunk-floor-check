package com.gabeo.chunkfloor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Common / server side: checks chunks on the logical server (singleplayer, LAN host, or a server with the mod)
 * and can regenerate the missing bottom of chunks. Commands: /floorfix ...
 */
public class ChunkFloorMod implements ModInitializer {
    public static final String MOD_ID = "chunkfloorcheck";
    public static final Logger LOG = LoggerFactory.getLogger("ChunkFloorCheck");

    private static final Map<ResourceKey<Level>, FloorLog> LOGS = new HashMap<>();
    private static final Map<ResourceKey<Level>, LongLinkedOpenHashSet> AUTO_PENDING = new HashMap<>();
    private static Job job;
    private static int saveTimer;

    @Override
    public void onInitialize() {
        FloorConfig.load();

        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, newlyGenerated) -> {
            if (!FloorConfig.serverAutoCheck || newlyGenerated) return;
            if (!FloorDetector.shouldCheck(level.dimension())) return;
            AUTO_PENDING.computeIfAbsent(level.dimension(), k -> new LongLinkedOpenHashSet())
                    .add(ChunkPos.pack(chunk.getPos().x(), chunk.getPos().z()));
        });

        ServerTickEvents.END_SERVER_TICK.register(ChunkFloorMod::tick);

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            job = null;
            LOGS.values().forEach(FloorLog::saveIfDirty);
            LOGS.clear();
            AUTO_PENDING.clear();
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, ctx, selection) -> registerCommands(dispatcher));
        LOG.info("Chunk Floor Check loaded (checks below Y {})", FloorConfig.checkBelowY);
    }

    // ------------------------------------------------------------------ logs

    static FloorLog log(ServerLevel level) {
        return LOGS.computeIfAbsent(level.dimension(), dim -> {
            Path root = level.getServer().getWorldPath(LevelResource.ROOT);
            String name = FloorLog.safeName(dim.identifier().toString()) + ".txt";
            return new FloorLog(root.resolve("chunkfloorcheck").resolve(name));
        });
    }

    // ------------------------------------------------------------------ ticking

    private static void tick(MinecraftServer server) {
        // automatic checks of chunks the server loaded from disk
        int budget = FloorConfig.serverScanPerTick;
        for (ServerLevel level : server.getAllLevels()) {
            LongLinkedOpenHashSet pending = AUTO_PENDING.get(level.dimension());
            while (pending != null && !pending.isEmpty() && budget > 0) {
                long key = pending.removeFirstLong();
                budget--;
                LevelChunk chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
                if (chunk == null) continue;
                FloorDetector.Result r = FloorDetector.check(chunk, level.dimension());
                if (r == null) continue;
                boolean isNew = log(level).record(r);
                if (r.bad() && FloorConfig.serverAutoRepair) {
                    int placed = FloorRepair.repair(level, chunk);
                    FloorDetector.Result after = FloorDetector.check(chunk, level.dimension());
                    if (after != null) log(level).record(after);
                    LOG.info("Auto-repaired chunk [{}, {}] in {} ({} blocks)", r.chunkX(), r.chunkZ(),
                            level.dimension().identifier(), placed);
                } else if (r.bad() && isNew) {
                    LOG.info("Bad chunk floor at chunk [{}, {}] in {}: {}", r.chunkX(), r.chunkZ(),
                            level.dimension().identifier(), r.describe());
                }
            }
        }

        if (job != null) {
            try {
                job.step(server);
            } catch (Exception e) {
                LOG.error("Chunk floor job failed", e);
                job.msg(Component.literal("Chunk floor job stopped because of an error: " + e).withStyle(ChatFormatting.RED));
                job = null;
            }
            if (job != null && job.done()) {
                job.finish();
                job = null;
            }
        }

        if (++saveTimer >= 600) {
            saveTimer = 0;
            LOGS.values().forEach(FloorLog::saveIfDirty);
        }
    }

    // ------------------------------------------------------------------ jobs

    private static final class Job {
        final ServerLevel level;
        final CommandSourceStack source;
        final ArrayDeque<Long> queue;
        final boolean repair;
        final boolean loadFromDisk;
        final String what;
        final int total;
        int scanned, bad, repaired, skipped;
        long blocks;
        long lastReport = System.currentTimeMillis();

        Job(ServerLevel level, CommandSourceStack source, List<Long> positions, boolean repair, boolean loadFromDisk, String what) {
            this.level = level;
            this.source = source;
            this.queue = new ArrayDeque<>(positions);
            this.repair = repair;
            this.loadFromDisk = loadFromDisk;
            this.what = what;
            this.total = positions.size();
        }

        boolean done() {
            return queue.isEmpty();
        }

        void msg(Component c) {
            try {
                source.sendSystemMessage(c);
            } catch (Exception ignored) {
            }
        }

        void step(MinecraftServer server) {
            int budget = repair ? FloorConfig.serverRepairPerTick : FloorConfig.serverScanPerTick;
            while (budget-- > 0 && !queue.isEmpty()) {
                long key = queue.poll();
                int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
                ChunkAccess chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) {
                    if (!loadFromDisk || !savedAsFull(level, cx, cz)) {
                        skipped++;
                        continue;
                    }
                    chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, true);
                    if (chunk == null) {
                        skipped++;
                        continue;
                    }
                }
                scanned++;
                FloorDetector.Result r = FloorDetector.check(chunk, level.dimension());
                if (r == null) continue;
                log(level).record(r);
                if (r.bad()) {
                    bad++;
                    if (repair) {
                        blocks += FloorRepair.repair(level, chunk);
                        repaired++;
                        FloorDetector.Result after = FloorDetector.check(chunk, level.dimension());
                        if (after != null) log(level).record(after);
                    }
                }
            }
            long now = System.currentTimeMillis();
            if (now - lastReport > 5000) {
                lastReport = now;
                msg(Component.literal("[FloorFix] " + what + ": " + (total - queue.size()) + "/" + total
                        + " done, " + bad + " bad" + (repair ? ", " + repaired + " repaired" : ""))
                        .withStyle(ChatFormatting.GRAY));
            }
        }

        void finish() {
            log(level).saveIfDirty();
            String s = "[FloorFix] " + what + " finished: " + scanned + " chunks checked, " + bad + " bad";
            if (repair) s += ", " + repaired + " repaired (" + blocks + " blocks placed)";
            if (skipped > 0) s += ", " + skipped + " skipped (never generated / not saved as full)";
            msg(Component.literal(s).withStyle(bad > 0 && !repair ? ChatFormatting.YELLOW : ChatFormatting.GREEN));
            if (bad > 0 && !repair) {
                msg(Component.literal("Use /floorfix repair to regenerate the missing bottom of these chunks.")
                        .withStyle(ChatFormatting.GRAY));
            }
        }
    }

    /** True if the chunk exists on disk and was saved as a fully generated chunk (so loading it won't generate terrain). */
    private static boolean savedAsFull(ServerLevel level, int cx, int cz) {
        try {
            Optional<CompoundTag> tag = level.getChunkSource().chunkMap.read(new ChunkPos(cx, cz)).join();
            if (tag.isEmpty()) return false;
            String status = tag.get().getStringOr("Status", "");
            return status.endsWith("full");
        } catch (Exception e) {
            return false;
        }
    }

    /** All chunks saved in this dimension's region files. */
    private static List<Long> savedChunks(ServerLevel level) {
        List<Long> out = new ArrayList<>();
        Path dimRoot = DimensionType.getStorageFolder(level.dimension(), level.getServer().getWorldPath(LevelResource.ROOT));
        Path regionDir = dimRoot.resolve("region");
        if (!Files.isDirectory(regionDir)) return out;
        Pattern p = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
        try (Stream<Path> files = Files.list(regionDir)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                Matcher m = p.matcher(f.getFileName().toString());
                if (!m.matches()) continue;
                int rx = Integer.parseInt(m.group(1)), rz = Integer.parseInt(m.group(2));
                byte[] header = new byte[4096];
                try (InputStream in = Files.newInputStream(f)) {
                    int read = in.readNBytes(header, 0, 4096);
                    if (read < 4096) continue;
                }
                for (int i = 0; i < 1024; i++) {
                    int off = ((header[i * 4] & 0xFF) << 24) | ((header[i * 4 + 1] & 0xFF) << 16)
                            | ((header[i * 4 + 2] & 0xFF) << 8) | (header[i * 4 + 3] & 0xFF);
                    if (off == 0) continue;
                    out.add(ChunkPos.pack(rx * 32 + (i & 31), rz * 32 + (i >> 5)));
                }
            }
        } catch (IOException e) {
            LOG.warn("Could not list region files in {}", regionDir, e);
        }
        return out;
    }

    private static List<Long> around(int cx, int cz, int radius) {
        List<Long> out = new ArrayList<>();
        for (int r = 0; r <= radius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    out.add(ChunkPos.pack(cx + dx, cz + dz));
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ commands

    private static void registerCommands(CommandDispatcher<CommandSourceStack> d) {
        d.register(Commands.literal("floorfix")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .executes(ChunkFloorMod::status)
                .then(Commands.literal("status").executes(ChunkFloorMod::status))
                .then(Commands.literal("scan")
                        .executes(c -> startAround(c, -1, false))
                        .then(Commands.argument("radius", IntegerArgumentType.integer(0, 256))
                                .executes(c -> startAround(c, IntegerArgumentType.getInteger(c, "radius"), false))))
                .then(Commands.literal("scanall").executes(c -> startAll(c, false)))
                .then(Commands.literal("repair")
                        .executes(ChunkFloorMod::repairLogged)
                        .then(Commands.argument("radius", IntegerArgumentType.integer(0, 256))
                                .executes(c -> startAround(c, IntegerArgumentType.getInteger(c, "radius"), true))))
                .then(Commands.literal("repairall").executes(c -> startAll(c, true)))
                .then(Commands.literal("here").executes(ChunkFloorMod::here))
                .then(Commands.literal("list")
                        .executes(c -> list(c, 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                .executes(c -> list(c, IntegerArgumentType.getInteger(c, "page")))))
                .then(Commands.literal("stop").executes(c -> {
                    if (job == null) {
                        c.getSource().sendFailure(Component.literal("No job running."));
                        return 0;
                    }
                    job.finish();
                    job = null;
                    c.getSource().sendSystemMessage(Component.literal("[FloorFix] Stopped."));
                    return 1;
                }))
                .then(Commands.literal("clear").executes(c -> {
                    log(c.getSource().getLevel()).clear();
                    log(c.getSource().getLevel()).saveIfDirty();
                    c.getSource().sendSystemMessage(Component.literal("[FloorFix] Cleared the bad-chunk list for this dimension."));
                    return 1;
                }))
                .then(Commands.literal("auto").then(Commands.argument("on", BoolArgumentType.bool()).executes(c -> {
                    FloorConfig.serverAutoCheck = BoolArgumentType.getBool(c, "on");
                    FloorConfig.save();
                    c.getSource().sendSystemMessage(Component.literal("[FloorFix] Auto-check of loaded chunks: " + FloorConfig.serverAutoCheck));
                    return 1;
                })))
                .then(Commands.literal("autorepair").then(Commands.argument("on", BoolArgumentType.bool()).executes(c -> {
                    FloorConfig.serverAutoRepair = BoolArgumentType.getBool(c, "on");
                    if (FloorConfig.serverAutoRepair) FloorConfig.serverAutoCheck = true;
                    FloorConfig.save();
                    c.getSource().sendSystemMessage(Component.literal("[FloorFix] Auto-repair of bad chunks as they load: " + FloorConfig.serverAutoRepair));
                    return 1;
                }))));
    }

    private static int status(CommandContext<CommandSourceStack> c) {
        ServerLevel level = c.getSource().getLevel();
        FloorLog l = log(level);
        c.getSource().sendSystemMessage(Component.literal("[FloorFix] " + level.dimension().identifier()
                + ": " + l.size() + " bad chunk(s) recorded. Checking below Y " + FloorConfig.checkBelowY
                + ". Auto-check " + FloorConfig.serverAutoCheck + ", auto-repair " + FloorConfig.serverAutoRepair
                + (job != null ? ". Job running: " + job.what + " (" + job.queue.size() + " left)" : ".")));
        c.getSource().sendSystemMessage(Component.literal(
                "/floorfix scan [radius] | scanall | repair [radius] | repairall | here | list | stop | auto | autorepair")
                .withStyle(ChatFormatting.GRAY));
        return 1;
    }

    private static boolean busy(CommandContext<CommandSourceStack> c) {
        if (job != null) {
            c.getSource().sendFailure(Component.literal("A job is already running (" + job.what + "). Use /floorfix stop first."));
            return true;
        }
        return false;
    }

    /** radius < 0 = only chunks already loaded around players. */
    private static int startAround(CommandContext<CommandSourceStack> c, int radius, boolean repair) {
        if (busy(c)) return 0;
        CommandSourceStack src = c.getSource();
        ServerLevel level = src.getLevel();
        if (!FloorDetector.shouldCheck(level.dimension())) {
            src.sendFailure(Component.literal("The End is supposed to be void, nothing to check there."));
            return 0;
        }
        List<Long> positions;
        boolean fromDisk;
        String what;
        if (radius < 0) {
            int view = src.getServer().getPlayerList().getViewDistance();
            LongLinkedOpenHashSet set = new LongLinkedOpenHashSet();
            for (ServerPlayer p : level.players()) {
                ChunkPos cp = p.chunkPosition();
                for (long k : around(cp.x(), cp.z(), view)) {
                    if (level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k)) != null) set.add(k);
                }
            }
            positions = new ArrayList<>(set);
            fromDisk = false;
            what = repair ? "Repair of loaded chunks" : "Scan of loaded chunks";
        } else {
            ChunkPos cp = ChunkPos.containing(net.minecraft.core.BlockPos.containing(src.getPosition()));
            positions = around(cp.x(), cp.z(), radius);
            fromDisk = true;
            what = (repair ? "Repair" : "Scan") + " within " + radius + " chunks";
        }
        job = new Job(level, src, positions, repair, fromDisk, what);
        src.sendSystemMessage(Component.literal("[FloorFix] " + what + " started (" + positions.size() + " chunks).")
                .withStyle(ChatFormatting.AQUA));
        return 1;
    }

    private static int startAll(CommandContext<CommandSourceStack> c, boolean repair) {
        if (busy(c)) return 0;
        return startAllJob(c.getSource().getLevel(), c.getSource(), repair);
    }

    private static int startAllJob(ServerLevel level, CommandSourceStack src, boolean repair) {
        if (!FloorDetector.shouldCheck(level.dimension())) {
            src.sendFailure(Component.literal("The End is supposed to be void, nothing to check there."));
            return 0;
        }
        List<Long> positions = savedChunks(level);
        if (positions.isEmpty()) {
            Path dimRoot = DimensionType.getStorageFolder(level.dimension(), level.getServer().getWorldPath(LevelResource.ROOT));
            src.sendFailure(Component.literal("[FloorFix] No saved chunks found in " + dimRoot.resolve("region")
                    + ". Save the world (or wait for an autosave) and try again."));
            return 0;
        }
        String what = repair ? "Repair of every saved chunk" : "Scan of every saved chunk";
        job = new Job(level, src, positions, repair, true, what);
        src.sendSystemMessage(Component.literal("[FloorFix] " + what + " in " + level.dimension().identifier()
                + " started (" + positions.size() + " chunks on disk). This can take a while; /floorcheck fix stop or /floorfix stop to cancel.")
                .withStyle(ChatFormatting.AQUA));
        return 1;
    }

    /**
     * Entry point for the client mod in singleplayer / when hosting: runs a scan or repair job on the
     * integrated server as that player, without needing cheats. Called from the client thread.
     * mode: "scanall", "repairall", "area" (radius around the player), "list" (positions + recorded bad chunks), "stop".
     */
    public static void clientRequest(MinecraftServer server, UUID playerId, ResourceKey<Level> dim, String mode,
                                     int radius, List<Long> positions) {
        server.execute(() -> {
            ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            ServerLevel level = server.getLevel(dim);
            if (player == null || level == null) return;
            CommandSourceStack src = player.createCommandSourceStack();
            if (mode.equals("stop")) {
                if (job == null) {
                    src.sendFailure(Component.literal("[FloorFix] No repair or scan running."));
                } else {
                    job.finish();
                    job = null;
                    src.sendSystemMessage(Component.literal("[FloorFix] Stopped. Blocks already placed stay."));
                }
                return;
            }
            if (job != null) {
                src.sendFailure(Component.literal("[FloorFix] A job is already running (" + job.what + "). /floorcheck fix stop first."));
                return;
            }
            switch (mode) {
                case "scanall" -> startAllJob(level, src, false);
                case "repairall" -> startAllJob(level, src, true);
                case "area" -> {
                    ChunkPos cp = player.chunkPosition();
                    List<Long> list = around(cp.x(), cp.z(), Math.max(0, radius));
                    job = new Job(level, src, list, true, true, "Repair within " + radius + " chunks");
                    src.sendSystemMessage(Component.literal("[FloorFix] Repairing within " + radius + " chunk(s) of you ("
                            + list.size() + " chunks) with real terrain and ores, up to Y " + FloorConfig.repairMaxY + ".")
                            .withStyle(ChatFormatting.AQUA));
                }
                default -> {
                    LongLinkedOpenHashSet set = new LongLinkedOpenHashSet(positions);
                    for (FloorDetector.Result r : log(level).all()) set.add(ChunkPos.pack(r.chunkX(), r.chunkZ()));
                    if (set.isEmpty()) {
                        src.sendFailure(Component.literal("[FloorFix] No bad chunks recorded yet. Fly around, or run /floorcheck scanall first."));
                        return;
                    }
                    job = new Job(level, src, new ArrayList<>(set), true, true, "Repair of recorded bad chunks");
                    src.sendSystemMessage(Component.literal("[FloorFix] Repairing " + set.size()
                            + " recorded bad chunk(s) with real terrain and ores, up to Y " + FloorConfig.repairMaxY + ".")
                            .withStyle(ChatFormatting.AQUA));
                }
            }
        });
    }

    private static int repairLogged(CommandContext<CommandSourceStack> c) {
        if (busy(c)) return 0;
        ServerLevel level = c.getSource().getLevel();
        List<Long> positions = new ArrayList<>();
        for (FloorDetector.Result r : log(level).all()) positions.add(ChunkPos.pack(r.chunkX(), r.chunkZ()));
        if (positions.isEmpty()) {
            c.getSource().sendFailure(Component.literal("No bad chunks recorded in this dimension. Run /floorfix scan or /floorfix scanall first."));
            return 0;
        }
        job = new Job(level, c.getSource(), positions, true, true, "Repair of recorded bad chunks");
        c.getSource().sendSystemMessage(Component.literal("[FloorFix] Repairing " + positions.size() + " recorded bad chunk(s)...")
                .withStyle(ChatFormatting.AQUA));
        return 1;
    }

    private static int here(CommandContext<CommandSourceStack> c) {
        ServerLevel level = c.getSource().getLevel();
        ChunkPos cp = ChunkPos.containing(net.minecraft.core.BlockPos.containing(c.getSource().getPosition()));
        LevelChunk chunk = level.getChunkSource().getChunkNow(cp.x(), cp.z());
        if (chunk == null) {
            c.getSource().sendFailure(Component.literal("Chunk not loaded."));
            return 0;
        }
        FloorDetector.Result r = FloorDetector.check(chunk, level.dimension());
        if (r == null) {
            c.getSource().sendSystemMessage(Component.literal("[FloorFix] Chunk " + cp + " is not checked here (End or completely empty)."));
            return 1;
        }
        log(level).record(r);
        c.getSource().sendSystemMessage(Component.literal("[FloorFix] Chunk [" + cp.x() + ", " + cp.z() + "]: " + r.describe())
                .withStyle(r.bad() ? ChatFormatting.RED : ChatFormatting.GREEN));
        return 1;
    }

    private static int list(CommandContext<CommandSourceStack> c, int page) {
        ServerLevel level = c.getSource().getLevel();
        ChunkPos cp = ChunkPos.containing(net.minecraft.core.BlockPos.containing(c.getSource().getPosition()));
        List<FloorDetector.Result> all = log(level).sortedFrom(cp.x(), cp.z());
        int per = 10, pages = Math.max(1, (all.size() + per - 1) / per);
        page = Math.min(page, pages);
        c.getSource().sendSystemMessage(Component.literal("[FloorFix] " + all.size() + " bad chunk(s), nearest first (page "
                + page + "/" + pages + "):").withStyle(ChatFormatting.GOLD));
        for (int i = (page - 1) * per; i < Math.min(all.size(), page * per); i++) {
            FloorDetector.Result r = all.get(i);
            c.getSource().sendSystemMessage(Component.literal(" chunk [" + r.chunkX() + ", " + r.chunkZ() + "] blocks X "
                    + (r.chunkX() * 16) + " Z " + (r.chunkZ() * 16) + " - " + r.describe()));
        }
        return all.size();
    }
}
