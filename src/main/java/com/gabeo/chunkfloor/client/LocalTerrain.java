package com.gabeo.chunkfloor.client;

import com.gabeo.chunkfloor.FloorPlan;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

/**
 * A private copy of vanilla's terrain generator, built from the world seed on the client. With the right
 * seed it produces the same underground stone, caves and water/lava pockets the server originally made.
 */
final class LocalTerrain {
    private static HolderLookup.Provider lookup;

    private final NoiseBasedChunkGenerator generator;
    private final RandomState randomState;
    private final LevelHeightAccessor height;

    private LocalTerrain(NoiseBasedChunkGenerator generator, RandomState randomState, LevelHeightAccessor height) {
        this.generator = generator;
        this.randomState = randomState;
        this.height = height;
    }

    /** Returns null for dimensions without a vanilla noise generator (the End, modded dimensions). */
    static synchronized LocalTerrain create(ResourceKey<Level> dim, long seed, int minY, int height) {
        ResourceKey<NoiseGeneratorSettings> key;
        if (Level.OVERWORLD.equals(dim)) key = NoiseGeneratorSettings.OVERWORLD;
        else if (Level.NETHER.equals(dim)) key = NoiseGeneratorSettings.NETHER;
        else return null;
        if (lookup == null) lookup = VanillaRegistries.createWorldLookup();
        Holder<NoiseGeneratorSettings> settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key);
        RandomState rs = RandomState.create(lookup.lookupOrThrow(Registries.NOISE), seed, settings.value());
        NoiseBasedChunkGenerator gen = new NoiseBasedChunkGenerator(new FixedBiomeSource(null), settings);
        return new LocalTerrain(gen, rs, LevelHeightAccessor.create(minY, height));
    }

    FloorPlan.ColumnSource columns() {
        return (x, z) -> generator.getBaseColumn(x, z, height, randomState);
    }
}
