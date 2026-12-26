package com.carmreal.rainerosion.mixin;

import com.carmreal.rainerosion.WeatherShadowHelper;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientLevel.class)
public abstract class ClientLevelWeatherMixin {
    @Inject(method = "getPrecipitationAt", at = @At("RETURN"), cancellable = true)
    private void rainErosion$suppressClientRainInShadow(final BlockPos pos, final CallbackInfoReturnable<Biome.Precipitation> cir) {
        if (cir.getReturnValue() != Biome.Precipitation.NONE) {
            ClientLevel self = (ClientLevel) (Object) this;
            if (WeatherShadowHelper.isInRainShadowClient(self, pos.getX(), pos.getZ())) {
                cir.setReturnValue(Biome.Precipitation.NONE);
            }
        }
    }
}
