package com.tomas.phonebox;

import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Quaternionf;
import org.joml.Vector4f;

/**
 * Dibuja al jugador como lo muestra el inventario (mismo pipeline que {@code GuiEntityRenderer}),
 * con todo lo que el juego le pone: armadura, ítems en la mano, elytra, capa, animaciones y
 * cosméticos/emotes de otros mods. El cuerpo mira a la cámara (girado por el celular); la cabeza,
 * la postura y los movimientos son los reales.
 *
 * Hilo del juego. La imagen se lee de la GPU en forma asíncrona y se entrega como píxeles ARGB.
 */
final class PlayerView {
    static final int W = 320;
    static final int H = 420;
    /** Píxeles por bloque: el jugador (1,8 bloques) más margen para brazos, espada, elytra y emotes. */
    private static final float SCALE = H / 2.8f;
    private static final int FULL_BRIGHT = 15728880;

    private final SubmitNodeStorage storage = new SubmitNodeStorage();
    private final Projection projection = new Projection();
    private ProjectionMatrixBuffer projectionBuffer;
    private GpuTexture color;
    private GpuTextureView colorView;
    private GpuTexture depth;
    private GpuTextureView depthView;
    /** Lecturas de la GPU pendientes: como mucho 2, para no acumular si algo se atrasa. */
    private final AtomicInteger inFlight = new AtomicInteger();

    /** Dibuja un cuadro; `onFrame` recibe los píxeles ARGB (W×H, de arriba hacia abajo). */
    void render(Minecraft mc, LocalPlayer player, float yaw, float pitch, float partialTick, Consumer<int[]> onFrame) {
        if (inFlight.get() >= 2) return;
        ensureTargets();

        // partialTick del cuadro: las animaciones (caminar, brazos, capa) quedan interpoladas entre ticks.
        EntityRenderState state = mc.getEntityRenderDispatcher().getRenderer(player).createRenderState(player, partialTick);
        state.shadowPieces.clear();
        state.outlineColor = 0;
        state.nameTag = null;
        state.lightCoords = FULL_BRIGHT;
        if (state instanceof LivingEntityRenderState living) {
            // De frente a la cámara + el giro pedido desde el celular. yRot/xRot (cabeza) quedan reales.
            living.bodyRot = 180f + yaw;
            living.boundingBoxWidth /= living.scale;
            living.boundingBoxHeight /= living.scale;
            living.scale = 1f;
        }

        GpuDevice device = RenderSystem.getDevice();
        CommandEncoder encoder = device.createCommandEncoder();
        encoder.clearColorAndDepthTextures(color, new Vector4f(0, 0, 0, 0), depth, 0.0);
        projection.setupOrtho(-1000f, 1000f, W, H, true);
        RenderSystem.setProjectionMatrix(projectionBuffer.getBuffer(projection), ProjectionType.ORTHOGRAPHIC);
        mc.gameRenderer.lighting().setupFor(Lighting.Entry.ENTITY_IN_UI);

        var modelView = RenderSystem.getModelViewStack();
        modelView.pushMatrix();
        modelView.identity();
        try {
            // Como PictureInPictureRenderer.prepare + GuiEntityRenderer.renderToTexture.
            PoseStack pose = new PoseStack();
            pose.translate(W / 2f, H / 2f, 0f);
            pose.scale(SCALE, SCALE, -SCALE);
            pose.translate(0f, state.boundingBoxHeight / 2f, 0f);
            Quaternionf camera = new Quaternionf().rotateX((float) Math.toRadians(pitch));
            pose.rotate(new Quaternionf().rotateZ((float) Math.PI).mul(camera));
            CameraRenderState cameraState = new CameraRenderState();
            cameraState.orientation = camera.conjugate(new Quaternionf()).rotateY((float) Math.PI);
            mc.getEntityRenderDispatcher().submit(state, cameraState, 0, 0, 0, pose, storage);

            try (FeatureRenderDispatcher.PreparedFrame frame = mc.gameRenderer.featureRenderDispatcher().prepareFrame(storage);
                 RenderPass pass = encoder.createRenderPass(() -> "Deckito player", colorView, Optional.empty(), depthView, OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);
                FeatureRenderDispatcher.renderAllFeatures(pass, frame);
            }
        } finally {
            modelView.popMatrix();
        }

        int px = GpuFormat.RGBA8_UNORM.blockSize();
        GpuBuffer buffer = device.createBuffer(() -> "Deckito player readback",
                GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, (long) W * H * px);
        inFlight.incrementAndGet();
        encoder.copyTextureToBuffer(color, buffer, 0, () -> {
            int[] argb = new int[W * H];
            try (GpuBufferSlice.MappedView view = buffer.map(true, false)) {
                var data = view.data();
                // RGBA8 en memoria (int little-endian = ABGR); filas de abajo hacia arriba.
                for (int y = 0; y < H; y++) {
                    int row = (H - 1 - y) * W;
                    for (int x = 0; x < W; x++) {
                        int abgr = data.getInt((x + y * W) * px);
                        argb[row + x] = (abgr & 0xFF00FF00) | ((abgr & 0xFF) << 16) | ((abgr >>> 16) & 0xFF);
                    }
                }
            } catch (Exception e) {
                argb = null;
            } finally {
                buffer.close();
                inFlight.decrementAndGet();
            }
            if (argb != null) onFrame.accept(argb);
        }, 0);
    }

    private void ensureTargets() {
        if (color != null) return;
        GpuDevice device = RenderSystem.getDevice();
        color = device.createTexture("Deckito player",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                GpuFormat.RGBA8_UNORM, W, H, 1, 1);
        colorView = device.createTextureView(color);
        depth = device.createTexture("Deckito player depth",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.D32_FLOAT, W, H, 1, 1);
        depthView = device.createTextureView(depth);
        projectionBuffer = new ProjectionMatrixBuffer("deckito player");
    }
}
