package com.tomas.phonebox;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.BiConsumer;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.platform.NativeImage;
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
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.joml.Vector4f;

/**
 * Dibuja el ícono de un ítem igual que el inventario (mismo pipeline que {@code GuiItemAtlas} del
 * juego: modelo, tintes, bloques en 3D, escudos, cabezas, pociones…) en una textura fuera de
 * pantalla, y lo lee de vuelta como PNG. Todo en el hilo del juego (que es el de render).
 *
 * Cada ícono se identifica por la "identidad de modelo" del juego: dos ítems que se ven igual
 * comparten ícono (p. ej. la misma espada con distinta durabilidad).
 */
final class IconRenderer {
    static final int SIZE = 64;

    private final SubmitNodeStorage storage = new SubmitNodeStorage();
    private final PoseStack pose = new PoseStack();
    private final Projection projection = new Projection();
    private ProjectionMatrixBuffer projectionBuffer;
    private GpuTexture color;
    private GpuTextureView colorView;
    private GpuTexture depth;
    private GpuTextureView depthView;

    /** Identidad de modelo → id del ícono ("icon:…"). */
    private final Map<Object, String> ids = new HashMap<>();
    private int next;
    /** Recibe (id, png) cuando la GPU termina; corre en el hilo del juego. */
    private final BiConsumer<String, byte[]> onReady;

    IconRenderer(BiConsumer<String, byte[]> onReady) {
        this.onReady = onReady;
    }

    /** Id del ícono del ítem; la primera vez lo manda a dibujar. Hilo del juego. */
    String iconFor(Minecraft mc, ItemStack stack, ItemOwner owner) {
        TrackingItemStackRenderState state = new TrackingItemStackRenderState();
        mc.getItemModelResolver().updateForTopItem(state, stack, ItemDisplayContext.GUI, mc.level, owner, 0);
        Object identity = state.getModelIdentity();
        String id = ids.get(identity);
        if (id != null) return id;
        id = "icon:" + Integer.toHexString(identity.hashCode()) + "_" + (next++);
        ids.put(identity, id);
        draw(mc, state, id);
        return id;
    }

    private void ensureTargets() {
        if (color != null) return;
        GpuDevice device = RenderSystem.getDevice();
        color = device.createTexture("Deckito icon",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
        colorView = device.createTextureView(color);
        depth = device.createTexture("Deckito icon depth",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_RENDER_ATTACHMENT,
                GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
        depthView = device.createTextureView(depth);
        projectionBuffer = new ProjectionMatrixBuffer("deckito icons");
    }

    private void draw(Minecraft mc, TrackingItemStackRenderState state, String id) {
        ensureTargets();
        GpuDevice device = RenderSystem.getDevice();
        CommandEncoder encoder = device.createCommandEncoder();
        encoder.clearColorAndDepthTextures(color, new Vector4f(0, 0, 0, 0), depth, 0.0);

        // Igual que GuiItemAtlas.drawToSlot, con un solo casillero que ocupa toda la textura.
        pose.pushPose();
        pose.translate(SIZE / 2f, SIZE / 2f, 0f);
        pose.scale(SIZE, -SIZE, SIZE);
        projection.setupOrtho(-1000f, 1000f, SIZE, SIZE, true);
        RenderSystem.setProjectionMatrix(projectionBuffer.getBuffer(projection), ProjectionType.ORTHOGRAPHIC);
        mc.gameRenderer.lighting().setupFor(state.usesBlockLight() ? Lighting.Entry.ITEMS_3D : Lighting.Entry.ITEMS_FLAT);
        state.submit(pose, storage, 15728880, OverlayTexture.NO_OVERLAY, 0);
        try (FeatureRenderDispatcher.PreparedFrame frame = mc.gameRenderer.featureRenderDispatcher().prepareFrame(storage);
             RenderPass pass = encoder.createRenderPass(() -> "Deckito icon", colorView, Optional.empty(), depthView, OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            FeatureRenderDispatcher.renderAllFeatures(pass, frame);
        } finally {
            pose.popPose();
        }

        // Leer de vuelta (como la captura de pantalla del juego): las filas vienen de abajo hacia arriba.
        int bytes = SIZE * SIZE * GpuFormat.RGBA8_UNORM.blockSize();
        GpuBuffer buffer = device.createBuffer(() -> "Deckito icon readback",
                GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, bytes);
        encoder.copyTextureToBuffer(color, buffer, 0, () -> {
            byte[] png = null;
            try (GpuBufferSlice.MappedView view = buffer.map(true, false)) {
                png = toPng(view.data());
            } catch (Exception e) {
                PhoneBoxClient.LOG.warn("No se pudo leer el ícono {}: {}", id, e.toString());
            } finally {
                buffer.close();
            }
            if (png != null) onReady.accept(id, png);
        }, 0);
    }

    private static byte[] toPng(ByteBuffer data) throws Exception {
        int px = GpuFormat.RGBA8_UNORM.blockSize();
        Path tmp = Files.createTempFile("deckito-icon", ".png");
        try (NativeImage img = new NativeImage(SIZE, SIZE, false)) {
            for (int y = 0; y < SIZE; y++) {
                for (int x = 0; x < SIZE; x++) {
                    img.setPixelABGR(x, SIZE - 1 - y, data.getInt((x + y * SIZE) * px));
                }
            }
            img.writeToFile(tmp);
            return Files.readAllBytes(tmp);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
