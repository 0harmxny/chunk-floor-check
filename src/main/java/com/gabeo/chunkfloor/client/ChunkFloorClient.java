package com.gabeo.chunkfloor.client;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.gabeo.chunkfloor.FloorConfig;
import com.gabeo.chunkfloor.FloorDetector;
import com.gabeo.chunkfloor.FloorLog;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Client side: checks every chunk the client receives (works on any server, including multiplayer)
 * and keeps a per-server, per-dimension log so chunks found in earlier sessions are remembered.
 * Commands: /floorcheck ...
 */
public class ChunkFloorClient implements ClientModInitializer {

    private static final LongOpenHashSet LOADED = new LongOpenHashSet();
    private static final LongLinkedOpenHashSet PENDING = new LongLinkedOpenHashSet();
    private static final Map<String, FloorLog> LOGS = new HashMap<>();
    private static ClientLevel lastLevel;
    private static int checkedThisSession;
    private static int newBadThisSession;
    private static long lastAlertMs;
    private static int suppressedAlerts;
    private static int saveTimer;

    @Override
    public void onInitializeClient() {
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
            long key = ChunkPos.pack(chunk.getPos().x(), chunk.getPos().z());
            LOADED.add(key);
            if (FloorConfig.clientAutoCheck) PENDING.add(key);
        });
        ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            long key = ChunkPos.pack(chunk.getPos().x(), chunk.getPos().z());
            LOADED.remove(key);
            PENDING.remove(key);
        });
        ClientTickEvents.END_CLIENT_TICK.register(ChunkFloorClient::tick);
        ClientTickEvents.END_CLIENT_TICK.register(OpCommandRepair::tick);
        ClientReceiveMessageEvents.ALLOW_GAME.register((message, overlay) -> overlay || OpCommandRepair.allowGameMessage(message));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, mc) -> {
            LOGS.values().forEach(FloorLog::saveIfDirty);
            LOGS.clear();
            LOADED.clear();
            PENDING.clear();
            lastLevel = null;
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> registerCommands(dispatcher));
    }

    // ------------------------------------------------------------------ helpers

    /** Queue chunks to be checked again (used after a repair). */
    static void recheck(long[] keys) {
        for (long k : keys) if (LOADED.contains(k)) PENDING.add(k);
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && keys.length > 0) {
            mc.player.sendSystemMessage(Component.literal("[FloorCheck] Repair results: " + OpCommandRepair.stats()
                    + ". Re-checking " + keys.length + " chunk(s); fixed ones drop off /floorcheck list.")
                    .withStyle(ChatFormatting.GRAY));
        }
    }

    private static String serverKey(Minecraft mc) {
        IntegratedServer sp = mc.getSingleplayerServer();
        if (sp != null) {
            Path root = sp.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path name = root.getFileName();
            return "singleplayer_" + FloorLog.safeName(name == null ? "world" : name.toString());
        }
        if (mc.getCurrentServer() != null) return "server_" + FloorLog.safeName(mc.getCurrentServer().ip);
        return "unknown";
    }

    private static FloorLog log(Minecraft mc, ResourceKey<Level> dim) {
        String server = serverKey(mc);
        String dimName = FloorLog.safeName(dim.identifier().toString());
        return LOGS.computeIfAbsent(server + "/" + dimName, k -> new FloorLog(
                mc.gameDirectory.toPath().resolve("chunkfloorcheck").resolve(server).resolve(dimName + ".txt")));
    }

    private static void tick(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level != lastLevel) {
            // dimension change / new world: chunk events for the new level will refill the sets
            lastLevel = level;
            PENDING.removeIf(k -> !LOADED.contains(k));
        }
        if (level == null || mc.player == null) return;

        int budget = FloorConfig.clientChunksPerTick;
        while (FloorConfig.clientAutoCheck && budget-- > 0 && !PENDING.isEmpty()) {
            long key = PENDING.removeFirstLong();
            checkChunk(mc, level, ChunkPos.getX(key), ChunkPos.getZ(key), true);
        }

        if (suppressedAlerts > 0 && System.currentTimeMillis() - lastAlertMs > 3000) {
            mc.player.sendSystemMessage(Component.literal("[FloorCheck] +" + suppressedAlerts
                    + " more bad chunk(s) found. /floorcheck list to see them.").withStyle(ChatFormatting.GOLD));
            suppressedAlerts = 0;
            lastAlertMs = System.currentTimeMillis();
        }

        if (++saveTimer >= 600) {
            saveTimer = 0;
            LOGS.values().forEach(FloorLog::saveIfDirty);
        }
    }

    /** Returns the result, or null if the chunk is not loaded / not checkable. */
    private static FloorDetector.Result checkChunk(Minecraft mc, ClientLevel level, int cx, int cz, boolean alert) {
        Object raw = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
        if (!(raw instanceof LevelChunk chunk) || chunk.isEmpty()) return null;
        FloorDetector.Result r = FloorDetector.check(chunk, level.dimension());
        if (r == null) return null;
        checkedThisSession++;
        boolean isNew = log(mc, level.dimension()).record(r);
        if (r.bad() && isNew) {
            newBadThisSession++;
            if (alert && FloorConfig.clientChatAlerts && mc.player != null) {
                long now = System.currentTimeMillis();
                if (now - lastAlertMs > 1000) {
                    lastAlertMs = now;
                    mc.player.sendSystemMessage(chunkLine("[FloorCheck] Bad chunk floor: ", r));
                } else {
                    suppressedAlerts++;
                }
            }
        }
        return r;
    }

    private static MutableComponent chunkLine(String prefix, FloorDetector.Result r) {
        int bx = r.chunkX() * 16 + 8, bz = r.chunkZ() * 16 + 8;
        String coords = bx + " ~ " + bz;
        MutableComponent coordText = Component.literal("[" + bx + ", " + bz + "]").withStyle(s -> s
                .withColor(ChatFormatting.AQUA)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent.SuggestCommand(coords))
                .withHoverEvent(new HoverEvent.ShowText(Component.literal(
                        "Chunk " + r.chunkX() + ", " + r.chunkZ() + "\nBlocks X " + (r.chunkX() * 16) + ".." + (r.chunkX() * 16 + 15)
                                + ", Z " + (r.chunkZ() * 16) + ".." + (r.chunkZ() * 16 + 15)
                                + "\nClick to put the coordinates in chat"))));
        return Component.literal(prefix).withStyle(ChatFormatting.RED)
                .append(coordText)
                .append(Component.literal(" " + r.describe()).withStyle(ChatFormatting.GRAY));
    }

    // ------------------------------------------------------------------ commands

    private static void registerCommands(CommandDispatcher<FabricClientCommandSource> d) {
        d.register(ClientCommands.literal("floorcheck")
                .executes(ChunkFloorClient::status)
                .then(ClientCommands.literal("status").executes(ChunkFloorClient::status))
                .then(ClientCommands.literal("scan").executes(ChunkFloorClient::scanLoaded))
                .then(ClientCommands.literal("here").executes(ChunkFloorClient::here))
                .then(ClientCommands.literal("fix")
                        .executes(c -> fix(c, -1, false))
                        .then(ClientCommands.literal("stop").executes(c -> {
                            c.getSource().sendFeedback(OpCommandRepair.stop());
                            return 1;
                        }))
                        .then(ClientCommands.literal("here").executes(c -> fix(c, 0, true)))
                        .then(ClientCommands.argument("radius", IntegerArgumentType.integer(0, 64))
                                .executes(c -> fix(c, IntegerArgumentType.getInteger(c, "radius"), true))))
                .then(ClientCommands.literal("list")
                        .executes(c -> list(c, 1))
                        .then(ClientCommands.argument("page", IntegerArgumentType.integer(1))
                                .executes(c -> list(c, IntegerArgumentType.getInteger(c, "page")))))
                .then(ClientCommands.literal("clear").executes(c -> {
                    Minecraft mc = c.getSource().getClient();
                    FloorLog l = log(mc, c.getSource().getLevel().dimension());
                    l.clear();
                    l.saveIfDirty();
                    c.getSource().sendFeedback(Component.literal("[FloorCheck] Cleared the log for this server/dimension."));
                    return 1;
                }))
                .then(ClientCommands.literal("auto").then(ClientCommands.argument("on", BoolArgumentType.bool()).executes(c -> {
                    FloorConfig.clientAutoCheck = BoolArgumentType.getBool(c, "on");
                    FloorConfig.save();
                    if (FloorConfig.clientAutoCheck) PENDING.addAll(LOADED);
                    c.getSource().sendFeedback(Component.literal("[FloorCheck] Auto-check: " + FloorConfig.clientAutoCheck));
                    return 1;
                })))
                .then(ClientCommands.literal("alerts").then(ClientCommands.argument("on", BoolArgumentType.bool()).executes(c -> {
                    FloorConfig.clientChatAlerts = BoolArgumentType.getBool(c, "on");
                    FloorConfig.save();
                    c.getSource().sendFeedback(Component.literal("[FloorCheck] Chat alerts: " + FloorConfig.clientChatAlerts));
                    return 1;
                })))
                .then(ClientCommands.literal("below").then(ClientCommands.argument("y", IntegerArgumentType.integer(-2032, 2032)).executes(c -> {
                    FloorConfig.checkBelowY = IntegerArgumentType.getInteger(c, "y");
                    FloorConfig.save();
                    c.getSource().sendFeedback(Component.literal("[FloorCheck] Now checking blocks below Y " + FloorConfig.checkBelowY
                            + ". Run /floorcheck scan to re-check loaded chunks."));
                    return 1;
                }))));
    }

    /** radius < 0 = every recorded bad chunk that is currently loaded. useRadius also re-checks the area first. */
    private static int fix(CommandContext<FabricClientCommandSource> c, int radius, boolean useRadius) {
        Minecraft mc = c.getSource().getClient();
        ClientLevel level = c.getSource().getLevel();
        ChunkPos cp = mc.player.chunkPosition();
        if (useRadius) {
            for (int dx = -radius; dx <= radius; dx++)
                for (int dz = -radius; dz <= radius; dz++)
                    checkChunk(mc, level, cp.x() + dx, cp.z() + dz, false);
        }
        List<FloorDetector.Result> targets = new java.util.ArrayList<>();
        for (FloorDetector.Result r : log(mc, level.dimension()).sortedFrom(cp.x(), cp.z())) {
            if (useRadius && (Math.abs(r.chunkX() - cp.x()) > radius || Math.abs(r.chunkZ() - cp.z()) > radius)) continue;
            if (!LOADED.contains(ChunkPos.pack(r.chunkX(), r.chunkZ()))) continue;
            targets.add(r);
        }
        if (targets.isEmpty()) {
            c.getSource().sendFeedback(Component.literal("[FloorCheck] No bad chunks loaded around you to fix. "
                    + "Fly near them (/floorcheck list) and try again.").withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        c.getSource().sendFeedback(OpCommandRepair.start(mc, level, targets));
        return 1;
    }

    private static int status(CommandContext<FabricClientCommandSource> c) {
        Minecraft mc = c.getSource().getClient();
        FloorLog l = log(mc, c.getSource().getLevel().dimension());
        c.getSource().sendFeedback(Component.literal("[FloorCheck] " + serverKey(mc) + " / "
                + c.getSource().getLevel().dimension().identifier() + ": " + l.size()
                + " bad chunk(s) recorded (this and earlier sessions). Checked " + checkedThisSession
                + " chunks this session, " + newBadThisSession + " new bad. Checking below Y " + FloorConfig.checkBelowY
                + ", repairs stop at Y " + FloorConfig.repairMaxY + ", OP " + OpCommandRepair.hasOp(mc)
                + ", auto " + FloorConfig.clientAutoCheck + ", alerts " + FloorConfig.clientChatAlerts + ".")
                .withStyle(ChatFormatting.GOLD));
        c.getSource().sendFeedback(Component.literal(
                "/floorcheck scan | here | list [page] | fix [radius|here|stop] | clear | auto <true|false> | alerts <true|false> | below <y>")
                .withStyle(ChatFormatting.GRAY));
        if (mc.getSingleplayerServer() != null) {
            c.getSource().sendFeedback(Component.literal("Singleplayer: use /floorfix repair to regenerate the bad chunks.")
                    .withStyle(ChatFormatting.GRAY));
        }
        return 1;
    }

    private static int scanLoaded(CommandContext<FabricClientCommandSource> c) {
        Minecraft mc = c.getSource().getClient();
        ClientLevel level = c.getSource().getLevel();
        int checked = 0, bad = 0;
        for (long key : LOADED.toLongArray()) {
            FloorDetector.Result r = checkChunk(mc, level, ChunkPos.getX(key), ChunkPos.getZ(key), false);
            if (r == null) continue;
            checked++;
            if (r.bad()) bad++;
        }
        log(mc, level.dimension()).saveIfDirty();
        c.getSource().sendFeedback(Component.literal("[FloorCheck] Checked " + checked + " loaded chunk(s): " + bad + " bad.")
                .withStyle(bad > 0 ? ChatFormatting.YELLOW : ChatFormatting.GREEN));
        if (bad > 0) c.getSource().sendFeedback(Component.literal("/floorcheck list to see them.").withStyle(ChatFormatting.GRAY));
        return bad;
    }

    private static int here(CommandContext<FabricClientCommandSource> c) {
        Minecraft mc = c.getSource().getClient();
        ChunkPos cp = mc.player.chunkPosition();
        FloorDetector.Result r = checkChunk(mc, c.getSource().getLevel(), cp.x(), cp.z(), false);
        if (r == null) {
            c.getSource().sendFeedback(Component.literal("[FloorCheck] This chunk isn't checked (End, or empty chunk)."));
            return 0;
        }
        c.getSource().sendFeedback(Component.literal("[FloorCheck] Chunk [" + cp.x() + ", " + cp.z() + "]: " + r.describe())
                .withStyle(r.bad() ? ChatFormatting.RED : ChatFormatting.GREEN));
        return 1;
    }

    private static int list(CommandContext<FabricClientCommandSource> c, int page) {
        Minecraft mc = c.getSource().getClient();
        ChunkPos cp = mc.player.chunkPosition();
        List<FloorDetector.Result> all = log(mc, c.getSource().getLevel().dimension()).sortedFrom(cp.x(), cp.z());
        int per = 10, pages = Math.max(1, (all.size() + per - 1) / per);
        page = Math.min(page, pages);
        c.getSource().sendFeedback(Component.literal("[FloorCheck] " + all.size() + " bad chunk(s), nearest first (page "
                + page + "/" + pages + "):").withStyle(ChatFormatting.GOLD));
        for (int i = (page - 1) * per; i < Math.min(all.size(), page * per); i++) {
            c.getSource().sendFeedback(chunkLine(" ", all.get(i)));
        }
        return all.size();
    }
}
