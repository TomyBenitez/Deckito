package com.tomas.phonebox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.ClientAsset;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Al final de cada tick del cliente (20 por segundo, ver {@code MinecraftMixin}) arma la foto del
 * jugador y, si cambió, se la pasa al hilo {@link Sender}, que la manda al agente en el acto.
 *
 * En el hilo del juego se lee el estado, se arma un String (~1 KB) y, la primera vez que aparece
 * un ítem, se dibuja su ícono ({@link IconRenderer}). La red va en el hilo del Sender.
 */
public final class PhoneBoxClient implements ClientModInitializer {
    static final Logger LOG = LoggerFactory.getLogger("deckito");

    /** Sprites del HUD que la app usa para dibujar corazones, comida, aire y armadura. */
    private static final String[] HUD_SPRITES = {
            "heart/container", "heart/container_hardcore", "heart/full", "heart/half",
            "heart/hardcore_full", "heart/hardcore_half", "heart/poisoned_full", "heart/poisoned_half",
            "heart/withered_full", "heart/withered_half", "heart/frozen_full", "heart/frozen_half",
            "heart/absorbing_full", "heart/absorbing_half",
            "heart/poisoned_hardcore_full", "heart/poisoned_hardcore_half",
            "heart/withered_hardcore_full", "heart/withered_hardcore_half",
            "heart/frozen_hardcore_full", "heart/frozen_hardcore_half",
            "heart/absorbing_hardcore_full", "heart/absorbing_hardcore_half",
            "food_empty", "food_half", "food_full", "food_empty_hunger", "food_half_hunger", "food_full_hunger",
            "air", "air_bursting", "air_empty",
            "armor_empty", "armor_half", "armor_full",
            "experience_bar_background", "experience_bar_progress",
            "effect_background", "effect_background_ambient",
    };

    private static final EquipmentSlot[] ARMOR = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET,
    };

    /** Sprites que la app necesita y que se leen de los recursos (HUD, efectos, respaldo de ítems). */
    static final Set<String> wantedTextures = ConcurrentHashMap.newKeySet();
    /** Íconos de ítems ya dibujados: id ("icon:…") → PNG. */
    static final Map<String, byte[]> iconPngs = new ConcurrentHashMap<>();
    /** De dónde sale la skin: "url:https://…" o "res:minecraft:textures/entity/…". */
    static volatile String skinSource;
    /** PNG de la skin sacado de la textura ya cargada (null: el Sender la busca por `skinSource`). */
    static volatile byte[] skinPng;

    private static Sender sender;
    private static String lastJson;
    private static IconRenderer icons;
    /** Si dibujar íconos falla (cambio de API del juego), se usa el sprite plano de respaldo. */
    private static boolean iconsBroken;
    /** Último ítem visto por casillero y su ícono, para no recalcular en cada tick. */
    private static final Map<String, ItemStack> lastStack = new HashMap<>();
    private static final Map<String, String> lastIcon = new HashMap<>();
    private static final Map<Item, String> spriteCache = new HashMap<>();
    private static final ItemStackRenderState spriteState = new ItemStackRenderState();
    private static final RandomSource random = RandomSource.create(0);

    @Override
    public void onInitializeClient() {
        for (String s : HUD_SPRITES) wantedTextures.add("minecraft:gui/sprites/hud/" + s);
        sender = new Sender();
        sender.start();
    }

    /** Hilo del juego, al final de {@code Minecraft.tick()}. */
    public static void onTick(Minecraft mc) {
        if (ICON_TEST_DIR != null) iconTest(mc);
        if (sender == null || !sender.connected()) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) {
            lastJson = null;
            return;
        }
        String json = snapshot(mc, p);
        if (!json.equals(lastJson)) {
            lastJson = json;
            sender.publish(json);
        }
    }

    // ---------- jugador en vivo (widget "skin" del celular) ----------

    /** Último pedido del celular ({"t":"mc_view"}); se dibuja solo si llegó hace menos de 3 s. */
    static volatile long viewRequestedAt;
    static volatile float viewYaw;
    static volatile float viewPitch = 10f;
    private static PlayerView playerView;
    private static boolean playerViewBroken;
    /** Como mucho 60 cuadros por segundo al celular (su pantalla), aunque el juego vaya a 240. */
    private static final long FRAME_NANOS = 1_000_000_000L / 60;
    private static long lastFrameAt;
    /** Giro que se dibuja: persigue al pedido del celular, así los pedidos desparejos se ven suaves. */
    private static float shownYaw, shownPitch = 10f;

    /** Hilo del juego, al final de cada cuadro ({@code GameRenderer.render}). */
    public static void onFrame(Minecraft mc) {
        if (playerViewBroken || sender == null || !sender.connected()) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || System.currentTimeMillis() - viewRequestedAt > 3000) return;
        long now = System.nanoTime();
        long dt = now - lastFrameAt;
        if (dt < FRAME_NANOS) return;
        lastFrameAt = now;
        // Suavizado exponencial (~25 ms) por el camino corto (359° → 1° pasa por 0°).
        float k = 1f - (float) Math.exp(-Math.min(dt, 100_000_000L) / 25_000_000.0);
        float dy = ((viewYaw - shownYaw) % 360f + 540f) % 360f - 180f;
        shownYaw = Math.abs(dy) < 0.05f ? viewYaw : shownYaw + dy * k;
        shownPitch += (viewPitch - shownPitch) * k;
        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        try {
            if (playerView == null) playerView = new PlayerView();
            playerView.render(mc, p, shownYaw, shownPitch, partial, sender::publishFrame);
        } catch (Throwable t) {
            playerViewBroken = true;
            LOG.warn("No se pudo dibujar al jugador para el celular; queda la skin 3D de la app", t);
        }
    }

    /** El Sender avisa que se reconectó: hay que volver a mandar el estado aunque no cambie. */
    static void resetLast() {
        lastJson = null;
    }

    private static String snapshot(Minecraft mc, LocalPlayer p) {
        StringBuilder sb = new StringBuilder(1536);
        sb.append("{\"t\":\"mc\",\"pos\":[")
                .append(num(p.getX())).append(',')
                .append(num(p.getY())).append(',')
                .append(num(p.getZ())).append(']');

        sb.append(",\"dim\":").append(str(keyId(mc.level.dimension())));
        String biome = mc.level.getBiome(p.blockPosition()).unwrapKey().map(PhoneBoxClient::keyId).orElse(null);
        sb.append(",\"biome\":").append(biome == null ? "null" : str(biome));

        sb.append(",\"hp\":").append(num(p.getHealth()))
                .append(",\"hp_max\":").append(num(p.getMaxHealth()))
                .append(",\"absorb\":").append(num(p.getAbsorptionAmount()))
                .append(",\"food\":").append(p.getFoodData().getFoodLevel())
                .append(",\"air\":").append(Math.max(0, p.getAirSupply()))
                .append(",\"air_max\":").append(p.getMaxAirSupply())
                .append(",\"underwater\":").append(p.isUnderWater())
                .append(",\"armor_pts\":").append(p.getArmorValue())
                .append(",\"xp_level\":").append(p.experienceLevel)
                .append(",\"xp_progress\":").append(num(p.experienceProgress))
                .append(",\"hardcore\":").append(mc.level.getLevelData().isHardcore())
                .append(",\"poison\":").append(p.hasEffect(MobEffects.POISON))
                .append(",\"wither\":").append(p.hasEffect(MobEffects.WITHER))
                .append(",\"hunger_fx\":").append(p.hasEffect(MobEffects.HUNGER))
                .append(",\"frozen\":").append(p.isFullyFrozen())
                .append(",\"sat\":").append(num(p.getFoodData().getSaturationLevel()));

        world(sb, mc.level, p);

        sb.append(",\"armor\":[");
        boolean first = true;
        for (EquipmentSlot slot : ARMOR) {
            ItemStack s = p.getItemBySlot(slot);
            if (s.isEmpty()) continue;
            if (!first) sb.append(',');
            item(mc, p, sb, slot.getName(), s);
            first = false;
        }
        sb.append(']');

        sb.append(",\"held\":");
        ItemStack held = p.getMainHandItem();
        if (held.isEmpty()) sb.append("null");
        else item(mc, p, sb, "mainhand", held);

        sb.append(",\"offhand\":");
        ItemStack off = p.getOffhandItem();
        if (off.isEmpty()) sb.append("null");
        else item(mc, p, sb, "offhand", off);

        effects(sb, p);

        PlayerSkin skin = p.getSkin();
        ClientAsset.Texture body = skin.body();
        String src = body instanceof ClientAsset.DownloadedTexture d
                ? "url:" + d.url()
                : "res:" + body.texturePath();
        if (!src.equals(skinSource)) {
            // Se lee la textura que el juego usa para dibujar al jugador (vale también si la
            // cambió otro mod). Las bajadas quedan en memoria como DynamicTexture.
            skinPng = body instanceof ClientAsset.DownloadedTexture ? capture(mc, body) : null;
            skinSource = src;
            sender.wake();
        }
        sb.append(",\"skin\":").append(str(Integer.toHexString(src.hashCode())))
                .append(",\"slim\":").append(skin.model() == PlayerModelType.SLIM);

        sb.append(",\"fps\":").append(mc.getFps()).append('}');
        return sb.toString();
    }

    /**
     * Hora, clima, luz, velocidad, orientación y última muerte. Todo redondeado a lo que muestra la
     * app, para que el JSON no cambie en cada tick si no hace falta (la hora va al minuto del juego).
     */
    private static void world(StringBuilder sb, ClientLevel lvl, LocalPlayer p) {
        // Reloj del Overworld (en el Nether y el End también: es la hora "de afuera"). El tick 0
        // del día son las 6:00.
        long t = lvl.getOverworldClockTime();
        int tod = (int) Math.floorMod(t, 24000L);
        sb.append(",\"clock\":").append((tod * 60 / 1000 + 6 * 60) % (24 * 60))
                .append(",\"day\":").append(Math.floorDiv(t, 24000L))
                .append(",\"weather\":").append(lvl.isThundering() ? "\"thunder\"" : lvl.isRaining() ? "\"rain\"" : "\"clear\"");

        // Luz en el bloque de los pies, con la misma regla que Monster.isDarkEnoughToSpawn de 26.3:
        // si la luz de bloque supera el límite de la dimensión (0 en Overworld/End; 15 = sin límite,
        // Nether), no aparecen; si no, aparecen cuando la luz combinada (cielo oscurecido por la hora,
        // o 10 más con tormenta) es <= un valor al azar (0–7 en el Overworld): se toma el máximo.
        BlockPos bp = p.blockPosition();
        DimensionType dt = lvl.dimensionType();
        int block = lvl.getBrightness(LightLayer.BLOCK, bp);
        int sky = lvl.getBrightness(LightLayer.SKY, bp);
        int raw = lvl.isThundering() ? lvl.getMaxLocalRawBrightness(bp, 10) : lvl.getMaxLocalRawBrightness(bp);
        int limit = dt.monsterSpawnBlockLightLimit();
        boolean spawn = !(limit < 15 && block > limit) && raw <= dt.monsterSpawnLightTest().maxInclusive();
        sb.append(",\"light_block\":").append(block)
                .append(",\"light_sky\":").append(sky)
                .append(",\"light\":").append(raw)
                .append(",\"spawn\":").append(spawn);

        // Velocidad: lo que se movió en este tick (xo = posición al empezar el tick; montado, la
        // del vehículo), en bloques por segundo.
        double dx = p.getX() - p.xo, dy = p.getY() - p.yo, dz = p.getZ() - p.zo;
        double h = Math.sqrt(dx * dx + dz * dz) * 20;
        sb.append(",\"speed\":").append(Math.round(Math.sqrt(dx * dx + dy * dy + dz * dz) * 200) / 10.0)
                .append(",\"hspeed\":").append(Math.round(h * 10) / 10.0)
                // Grados como F3: 0 = sur (+Z), 90 = oeste (-X).
                .append(",\"yaw\":").append(Math.floorMod(Math.round(p.getYRot()), 360));

        Optional<GlobalPos> death = p.getLastDeathLocation();
        sb.append(",\"death\":");
        if (death.isEmpty()) {
            sb.append("null");
        } else {
            BlockPos d = death.get().pos();
            sb.append("{\"dim\":").append(str(keyId(death.get().dimension())))
                    .append(",\"pos\":[").append(d.getX()).append(',').append(d.getY()).append(',').append(d.getZ()).append("]}");
        }
    }

    private static void item(Minecraft mc, LocalPlayer p, StringBuilder sb, String slot, ItemStack s) {
        boolean dmg = s.isDamageableItem();
        String tex = icon(mc, p, slot, s);
        sb.append("{\"slot\":").append(str(slot))
                .append(",\"item\":").append(str(BuiltInRegistries.ITEM.getKey(s.getItem()).toString()))
                // El nombre que muestra el juego: traducido y con el nombre del yunque si lo tiene.
                .append(",\"name\":").append(str(s.getHoverName().getString()))
                .append(",\"tex\":").append(tex == null ? "null" : str(tex))
                .append(",\"count\":").append(s.getCount())
                .append(",\"dmg\":").append(dmg ? s.getDamageValue() : 0)
                .append(",\"max\":").append(dmg ? s.getMaxDamage() : 0)
                .append(",\"foil\":").append(s.hasFoil())
                .append('}');
    }

    /** Efectos activos, como el inventario: ícono, nivel y tiempo restante (en segundos). */
    private static void effects(StringBuilder sb, LocalPlayer p) {
        sb.append(",\"effects\":[");
        boolean first = true;
        for (MobEffectInstance e : p.getActiveEffects()) {
            if (!e.showIcon()) continue;
            String id = e.getEffect().unwrapKey().map(PhoneBoxClient::keyId).orElse(null);
            if (id == null) continue;
            int colon = id.indexOf(':');
            String sprite = id.substring(0, colon + 1) + "mob_effect/" + id.substring(colon + 1);
            if (wantedTextures.add(sprite)) sender.wake();
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":").append(str(id))
                    .append(",\"name\":").append(str(e.getEffect().value().getDisplayName().getString()))
                    .append(",\"tex\":").append(str(sprite))
                    .append(",\"amp\":").append(e.getAmplifier())
                    .append(",\"secs\":").append(e.isInfiniteDuration() ? -1 : (e.getDuration() + 19) / 20)
                    .append(",\"ambient\":").append(e.isAmbient())
                    .append(",\"good\":").append(e.getEffect().value().isBeneficial())
                    .append('}');
        }
        sb.append(']');
    }

    /** Id del ícono del ítem: dibujado como en el inventario o, si eso falla, el sprite plano. */
    private static String icon(Minecraft mc, LocalPlayer p, String slot, ItemStack s) {
        ItemStack prev = lastStack.get(slot);
        if (prev != null && ItemStack.isSameItemSameComponents(prev, s)) return lastIcon.get(slot);
        String id = null;
        if (!iconsBroken) {
            try {
                if (icons == null) icons = new IconRenderer(PhoneBoxClient::iconReady);
                id = icons.iconFor(mc, s, p);
            } catch (Throwable t) {
                iconsBroken = true;
                LOG.warn("No se pudieron dibujar los íconos; uso los sprites planos", t);
            }
        }
        if (id == null) id = sprite(mc, p, s);
        lastStack.put(slot, s.copy());
        lastIcon.put(slot, id);
        return id;
    }

    private static void iconReady(String id, byte[] png) {
        iconPngs.put(id, png);
        if (sender != null) sender.wake();
    }

    /**
     * Respaldo: el sprite "particle" del modelo. En ítems planos es la textura del ícono; en
     * bloques es una cara del bloque. Se cachea por ítem.
     */
    private static String sprite(Minecraft mc, LocalPlayer p, ItemStack s) {
        Item item = s.getItem();
        String cached = spriteCache.get(item);
        if (cached != null) return cached.isEmpty() ? null : cached;
        String id = "";
        try {
            spriteState.clear();
            mc.getItemModelResolver().updateForTopItem(spriteState, s, ItemDisplayContext.GUI, mc.level, p, 0);
            Material.Baked m = spriteState.pickParticleMaterial(random);
            if (m != null) id = m.sprite().contents().name().toString();
        } catch (Exception ignored) {
            // Modelo raro: se queda sin ícono.
        }
        spriteState.clear();
        spriteCache.put(item, id);
        if (id.isEmpty()) return null;
        if (wantedTextures.add(id)) sender.wake();
        return id;
    }

    /** PNG de una textura dinámica ya registrada (hilo del juego; ~1 ms para una skin). */
    private static byte[] capture(Minecraft mc, ClientAsset.Texture tex) {
        Path tmp = null;
        try {
            if (!(mc.getTextureManager().getTexture(tex.texturePath()) instanceof DynamicTexture dt)) return null;
            NativeImage img = dt.getPixels();
            if (img == null) return null;
            tmp = Files.createTempFile("deckito-skin", ".png");
            img.writeToFile(tmp);
            return Files.readAllBytes(tmp);
        } catch (Exception e) {
            return null;
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignored) {
                }
            }
        }
    }

    // ---------- prueba de íconos (solo desarrollo: -Ddeckito.iconTest=<carpeta>) ----------

    private static final String ICON_TEST_DIR = System.getProperty("deckito.iconTest");
    private static int iconTestTicks;
    private static final Map<String, String> iconTestNames = new HashMap<>();

    /**
     * Crea un mundo de prueba (en run/ de desarrollo), dibuja ítems difíciles a PNG en la carpeta
     * y cierra el juego. Para verificar sin jugar. Hace falta un mundo: sin él los ítems no tienen
     * componentes ("Components not bound yet").
     */
    private static void iconTest(Minecraft mc) {
        if (!mc.isGameLoadFinished()) return;
        if (mc.player == null) {
            if (iconTestTicks++ == 20) {
                String name = "deckito-icontest-" + System.currentTimeMillis();
                mc.createWorldOpenFlows().createFreshLevel(name,
                        new LevelSettings(name, GameType.CREATIVE,
                                new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false),
                                true, WorldDataConfiguration.DEFAULT),
                        WorldOptions.testWorldWithRandomSeed(), WorldPresets::createTestWorldDimensions, null);
            }
            return;
        }
        if (iconTestTicks < 1000) iconTestTicks = 1000; // ya en el mundo
        iconTestTicks++;
        if (iconTestTicks == 1040) {
            IconRenderer r = new IconRenderer((id, png) -> {
                try {
                    Files.write(Path.of(ICON_TEST_DIR, iconTestNames.get(id) + ".png"), png);
                } catch (Exception e) {
                    LOG.error("iconTest", e);
                }
            });
            // Suppliers: algunos (pociones) necesitan registros que no existen sin mundo.
            List<Object[]> stacks = new ArrayList<>();
            stacks.add(new Object[]{"diamond_helmet", (Supplier<ItemStack>) () -> new ItemStack(Items.DIAMOND_HELMET)});
            stacks.add(new Object[]{"leather_chestplate", (Supplier<ItemStack>) () -> new ItemStack(Items.LEATHER_CHESTPLATE)});
            stacks.add(new Object[]{"shield", (Supplier<ItemStack>) () -> new ItemStack(Items.SHIELD)});
            stacks.add(new Object[]{"potion", (Supplier<ItemStack>) () -> new ItemStack(Items.POTION)});
            stacks.add(new Object[]{"potion_healing", (Supplier<ItemStack>) () -> PotionContents.createItemStack(Items.POTION, Potions.HEALING)});
            stacks.add(new Object[]{"splash_poison", (Supplier<ItemStack>) () -> PotionContents.createItemStack(Items.SPLASH_POTION, Potions.POISON)});
            stacks.add(new Object[]{"grass_block", (Supplier<ItemStack>) () -> new ItemStack(Items.GRASS_BLOCK)});
            stacks.add(new Object[]{"chest", (Supplier<ItemStack>) () -> new ItemStack(Items.CHEST)});
            stacks.add(new Object[]{"player_head", (Supplier<ItemStack>) () -> new ItemStack(Items.PLAYER_HEAD)});
            stacks.add(new Object[]{"trident", (Supplier<ItemStack>) () -> new ItemStack(Items.TRIDENT)});
            stacks.add(new Object[]{"crossbow", (Supplier<ItemStack>) () -> new ItemStack(Items.CROSSBOW)});
            stacks.add(new Object[]{"enchanted_book", (Supplier<ItemStack>) () -> new ItemStack(Items.ENCHANTED_BOOK)});
            stacks.add(new Object[]{"torch", (Supplier<ItemStack>) () -> new ItemStack(Items.TORCH)});
            stacks.add(new Object[]{"totem", (Supplier<ItemStack>) () -> new ItemStack(Items.TOTEM_OF_UNDYING)});
            stacks.add(new Object[]{"compass", (Supplier<ItemStack>) () -> new ItemStack(Items.COMPASS)});
            for (Object[] e : stacks) {
                try {
                    @SuppressWarnings("unchecked")
                    ItemStack stack = ((Supplier<ItemStack>) e[1]).get();
                    String id = r.iconFor(mc, stack, mc.player);
                    iconTestNames.put(id, (String) e[0]);
                } catch (Throwable t) {
                    LOG.error("iconTest {}", e[0], t);
                }
            }
            LOG.info("iconTest: {} íconos pedidos", stacks.size());
        }
        // Jugador en vivo: con armadura, espada y escudo, y después con elytra, de frente y girado.
        if (iconTestTicks == 1050) {
            LocalPlayer p = mc.player;
            p.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
            p.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.NETHERITE_CHESTPLATE));
            p.setItemSlot(EquipmentSlot.LEGS, new ItemStack(Items.IRON_LEGGINGS));
            p.setItemSlot(EquipmentSlot.FEET, new ItemStack(Items.GOLDEN_BOOTS));
            p.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.DIAMOND_SWORD));
            p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));
        }
        if (iconTestTicks == 1060) testPlayerFrame(mc, "player_front", 0f, 10f);
        if (iconTestTicks == 1065) testPlayerFrame(mc, "player_side", 60f, 20f);
        if (iconTestTicks == 1070) mc.player.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.ELYTRA));
        if (iconTestTicks == 1080) testPlayerFrame(mc, "player_elytra_back", 160f, 15f);
        if (iconTestTicks == 1100) {
            LOG.info("iconTest: listo, cerrando");
            mc.stop();
        }
    }

    private static PlayerView testView;

    private static void testPlayerFrame(Minecraft mc, String name, float yaw, float pitch) {
        try {
            if (testView == null) testView = new PlayerView();
            testView.render(mc, mc.player, yaw, pitch, 1.0f, argb -> {
                try {
                    var img = new java.awt.image.BufferedImage(PlayerView.W, PlayerView.H, java.awt.image.BufferedImage.TYPE_INT_ARGB_PRE);
                    img.setRGB(0, 0, PlayerView.W, PlayerView.H, argb, 0, PlayerView.W);
                    javax.imageio.ImageIO.write(img, "png", Path.of(ICON_TEST_DIR, name + ".png").toFile());
                } catch (Exception e) {
                    LOG.error("iconTest jugador", e);
                }
            });
        } catch (Throwable t) {
            LOG.error("iconTest jugador {}", name, t);
        }
    }

    // ---------- utilidades ----------

    /**
     * "ResourceKey[minecraft:dimension / minecraft:overworld]" → "minecraft:overworld".
     * Se usa el toString() para no depender del nombre del getter (location()/identifier()).
     */
    private static String keyId(Object key) {
        String s = String.valueOf(key);
        int a = s.lastIndexOf(" / ");
        int b = s.lastIndexOf(']');
        return (a >= 0 && b > a) ? s.substring(a + 3, b) : s;
    }

    /** Sin String.format: con locale en español pondría coma decimal y rompería el JSON. */
    private static String num(double v) {
        return Double.toString(Math.round(v * 100.0) / 100.0);
    }

    static String str(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }
}
