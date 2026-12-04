package com.gabeo.chunkfloor;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.ChunkPos;

/**
 * Persistent list of bad chunks for one dimension. Stored as a small text file so results from
 * earlier sessions ("previously loaded chunks") are kept.
 */
public final class FloorLog {
    private final Path file;
    private final Long2ObjectOpenHashMap<FloorDetector.Result> bad = new Long2ObjectOpenHashMap<>();
    private boolean dirty;

    public FloorLog(Path file) {
        this.file = file;
        load();
    }

    /** Records a result. Returns true if this chunk is newly flagged (it was not already in the log). */
    public synchronized boolean record(FloorDetector.Result r) {
        long key = ChunkPos.pack(r.chunkX(), r.chunkZ());
        if (r.bad()) {
            boolean isNew = !bad.containsKey(key);
            bad.put(key, r);
            dirty = true;
            return isNew;
        } else if (bad.remove(key) != null) {
            dirty = true;
        }
        return false;
    }

    public synchronized void remove(int cx, int cz) {
        if (bad.remove(ChunkPos.pack(cx, cz)) != null) dirty = true;
    }

    public synchronized boolean contains(int cx, int cz) {
        return bad.containsKey(ChunkPos.pack(cx, cz));
    }

    public synchronized int size() {
        return bad.size();
    }

    public synchronized void clear() {
        bad.clear();
        dirty = true;
    }

    /** Bad chunks sorted by distance from the given chunk. */
    public synchronized List<FloorDetector.Result> sortedFrom(int cx, int cz) {
        List<FloorDetector.Result> list = new ArrayList<>(bad.values());
        list.sort(Comparator.comparingLong(r -> {
            long dx = r.chunkX() - cx, dz = r.chunkZ() - cz;
            return dx * dx + dz * dz;
        }));
        return list;
    }

    public synchronized List<FloorDetector.Result> all() {
        return new ArrayList<>(bad.values());
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            for (String line : Files.readAllLines(file)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split(",");
                if (p.length < 8) continue;
                try {
                    FloorDetector.Result r = new FloorDetector.Result(
                            Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                            Integer.parseInt(p[3]), Integer.parseInt(p[4]), Integer.parseInt(p[5]),
                            Integer.parseInt(p[6]), Long.parseLong(p[7]));
                    if (r.bad()) bad.put(ChunkPos.pack(r.chunkX(), r.chunkZ()), r);
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (IOException e) {
            ChunkFloorMod.LOG.warn("Could not read {}", file, e);
        }
    }

    public synchronized void saveIfDirty() {
        if (!dirty) return;
        dirty = false;
        try {
            Files.createDirectories(file.getParent());
            try (BufferedWriter w = Files.newBufferedWriter(file)) {
                w.write("# chunkX,chunkZ,flags,voidSections,voidColumns,missingBedrock,voidSectionMask,checkedAtMillis");
                w.newLine();
                w.write("# block coords: X = chunkX*16 .. chunkX*16+15, Z = chunkZ*16 .. chunkZ*16+15");
                w.newLine();
                for (FloorDetector.Result r : bad.values()) {
                    w.write(r.chunkX() + "," + r.chunkZ() + "," + r.flags() + "," + r.voidSections() + ","
                            + r.voidColumns() + "," + r.missingBedrock() + "," + r.voidSectionMask() + ","
                            + r.checkedAt());
                    w.newLine();
                }
            }
        } catch (IOException e) {
            ChunkFloorMod.LOG.warn("Could not write {}", file, e);
        }
    }

    public static String safeName(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
