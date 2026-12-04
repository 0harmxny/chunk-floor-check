package com.gabeo.chunkfloor;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import net.fabricmc.loader.api.FabricLoader;

/** Simple properties-file config stored at config/chunkfloorcheck.properties. */
public final class FloorConfig {
    /** Blocks strictly below this Y are checked (default 12 -> checks floor..11). */
    public static int checkBelowY = 12;
    /** Repairs never place blocks above this Y (inclusive). Default 6. */
    public static int repairMaxY = 6;
    /** Client OP repair: commands sent per client tick (20 ticks per second). */
    public static int clientOpCommandsPerTick = 10;
    /** A chunk is flagged if at least this many of its 256 columns are pure air from the floor up to checkBelowY. */
    public static int voidColumnThreshold = 16;
    /** A chunk is flagged if at least this many columns are missing bedrock on the floor layer. */
    public static int missingBedrockThreshold = 128;

    /** Client: automatically check every chunk the client receives. */
    public static boolean clientAutoCheck = true;
    /** Client: print a chat alert whenever a new bad chunk is found. */
    public static boolean clientChatAlerts = true;
    /** Client: chunks checked per client tick. */
    public static int clientChunksPerTick = 8;

    /** Server: automatically check chunks as the server loads them. */
    public static boolean serverAutoCheck = true;
    /** Server: automatically repair bad chunks as soon as they are found. */
    public static boolean serverAutoRepair = false;
    /** Server: chunks scanned per server tick during /floorfix jobs. */
    public static int serverScanPerTick = 4;
    /** Server: chunks repaired per server tick. */
    public static int serverRepairPerTick = 1;

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("chunkfloorcheck.properties");
    }

    public static void load() {
        Path f = file();
        Properties p = new Properties();
        if (Files.exists(f)) {
            try (Reader r = Files.newBufferedReader(f)) {
                p.load(r);
            } catch (IOException e) {
                ChunkFloorMod.LOG.warn("Could not read {}", f, e);
            }
        }
        checkBelowY = i(p, "checkBelowY", checkBelowY);
        repairMaxY = i(p, "repairMaxY", repairMaxY);
        clientOpCommandsPerTick = Math.max(1, Math.min(50, i(p, "opCommandsPerTick", clientOpCommandsPerTick)));
        voidColumnThreshold = i(p, "voidColumnThreshold", voidColumnThreshold);
        missingBedrockThreshold = i(p, "missingBedrockThreshold", missingBedrockThreshold);
        clientAutoCheck = b(p, "clientAutoCheck", clientAutoCheck);
        clientChatAlerts = b(p, "clientChatAlerts", clientChatAlerts);
        clientChunksPerTick = Math.max(1, i(p, "clientChunksPerTick", clientChunksPerTick));
        serverAutoCheck = b(p, "serverAutoCheck", serverAutoCheck);
        serverAutoRepair = b(p, "serverAutoRepair", serverAutoRepair);
        serverScanPerTick = Math.max(1, i(p, "serverScanPerTick", serverScanPerTick));
        serverRepairPerTick = Math.max(1, i(p, "serverRepairPerTick", serverRepairPerTick));
        save();
    }

    public static void save() {
        Properties p = new Properties();
        p.setProperty("checkBelowY", String.valueOf(checkBelowY));
        p.setProperty("repairMaxY", String.valueOf(repairMaxY));
        p.setProperty("opCommandsPerTick", String.valueOf(clientOpCommandsPerTick));
        p.setProperty("voidColumnThreshold", String.valueOf(voidColumnThreshold));
        p.setProperty("missingBedrockThreshold", String.valueOf(missingBedrockThreshold));
        p.setProperty("clientAutoCheck", String.valueOf(clientAutoCheck));
        p.setProperty("clientChatAlerts", String.valueOf(clientChatAlerts));
        p.setProperty("clientChunksPerTick", String.valueOf(clientChunksPerTick));
        p.setProperty("serverAutoCheck", String.valueOf(serverAutoCheck));
        p.setProperty("serverAutoRepair", String.valueOf(serverAutoRepair));
        p.setProperty("serverScanPerTick", String.valueOf(serverScanPerTick));
        p.setProperty("serverRepairPerTick", String.valueOf(serverRepairPerTick));
        try {
            Files.createDirectories(file().getParent());
            try (Writer w = Files.newBufferedWriter(file())) {
                p.store(w, "Chunk Floor Check settings. checkBelowY=12 means blocks from the world floor up to Y 11 are checked.");
            }
        } catch (IOException e) {
            ChunkFloorMod.LOG.warn("Could not save config", e);
        }
    }

    private static int i(Properties p, String k, int d) {
        try {
            return Integer.parseInt(p.getProperty(k, String.valueOf(d)).trim());
        } catch (NumberFormatException e) {
            return d;
        }
    }

    private static boolean b(Properties p, String k, boolean d) {
        return Boolean.parseBoolean(p.getProperty(k, String.valueOf(d)).trim());
    }

    private FloorConfig() {}
}
