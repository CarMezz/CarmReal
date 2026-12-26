package com.carmreal.rainerosion;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.logging.LogUtils;
import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.gamerules.GameRuleCategory;
import net.minecraft.world.level.gamerules.GameRuleType;
import net.minecraft.world.level.gamerules.GameRuleTypeVisitor;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.RegistryObject;
import org.slf4j.Logger;

@Mod(RainErosionMod.MODID)
public final class RainErosionMod {
    public static final String MODID = "rain_erosion";
    public static final Logger LOGGER = LogUtils.getLogger();

    public static final DeferredRegister<MapCodec<? extends Feature>> FEATURE_TYPES =
            DeferredRegister.create(Registries.FEATURE_TYPE, MODID);

    public static final DeferredRegister<GameRule<?>> GAME_RULES =
            DeferredRegister.create(Registries.GAME_RULE, MODID);

    public static final RegistryObject<MapCodec<OrographicVegetationFeature>> OROGRAPHIC_VEGETATION =
            FEATURE_TYPES.register("orographic_vegetation", () -> OrographicVegetationFeature.CODEC);

    public static final RegistryObject<GameRule<Boolean>> MODIFY_SURFACE_SOIL =
            GAME_RULES.register("modify_surface_soil", () -> new GameRule<>(
                    GameRuleCategory.MISC,
                    GameRuleType.BOOL,
                    BoolArgumentType.bool(),
                    GameRuleTypeVisitor::visitBoolean,
                    Codec.BOOL,
                    b -> b ? 1 : 0,
                    false,
                    FeatureFlagSet.of()
            ));

    public RainErosionMod(final FMLJavaModLoadingContext context) {
        var modBusGroup = context.getModBusGroup();

        FEATURE_TYPES.register(modBusGroup);
        GAME_RULES.register(modBusGroup);
        FMLCommonSetupEvent.getBus(modBusGroup).addListener(this::commonSetup);

        // Forge gameplay & command event buses (EventBus 7).
        RegisterCommandsEvent.BUS.addListener(RainErosionCommands::onRegisterCommands);
        TickEvent.LevelTickEvent.Post.BUS.addListener(WaterErosionManager::onLevelTickPost);
        TickEvent.LevelTickEvent.Post.BUS.addListener(DynamicWindShadowManager::onLevelTickPost);
        LevelEvent.Unload.BUS.addListener(WaterErosionManager::onLevelUnload);
        LevelEvent.Unload.BUS.addListener(DynamicWindShadowManager::onLevelUnload);
        BlockEvent.NeighborNotifyEvent.BUS.addListener(WaterErosionManager::onNeighborNotify);
        BlockEvent.EntityPlaceEvent.BUS.addListener(DynamicWindShadowManager::onBlockPlaced);
        BlockEvent.BreakEvent.BUS.addListener(WaterErosionManager::onBlockBreak);
        BlockEvent.BreakEvent.BUS.addListener(DynamicWindShadowManager::onBlockBroken);

        context.registerConfig(ModConfig.Type.COMMON, RainErosionConfig.SPEC);
    }

    private void commonSetup(final FMLCommonSetupEvent event) {
        LOGGER.info(
                "Rain & Erosion initialized — cloud drift: West (-X) @ {} blocks/s, wind origin: East (+X), water erosion: {}",
                MoistureField.VANILLA_CLOUD_SPEED_BLOCKS_PER_SEC,
                RainErosionConfig.enableWaterErosion
        );
    }
}
