package com.tomas.phonebox.mixin;

import com.tomas.phonebox.PhoneBoxClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Final de cada cuadro del juego: ahí se dibuja el jugador para el celular (fluido, no a 20 Hz). */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    @Inject(method = "render", at = @At("TAIL"))
    private void deckito$afterRender(CallbackInfo ci) {
        PhoneBoxClient.onFrame(Minecraft.getInstance());
    }
}
