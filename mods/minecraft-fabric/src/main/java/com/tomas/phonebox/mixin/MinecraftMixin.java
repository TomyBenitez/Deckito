package com.tomas.phonebox.mixin;

import com.tomas.phonebox.PhoneBoxClient;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Engancha el final de cada tick del cliente (sin Fabric API). */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "tick", at = @At("TAIL"))
    private void deckito$afterTick(CallbackInfo ci) {
        PhoneBoxClient.onTick((Minecraft) (Object) this);
    }
}
