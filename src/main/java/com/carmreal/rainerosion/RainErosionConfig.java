package com.carmreal.rainerosion;

import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.eventbus.api.listener.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.config.ModConfigEvent;

@Mod.EventBusSubscriber(modid = RainErosionMod.MODID, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class RainErosionConfig {
    private static final ForgeConfigSpec.Builder BUILDER = new ForgeConfigSpec.Builder();

    // --- Part 1: Orographic Cloud-Moisture Rain-Shadow Worldgen ---
    private static final ForgeConfigSpec.BooleanValue ENABLE_OROGRAPHIC_VEGETATION;
    private static final ForgeConfigSpec.IntValue SAMPLE_STEP;
    private static final ForgeConfigSpec.IntValue UPWIND_FETCH_CELLS;
    private static final ForgeConfigSpec.DoubleValue OCEAN_EVAP_RATE;
    private static final ForgeConfigSpec.DoubleValue BASE_INLAND_RAIN_LOSS;
    private static final ForgeConfigSpec.DoubleValue OROGRAPHIC_LOSS_PER_BLOCK;
    private static final ForgeConfigSpec.DoubleValue LATERAL_DIFFUSION;
    private static final ForgeConfigSpec.DoubleValue CONTINENTAL_BASE_MOISTURE;
    private static final ForgeConfigSpec.DoubleValue ARID_THRESHOLD;
    private static final ForgeConfigSpec.DoubleValue SEMI_ARID_THRESHOLD;
    private static final ForgeConfigSpec.DoubleValue HUMID_THRESHOLD;
    private static final ForgeConfigSpec.DoubleValue JUNGLE_THRESHOLD;

    // --- Part 1b: Dynamic Live Wind-Barrier Adaptation (/tick-aware) ---
    private static final ForgeConfigSpec.BooleanValue ENABLE_DYNAMIC_WIND_BARRIERS;
    private static final ForgeConfigSpec.IntValue MIN_PLAYER_BARRIER_HEIGHT;
    private static final ForgeConfigSpec.IntValue DYNAMIC_WIND_RANGE;
    private static final ForgeConfigSpec.IntValue DYNAMIC_WIND_INTERVAL_TICKS;
    private static final ForgeConfigSpec.DoubleValue DYNAMIC_ADAPTATION_CHANCE;
    private static final ForgeConfigSpec.BooleanValue ENABLE_TRUE_WEATHER_RAIN_SHADOW;
    private static final ForgeConfigSpec.BooleanValue ENABLE_WIND_PARTICLES;

    // --- Part 2: Permanent Flowing-Water Erosion ---
    private static final ForgeConfigSpec.BooleanValue ENABLE_WATER_EROSION;
    private static final ForgeConfigSpec.IntValue EROSION_INTERVAL_TICKS;
    private static final ForgeConfigSpec.IntValue EROSION_CHECKS_PER_PLAYER;
    private static final ForgeConfigSpec.IntValue EROSION_RADIUS;
    private static final ForgeConfigSpec.DoubleValue EROSION_SPEED_MULTIPLIER;
    private static final ForgeConfigSpec.BooleanValue ERODE_WOOD;
    private static final ForgeConfigSpec.BooleanValue RAIN_RUNOFF_EROSION;
    private static final ForgeConfigSpec.BooleanValue ENABLE_SEDIMENTATION;
    private static final ForgeConfigSpec.DoubleValue SEDIMENT_DEPOSIT_CHANCE;
    private static final ForgeConfigSpec.BooleanValue ENABLE_ROOT_STABILIZATION;
    private static final ForgeConfigSpec.BooleanValue ENABLE_LANDSLIDES;
    private static final ForgeConfigSpec.IntValue MAX_LANDSLIDES_PER_BURST;
    private static final ForgeConfigSpec.BooleanValue ENABLE_MUD_LIFECYCLE;
    private static final ForgeConfigSpec.BooleanValue DROP_ERODED_BLOCKS;
    private static final ForgeConfigSpec.BooleanValue DROP_ERODED_PLANTS;
    private static final ForgeConfigSpec.BooleanValue SHOW_CRACKS_AND_PARTICLES;
    private static final ForgeConfigSpec.IntValue MIN_EROSION_Y;

    static {
        BUILDER.comment("Orographic cloud-moisture world generation (aligned with vanilla cloud drift: West / -X, wind from East / +X)")
                .push("orographic_rain_shadow");

        ENABLE_OROGRAPHIC_VEGETATION = BUILDER
                .comment("Enable moisture-driven vegetation generation without altering vanilla biomes.")
                .define("enableOrographicVegetation", true);

        SAMPLE_STEP = BUILDER
                .comment("Horizontal cell size in blocks for the cloud-moisture simulation (vanilla clouds are 12x12 blocks per pixel).")
                .defineInRange("sampleStep", 8, 4, 16);

        UPWIND_FETCH_CELLS = BUILDER
                .comment("How many cells East (+X) upwind to trace before each tile so rain shadows & ocean fetch are seamless.")
                .defineInRange("upwindFetchCells", 64, 16, 128);

        OCEAN_EVAP_RATE = BUILDER
                .comment("Moisture gained per simulation cell while a cloud travels over ocean/water.")
                .defineInRange("oceanEvapRate", 0.14, 0.02, 1.0);

        BASE_INLAND_RAIN_LOSS = BUILDER
                .comment("Moisture lost per simulation cell as a cloud travels over flat land.")
                .defineInRange("baseInlandRainLoss", 0.008, 0.001, 0.25);

        OROGRAPHIC_LOSS_PER_BLOCK = BUILDER
                .comment("Extra moisture dumped per block of terrain elevation climb on East-facing windward mountain slopes.")
                .defineInRange("orographicLossPerBlock", 0.024, 0.005, 0.25);

        LATERAL_DIFFUSION = BUILDER
                .comment("Cross-wind (North-South) moisture diffusion allowing rain to leak through mountain gaps/passes.")
                .defineInRange("lateralDiffusion", 0.22, 0.0, 0.6);

        CONTINENTAL_BASE_MOISTURE = BUILDER
                .comment("Starting cloud moisture at the far upwind boundary if no ocean lies inside the fetch distance.")
                .defineInRange("continentalBaseMoisture", 0.68, 0.0, 1.0);

        ARID_THRESHOLD = BUILDER
                .comment("Columns below this moisture [0..1] are rain shadows: trees/lush flora removed, sparse dry grass/dead bushes added.")
                .defineInRange("aridThreshold", 0.20, 0.02, 0.5);

        SEMI_ARID_THRESHOLD = BUILDER
                .comment("Columns below this moisture [0..1] have thinned grass and rare trees.")
                .defineInRange("semiAridThreshold", 0.38, 0.10, 0.7);

        HUMID_THRESHOLD = BUILDER
                .comment("Columns above this moisture [0..1] gain denser undergrowth, flowers, ferns, vines, and extra trees.")
                .defineInRange("humidThreshold", 0.62, 0.35, 0.9);

        JUNGLE_THRESHOLD = BUILDER
                .comment("Columns above this moisture [0..1] receive dense windward orographic jungle/lush growth.")
                .defineInRange("jungleThreshold", 0.78, 0.5, 1.0);

        // Surface soil modification is controlled per-world via gamerule rain_erosion:modify_surface_soil (default false).

        ENABLE_DYNAMIC_WIND_BARRIERS = BUILDER
                .comment("Adapt vegetation over time when players build tall wind barriers or carve mountain gaps (respects /tick rate and /tick freeze).")
                .define("enableDynamicWindBarriers", true);

        MIN_PLAYER_BARRIER_HEIGHT = BUILDER
                .comment("Minimum terrain/masonry height change in blocks (ignoring trees, leaves, and wood) that triggers a dynamic downwind adaptation wave.")
                .defineInRange("minPlayerBarrierHeight", 8, 2, 32);

        DYNAMIC_WIND_RANGE = BUILDER
                .comment("How many blocks West (-X) a player-built barrier casts its live moisture wave.")
                .defineInRange("dynamicWindRange", 96, 24, 192);

        DYNAMIC_WIND_INTERVAL_TICKS = BUILDER
                .comment("Server ticks between dynamic wind-wave steps (controlled by /tick rate and paused by /tick freeze).")
                .defineInRange("dynamicWindIntervalTicks", 6, 1, 100);

        DYNAMIC_ADAPTATION_CHANCE = BUILDER
                .comment("Per-pass probability that a column touched by the live wind wave updates its vegetation.")
                .defineInRange("dynamicAdaptationChance", 0.45, 0.05, 1.0);

        ENABLE_TRUE_WEATHER_RAIN_SHADOW = BUILDER
                .comment("Suppress actual rain/snow rendering, rain splashes, cauldron filling, farmland rain hydration, and snow accumulation inside strong rain shadows.")
                .define("enableTrueWeatherRainShadow", true);

        ENABLE_WIND_PARTICLES = BUILDER
                .comment("Spawn subtle ambient particles drifting West (-X): desert dust in rain shadows, mist on wet windward slopes/waterfalls, and wind-bent campfire smoke.")
                .define("enableWindParticles", true);

        BUILDER.pop();

        BUILDER.comment("Permanent flowing-water erosion (dense stone/brick/deepslate/obsidian blocks always resist erosion)")
                .push("water_erosion");

        ENABLE_WATER_EROSION = BUILDER
                .comment("Enable real-time permanent erosion of soft soils by flowing water.")
                .define("enableWaterErosion", true);

        EROSION_INTERVAL_TICKS = BUILDER
                .comment("Ticks between erosion processing bursts (20 ticks = 1 second).")
                .defineInRange("erosionIntervalTicks", 10, 1, 100);

        EROSION_CHECKS_PER_PLAYER = BUILDER
                .comment("Maximum active water checks sampled per player each erosion interval.")
                .defineInRange("erosionChecksPerPlayer", 140, 16, 1024);

        EROSION_RADIUS = BUILDER
                .comment("Horizontal radius in blocks around each player sampled for flowing water and streams.")
                .defineInRange("erosionRadius", 48, 16, 128);

        EROSION_SPEED_MULTIPLIER = BUILDER
                .comment("Multiplier applied to erosion wear speed.")
                .defineInRange("erosionSpeedMultiplier", 1.0, 0.1, 10.0);

        ERODE_WOOD = BUILDER
                .comment("Allow flowing water to slowly rot/break wooden bridges, planks, fences, and logs (much slower than soil).")
                .define("erodeWood", true);

        RAIN_RUNOFF_EROSION = BUILDER
                .comment("Combine with cloud-moisture map: during rain, exposed steep soft soils on humid windward slopes slowly weather while dry rain-shadow areas stay untouched.")
                .define("rainRunoffErosion", true);

        ENABLE_SEDIMENTATION = BUILDER
                .comment("Deposit eroded sand/gravel/mud/clay downstream where flowing water slows down, forming sandbars and riverbanks.")
                .define("enableSedimentation", true);

        SEDIMENT_DEPOSIT_CHANCE = BUILDER
                .comment("Probability that an eroded sediment packet settles when it reaches slow/shallow water.")
                .defineInRange("sedimentDepositChance", 0.45, 0.05, 1.0);

        ENABLE_ROOT_STABILIZATION = BUILDER
                .comment("Roots, logs, mangrove roots, bamboo, sugar cane, and turf slow soil erosion; bare dry rain-shadow soil erodes faster.")
                .define("enableRootStabilization", true);

        ENABLE_LANDSLIDES = BUILDER
                .comment("Undercut or rain-soaked steep soft slopes can slump downward unless supported by dense retaining walls (stone/bricks/deepslate).")
                .define("enableLandslides", true);

        MAX_LANDSLIDES_PER_BURST = BUILDER
                .comment("Maximum number of blocks that can slump per erosion interval to prevent lag spikes.")
                .defineInRange("maxLandslidesPerBurst", 6, 1, 32);

        ENABLE_MUD_LIFECYCLE = BUILDER
                .comment("Dirt beside water/during heavy rain softens into mud; mud in dry rain shadows dries into packed mud.")
                .define("enableMudLifecycle", true);

        DROP_ERODED_BLOCKS = BUILDER
                .comment("Drop item entities when bulk soil blocks (dirt/sand/gravel) erode away. False prevents lag near large waterfalls.")
                .define("dropErodedBlocks", false);

        DROP_ERODED_PLANTS = BUILDER
                .comment("Drop item entities when fragile plants (grass/flowers/dead bushes) are washed away by flowing water.")
                .define("dropErodedPlants", true);

        SHOW_CRACKS_AND_PARTICLES = BUILDER
                .comment("Show block break crack overlays, splash/block particles, and muffled break sounds during erosion.")
                .define("showCracksAndParticles", true);

        MIN_EROSION_Y = BUILDER
                .comment("Minimum Y level that water erosion is allowed to carve down to.")
                .defineInRange("minErosionY", -58, -64, 320);

        BUILDER.pop();
    }

    public static final ForgeConfigSpec SPEC = BUILDER.build();

    public static boolean enableOrographicVegetation = true;
    public static int sampleStep = 8;
    public static int upwindFetchCells = 64;
    public static double oceanEvapRate = 0.14;
    public static double baseInlandRainLoss = 0.008;
    public static double orographicLossPerBlock = 0.024;
    public static double lateralDiffusion = 0.22;
    public static double continentalBaseMoisture = 0.68;
    public static double aridThreshold = 0.20;
    public static double semiAridThreshold = 0.38;
    public static double humidThreshold = 0.62;
    public static double jungleThreshold = 0.78;
    public static boolean enableDynamicWindBarriers = true;
    public static int minPlayerBarrierHeight = 8;
    public static int dynamicWindRange = 96;
    public static int dynamicWindIntervalTicks = 6;
    public static double dynamicAdaptationChance = 0.45;
    public static boolean enableTrueWeatherRainShadow = true;
    public static boolean enableWindParticles = true;

    public static boolean enableWaterErosion = true;
    public static int erosionIntervalTicks = 10;
    public static int erosionChecksPerPlayer = 140;
    public static int erosionRadius = 48;
    public static double erosionSpeedMultiplier = 1.0;
    public static boolean erodeWood = true;
    public static boolean rainRunoffErosion = true;
    public static boolean enableSedimentation = true;
    public static double sedimentDepositChance = 0.45;
    public static boolean enableRootStabilization = true;
    public static boolean enableLandslides = true;
    public static int maxLandslidesPerBurst = 6;
    public static boolean enableMudLifecycle = true;
    public static boolean dropErodedBlocks = false;
    public static boolean dropErodedPlants = true;
    public static boolean showCracksAndParticles = true;
    public static int minErosionY = -58;

    private RainErosionConfig() {
    }

    @SubscribeEvent
    static void onLoad(final ModConfigEvent event) {
        enableOrographicVegetation = ENABLE_OROGRAPHIC_VEGETATION.get();
        sampleStep = SAMPLE_STEP.get();
        upwindFetchCells = UPWIND_FETCH_CELLS.get();
        oceanEvapRate = OCEAN_EVAP_RATE.get();
        baseInlandRainLoss = BASE_INLAND_RAIN_LOSS.get();
        orographicLossPerBlock = OROGRAPHIC_LOSS_PER_BLOCK.get();
        lateralDiffusion = LATERAL_DIFFUSION.get();
        continentalBaseMoisture = CONTINENTAL_BASE_MOISTURE.get();
        aridThreshold = ARID_THRESHOLD.get();
        semiAridThreshold = Math.max(aridThreshold + 0.05, SEMI_ARID_THRESHOLD.get());
        humidThreshold = Math.max(semiAridThreshold + 0.05, HUMID_THRESHOLD.get());
        jungleThreshold = Math.max(humidThreshold + 0.05, JUNGLE_THRESHOLD.get());
        enableDynamicWindBarriers = ENABLE_DYNAMIC_WIND_BARRIERS.get();
        minPlayerBarrierHeight = MIN_PLAYER_BARRIER_HEIGHT.get();
        dynamicWindRange = DYNAMIC_WIND_RANGE.get();
        dynamicWindIntervalTicks = DYNAMIC_WIND_INTERVAL_TICKS.get();
        dynamicAdaptationChance = DYNAMIC_ADAPTATION_CHANCE.get();
        enableTrueWeatherRainShadow = ENABLE_TRUE_WEATHER_RAIN_SHADOW.get();
        enableWindParticles = ENABLE_WIND_PARTICLES.get();

        enableWaterErosion = ENABLE_WATER_EROSION.get();
        erosionIntervalTicks = EROSION_INTERVAL_TICKS.get();
        erosionChecksPerPlayer = EROSION_CHECKS_PER_PLAYER.get();
        erosionRadius = EROSION_RADIUS.get();
        erosionSpeedMultiplier = EROSION_SPEED_MULTIPLIER.get();
        erodeWood = ERODE_WOOD.get();
        rainRunoffErosion = RAIN_RUNOFF_EROSION.get();
        enableSedimentation = ENABLE_SEDIMENTATION.get();
        sedimentDepositChance = SEDIMENT_DEPOSIT_CHANCE.get();
        enableRootStabilization = ENABLE_ROOT_STABILIZATION.get();
        enableLandslides = ENABLE_LANDSLIDES.get();
        maxLandslidesPerBurst = MAX_LANDSLIDES_PER_BURST.get();
        enableMudLifecycle = ENABLE_MUD_LIFECYCLE.get();
        dropErodedBlocks = DROP_ERODED_BLOCKS.get();
        dropErodedPlants = DROP_ERODED_PLANTS.get();
        showCracksAndParticles = SHOW_CRACKS_AND_PARTICLES.get();
        minErosionY = MIN_EROSION_Y.get();

        MoistureField.clearCache();
        WeatherShadowHelper.clearCaches();
    }
}
