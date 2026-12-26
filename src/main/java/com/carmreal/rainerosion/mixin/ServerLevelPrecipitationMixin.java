package com.carmreal.rainerosion.mixin;

import com.carmreal.rainerosion.WeatherShadowHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ServerLevel.class)
public abstract class ServerLevelPrecipitationMixin {
    @Redirect(
            method = "tickPrecipitation",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/biome/Biome;shouldSnow(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;)Z"
            )
    )
    private boolean rainErosion$suppressSnowInShadow(final Biome biome, final LevelReader level, final BlockPos pos) {
        if (level instanceof ServerLevel sl && WeatherShadowHelper.isInRainShadowServer(sl, pos.getX(), pos.getZ())) {
            return false;
        }
        return biome.shouldSnow(level, pos);
    }

    @Redirect(
            method = "tickPrecipitation",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/biome/Biome;getPrecipitationAt(Lnet/minecraft/core/BlockPos;I)Lnet/minecraft/world/level/biome/Biome$Precipitation;"
            )
    )
    private Biome.Precipitation rainErosion$suppressCauldronRainInShadow(final Biome biome, final BlockPos pos, final int seaLevel) {
        ServerLevel self = (ServerLevel) (Object) this;
        if (WeatherShadowHelper.isInRainShadowServer(self, pos.getX(), pos.getZ())) {
            return Biome.Precipitation.NONE;
        }
        return biome.getPrecipitationAt(pos, seaLevel);
    }
}
