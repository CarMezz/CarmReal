package com.carmreal.rainerosion;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraftforge.event.RegisterCommandsEvent;

public final class RainErosionCommands {
    private RainErosionCommands() {
    }

    public static void onRegisterCommands(final RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(
                Commands.literal("rainwind")
                        .then(Commands.literal("info")
                                .executes(ctx -> showInfo(ctx.getSource())))
                        .then(Commands.literal("profile")
                                .executes(ctx -> showProfile(ctx.getSource())))
                        .then(Commands.literal("surfaceSoil")
                                .executes(ctx -> querySurfaceSoil(ctx.getSource()))
                                .then(Commands.argument("enabled", BoolArgumentType.bool())
                                        .requires(RainErosionCommands::canEditSurfaceSoilRule)
                                        .executes(ctx -> setSurfaceSoil(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                        .then(Commands.literal("windwave")
                                .then(Commands.literal("status")
                                        .executes(ctx -> showWindWaveStatus(ctx.getSource())))
                                .then(Commands.literal("refresh")
                                        .requires(RainErosionCommands::canEditSurfaceSoilRule)
                                        .executes(ctx -> refreshWindWave(ctx.getSource())))
                                .then(Commands.literal("toggle")
                                        .requires(RainErosionCommands::canEditSurfaceSoilRule)
                                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                .executes(ctx -> toggleWindWave(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled"))))))
                        .then(Commands.literal("erosion")
                                .then(Commands.literal("stats")
                                        .executes(ctx -> showErosionStats(ctx.getSource())))
                                .then(Commands.literal("toggle")
                                        .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                .executes(ctx -> toggleErosion(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                                .then(Commands.literal("speed")
                                        .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                                        .then(Commands.argument("multiplier", DoubleArgumentType.doubleArg(0.1, 10.0))
                                                .executes(ctx -> setErosionSpeed(ctx.getSource(), DoubleArgumentType.getDouble(ctx, "multiplier")))))
                                .then(Commands.literal("radius")
                                        .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                                        .then(Commands.argument("blocks", IntegerArgumentType.integer(16, 128))
                                                .executes(ctx -> setErosionRadius(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "blocks"))))))
        );
    }

    private static int showInfo(final CommandSourceStack src) {
        ServerLevel level = src.getLevel();
        int x = (int) Math.floor(src.getPosition().x);
        int z = (int) Math.floor(src.getPosition().z);
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();

        MoistureField.SampleInfo info = MoistureField.inspectColumn(level.getSeed(), generator, level, randomState, x, z);
        float liveMoisture = DynamicWindShadowManager.sampleLiveMoisture(level, x, z);
        MoistureField.MoistureZone liveZone = MoistureField.classify(liveMoisture);
        String oceanText = info.distanceToOceanEastBlocks() >= 0
                ? info.distanceToOceanEastBlocks() + "m"
                : ">=" + (RainErosionConfig.sampleStep * RainErosionConfig.upwindFetchCells) + "m";

        src.sendSuccess(() -> Component.translatable(
                "command.rain_erosion.info",
                String.format("%.2f", info.groundMoisture()),
                String.format("%.2f", info.cloudMoisture()),
                info.zone().name(),
                info.terrainHeight(),
                oceanText,
                info.maxUpwindPeakAboveHere(),
                String.format("%.1f", MoistureField.VANILLA_CLOUD_SPEED_BLOCKS_PER_SEC),
                String.format("%.2f", liveMoisture),
                liveZone.name()
        ), false);
        return 1;
    }

    private static int showProfile(final CommandSourceStack src) {
        ServerLevel level = src.getLevel();
        int cx = (int) Math.floor(src.getPosition().x);
        int cz = (int) Math.floor(src.getPosition().z);
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        int seaLevel = generator.getSeaLevel();
        int step = Math.max(8, RainErosionConfig.sampleStep);

        StringBuilder symbols = new StringBuilder();
        StringBuilder heights = new StringBuilder();
        // Print East (+X, upwind) on the left -> West (-X, downwind) on the right so direction of cloud travel reads left-to-right!
        for (int i = 10; i >= -10; i--) {
            int wx = cx + i * step;
            int y = generator.getBaseHeight(wx, cz, Heightmap.Types.OCEAN_FLOOR_WG, level, randomState);
            float m = MoistureField.sampleMoisture(level.getSeed(), generator, level, randomState, wx, cz);
            char sym;
            if (i == 0) {
                sym = '*';
            } else if (y < seaLevel) {
                sym = '~';
            } else {
                sym = switch (MoistureField.classify(m)) {
                    case RAIN_SHADOW -> '_';
                    case SEMI_ARID -> '.';
                    case MODERATE -> '=';
                    case HUMID -> 'H';
                    case OROGRAPHIC_JUNGLE -> 'J';
                };
            }
            symbols.append(sym);
            int rel = Math.max(0, Math.min(9, (y - seaLevel) / 10));
            heights.append(y < seaLevel ? '~' : (char) ('0' + rel));
        }

        String symStr = symbols.toString();
        String hStr = heights.toString();
        src.sendSuccess(() -> Component.translatable("command.rain_erosion.profile", symStr, hStr), false);
        return 1;
    }

    private static int showErosionStats(final CommandSourceStack src) {
        ErosionSavedData data = ErosionSavedData.get(src.getLevel());
        src.sendSuccess(() -> Component.translatable(
                "command.rain_erosion.erosion.stats",
                RainErosionConfig.enableWaterErosion,
                data.getTrackedCount(),
                data.getTotalEroded(),
                String.format("%.2f", RainErosionConfig.erosionSpeedMultiplier),
                RainErosionConfig.erosionRadius,
                RainErosionConfig.erodeWood,
                RainErosionConfig.rainRunoffErosion
        ), false);
        return 1;
    }

    private static int toggleErosion(final CommandSourceStack src, final boolean enabled) {
        RainErosionConfig.enableWaterErosion = enabled;
        src.sendSuccess(() -> Component.translatable("command.rain_erosion.erosion.toggle", enabled), true);
        return 1;
    }

    private static int setErosionSpeed(final CommandSourceStack src, final double multiplier) {
        RainErosionConfig.erosionSpeedMultiplier = multiplier;
        src.sendSuccess(() -> Component.translatable("command.rain_erosion.erosion.speed", String.format("%.2f", multiplier)), true);
        return 1;
    }

    private static boolean canEditSurfaceSoilRule(final CommandSourceStack src) {
        MinecraftServer server = src.getServer();
        if (server == null) {
            return false;
        }
        if (server.isDedicatedServer()) {
            // On servers: only admins (op level 3+ / COMMANDS_ADMIN).
            return Commands.hasPermission(Commands.LEVEL_ADMINS).test(src);
        }
        // In singleplayer (even with cheats OFF): allow the world owner.
        ServerPlayer player = src.getPlayer();
        if (player != null && server.isSingleplayerOwner(player.nameAndId())) {
            return true;
        }
        return Commands.hasPermission(Commands.LEVEL_ADMINS).test(src);
    }

    private static int querySurfaceSoil(final CommandSourceStack src) {
        boolean value = src.getLevel().getGameRules().get(RainErosionMod.MODIFY_SURFACE_SOIL.get());
        src.sendSuccess(() -> Component.translatable("command.rain_erosion.surface_soil.query", value), false);
        return value ? 1 : 0;
    }

    private static int setSurfaceSoil(final CommandSourceStack src, final boolean enabled) {
        GameRule<Boolean> rule = RainErosionMod.MODIFY_SURFACE_SOIL.get();
        src.getLevel().getGameRules().set(rule, enabled, src.getServer());
        src.sendSuccess(() -> Component.translatable("command.rain_erosion.surface_soil.set", enabled), true);
        return enabled ? 1 : 0;
    }

    private static int showWindWaveStatus(final CommandSourceStack src) {
        int active = DynamicWindShadowManager.getActiveWaveCount(src.getLevel());
        src.sendSuccess(() -> Component.translatable(
                "command.rain_erosion.windwave.status",
                RainErosionConfig.enableDynamicWindBarriers,
                active,
                RainErosionConfig.dynamicWindRange,
                RainErosionConfig.minPlayerBarrierHeight,
                RainErosionConfig.dynamicWindIntervalTicks
        ), false);
        return 1;
    }

    private static int refreshWindWave(final CommandSourceStack src) {
        int x = (int) Math.floor(src.getPosition().x);
        int z = (int) Math.floor(src.getPosition().z);
        DynamicWindShadowManager.triggerWaveAt(src.getLevel(), x, z);
        src.sendSuccess(() -> Component.translatable("command.rain_erosion.windwave.refresh", x, z), true);
        return 1;
    }

    private static int toggleWindWave(final CommandSourceStack src, final boolean enabled) {
        RainErosionConfig.enableDynamicWindBarriers = enabled;
        src.sendSuccess(() -> Component.translatable("command.rain_erosion.windwave.toggle", enabled), true);
        return 1;
    }

    private static int setErosionRadius(final CommandSourceStack src, final int blocks) {
        RainErosionConfig.erosionRadius = blocks;
        src.sendSuccess(() -> Component.translatable("command.rain_erosion.erosion.radius", blocks), true);
        return 1;
    }
}
