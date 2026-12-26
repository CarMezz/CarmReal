package com.carmreal.rainerosion.mixin;

import com.carmreal.rainerosion.WeatherShadowHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Level.class)
public abstract class LevelWeatherMixin {
    @Inject(method = "precipitationAt", at = @At("RETURN"), cancellable = true)
    private void rainErosion$suppressRainShadowPrecipitation(final BlockPos pos, final CallbackInfoReturnable<Biome.Precipitation> cir) {
        if (cir.getReturnValue() != Biome.Precipitation.NONE && (Object) this instanceof ServerLevel sl) {
            if (WeatherShadowHelper.isInRainShadowServer(sl, pos.getX(), pos.getZ())) {
                cir.setReturnValue(Biome.Precipitation.NONE);
            }
        }
    }
}
