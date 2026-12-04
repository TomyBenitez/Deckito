package com.tomas.phonebox;

import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hilo de red. Cliente WebSocket mínimo sobre un {@link Socket} con TCP_NODELAY: cada foto sale
 * apenas el juego la publica, sin esperar a juntar paquetes (Nagle) ni a un intervalo fijo.
 */
final class Sender extends Thread {
    private static final Logger LOG = LoggerFactory.getLogger("deckito");

    private static final URI AGENT = URI.create(
            System.getProperty("deckito.url", "ws://127.0.0.1:8765/mod"));
    private static final long RETRY_MS = 3000;
    /** Aunque no cambie nada, re-mandamos cada tanto por si el celular se reconectó. */
    private static final long RESEND_MS = 5000;
    /** Tope de textura que mandamos (las de packs de alta resolución pueden ser grandes). */
    private static final int MAX_TEX_BYTES = 256 * 1024;

    private final SecureRandom rnd = new SecureRandom();
    private volatile String pending;
    /** Último cuadro del jugador (ARGB) sin mandar; si llega otro antes, el viejo se descarta. */
    private volatile int[] pendingFrame;
    private volatile boolean connected;
    /**
     * Primer byte de los mensajes binarios: 1 = cuadro del jugador. Formato 2 (segundo byte):
     * [1][2][largo del color, 4 bytes big-endian][JPEG color][JPEG gris = transparencia]. El JPEG no
     * tiene alfa, así que va aparte: el celular lo recorta y queda bien sobre cualquier tema.
     */
    private static final int BIN_PLAYER_VIEW = 1;
    private static final int FRAME_FORMAT_ALPHA = 2;
    private BufferedImage frameImage;
    private BufferedImage alphaImage;
    private int[] dilated;
    private ImageWriter jpeg;
    private ImageWriteParam jpegParam;

    private Socket socket;
    private OutputStream out;
    private String last;
    private long lastSentAt;
    private final Set<String> sentTextures = new HashSet<>();
    /** Sprites que no se pudieron leer y cuándo; se reintentan cada RETRY_TEX_MS. */
    private final java.util.Map<String, Long> failedTextures = new java.util.HashMap<>();
    private static final long RETRY_TEX_MS = 10_000;
    private String sentSkin;

    Sender() {
        super("Deckito");
        setDaemon(true);
    }

    boolean connected() {
        return connected;
    }

    /** Hilo del juego: deja la última foto y despierta al hilo de red. */
    void publish(String json) {
        pending = json;
        LockSupport.unpark(this);
    }

    void wake() {
        LockSupport.unpark(this);
    }

    /** Hilo del juego (callback de la GPU): deja el último cuadro del jugador. */
    void publishFrame(int[] argb) {
        pendingFrame = argb;
        LockSupport.unpark(this);
    }

    @Override
    public void run() {
        boolean warned = false;
        while (true) {
            try {
                connect();
                LOG.info("Conectado al agente en {}", AGENT);
                warned = false;
                loop();
            } catch (Exception e) {
                if (!warned) {
                    LOG.info("Agente de Deckito no disponible ({}); reintentando cada {} s",
                            e.getClass().getSimpleName(), RETRY_MS / 1000);
                    warned = true;
                }
            }
            disconnect();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(RETRY_MS));
        }
    }

    private void loop() throws IOException {
        while (true) {
            String json = pending;
            long now = System.currentTimeMillis();
            if (json != null) {
                pending = null;
                send(json);
                last = json;
                lastSentAt = now;
            } else if (last != null && now - lastSentAt >= RESEND_MS) {
                send(last);
                lastSentAt = now;
            }
            int[] frame = pendingFrame;
            if (frame != null) {
                pendingFrame = null;
                sendFrame(frame);
            }
            sendTextures();
            sendSkin();
            if (pending == null && pendingFrame == null) LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(1));
        }
    }

    // ---------- texturas ----------

    private void sendTextures() throws IOException {
        // Íconos de ítems ya dibujados por el juego.
        for (var e : PhoneBoxClient.iconPngs.entrySet()) {
            if (sentTextures.add(e.getKey())) sendTexture(e.getKey(), e.getValue());
        }
        // Sprites que se leen de los recursos. Mientras el juego carga (el mod se conecta en la
        // pantalla de carga si el agente ya está andando) los recursos todavía no existen.
        if (!Minecraft.getInstance().isGameLoadFinished()) return;
        long now = System.currentTimeMillis();
        for (String id : PhoneBoxClient.wantedTextures) {
            if (sentTextures.contains(id)) continue;
            Long failed = failedTextures.get(id);
            if (failed != null && now - failed < RETRY_TEX_MS) continue;
            byte[] png = readSprite(id);
            if (png == null) {
                // No se pudo leer (recurso que no existe o todavía no cargado): reintentar más tarde.
                failedTextures.put(id, now);
                continue;
            }
            failedTextures.remove(id);
            sentTextures.add(id);
            sendTexture(id, png);
            // Si el celular pidió una foto nueva mientras tanto, va primero.
            String json = pending;
            if (json != null) {
                pending = null;
                send(json);
                last = json;
                lastSentAt = System.currentTimeMillis();
            }
        }
    }

    /** "minecraft:item/diamond_pickaxe" → assets/minecraft/textures/item/diamond_pickaxe.png */
    private static byte[] readSprite(String spriteId) {
        try {
            Identifier sprite = Identifier.parse(spriteId);
            Identifier file = Identifier.fromNamespaceAndPath(
                    sprite.getNamespace(), "textures/" + sprite.getPath() + ".png");
            return readResource(file);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readResource(Identifier file) throws IOException {
        Optional<Resource> res = Minecraft.getInstance().getResourceManager().getResource(file);
        if (res.isEmpty()) return null;
        try (InputStream in = res.get().open()) {
            byte[] b = in.readNBytes(MAX_TEX_BYTES + 1);
            return b.length > MAX_TEX_BYTES ? null : b;
        }
    }

    private void sendSkin() throws IOException {
        String src = PhoneBoxClient.skinSource;
        if (src == null || src.equals(sentSkin)) return;
        sentSkin = src;
        // Primero la textura que ya tiene cargada el juego; si no, se busca por su origen.
        byte[] png = PhoneBoxClient.skinPng;
        if (png != null) {
            sendTexture("skin", png);
            return;
        }
        try {
            if (src.startsWith("url:")) {
                // La misma descarga que hace el juego (textures.minecraft.net).
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                HttpResponse<byte[]> r = http.send(
                        HttpRequest.newBuilder(URI.create(src.substring(4))).timeout(Duration.ofSeconds(10)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() == 200 && r.body().length <= MAX_TEX_BYTES) png = r.body();
            } else {
                png = readResource(Identifier.parse(src.substring(4)));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.info("No se pudo leer la skin: {}", e.toString());
        }
        if (png != null) sendTexture("skin", png);
    }

    private void sendTexture(String id, byte[] png) throws IOException {
        send("{\"t\":\"mc_tex\",\"id\":" + PhoneBoxClient.str(id)
                + ",\"png\":\"" + Base64.getEncoder().encodeToString(png) + "\"}");
    }

    // ---------- jugador en vivo ----------

    /**
     * Manda el cuadro como color + transparencia (dos JPEG). Los colores vienen premultiplicados:
     * se des-premultiplican y el color del borde se estira 2 px hacia afuera, para que la compresión
     * no meta negro en el contorno al recortarlo en el celular.
     */
    private void sendFrame(int[] argb) throws IOException {
        int w = PlayerView.W, h = PlayerView.H;
        if (frameImage == null) {
            frameImage = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            alphaImage = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
            dilated = new int[w * h];
            jpeg = ImageIO.getImageWritersByFormatName("jpeg").next();
            jpegParam = jpeg.getDefaultWriteParam();
            jpegParam.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            jpegParam.setCompressionQuality(0.85f);
        }
        byte[] alpha = ((java.awt.image.DataBufferByte) alphaImage.getRaster().getDataBuffer()).getData();
        for (int i = 0; i < argb.length; i++) {
            int c = argb[i];
            int a = c >>> 24;
            alpha[i] = (byte) a;
            if (a == 0) {
                argb[i] = 0;
            } else if (a < 255) {
                int r = Math.min(255, (c >> 16 & 0xFF) * 255 / a);
                int g = Math.min(255, (c >> 8 & 0xFF) * 255 / a);
                int b = Math.min(255, (c & 0xFF) * 255 / a);
                argb[i] = 0xFF000000 | r << 16 | g << 8 | b;
            }
        }
        // Estirar el color a los píxeles transparentes vecinos (2 pasadas). Se marca con el alfa:
        // 0 = vacío, 0xFF000000 = con color.
        for (int pass = 0; pass < 2; pass++) {
            System.arraycopy(argb, 0, dilated, 0, argb.length);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    if (argb[i] != 0) continue;
                    int n = 0;
                    if (x > 0 && argb[i - 1] != 0) n = argb[i - 1];
                    else if (x < w - 1 && argb[i + 1] != 0) n = argb[i + 1];
                    else if (y > 0 && argb[i - w] != 0) n = argb[i - w];
                    else if (y < h - 1 && argb[i + w] != 0) n = argb[i + w];
                    dilated[i] = n;
                }
            }
            System.arraycopy(dilated, 0, argb, 0, argb.length);
        }
        frameImage.setRGB(0, 0, w, h, argb, 0, w);

        ByteArrayOutputStream color = new ByteArrayOutputStream(24 * 1024);
        writeJpeg(frameImage, color);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(color.size() + 12 * 1024);
        bos.write(BIN_PLAYER_VIEW);
        bos.write(FRAME_FORMAT_ALPHA);
        int n = color.size();
        bos.write(n >>> 24);
        bos.write(n >>> 16 & 0xFF);
        bos.write(n >>> 8 & 0xFF);
        bos.write(n & 0xFF);
        color.writeTo(bos);
        writeJpeg(alphaImage, bos);
        sendFrame(0x2, bos.toByteArray());
    }

    private void writeJpeg(BufferedImage img, OutputStream to) throws IOException {
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(to)) {
            jpeg.setOutput(ios);
            jpeg.write(null, new IIOImage(img, null, null), jpegParam);
        }
    }

    // ---------- pedidos del celular (los reenvía el agente) ----------

    private static final Pattern YAW = Pattern.compile("\"yaw\"\\s*:\\s*(-?[0-9.]+)");
    private static final Pattern PITCH = Pattern.compile("\"pitch\"\\s*:\\s*(-?[0-9.]+)");

    /** Lee lo que manda el agente. {"t":"mc_view","yaw":…,"pitch":…}: el celular está mirando. */
    private static void readLoop(Socket s) {
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            while (true) {
                int b0 = in.readUnsignedByte();
                int b1 = in.readUnsignedByte();
                long len = b1 & 0x7F;
                if (len == 126) len = in.readUnsignedShort();
                else if (len == 127) len = in.readLong();
                if ((b1 & 0x80) != 0) in.skipNBytes(4); // el servidor no enmascara, pero por las dudas
                if (len > 64 * 1024) return;
                byte[] payload = in.readNBytes((int) len);
                int opcode = b0 & 0x0F;
                if (opcode == 0x8) return; // cierre
                if (opcode == 0x1) handleCommand(new String(payload, StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
            // Se cortó: lo detecta el hilo que escribe.
        }
    }

    private static void handleCommand(String json) {
        if (!json.contains("\"mc_view\"")) return;
        Matcher y = YAW.matcher(json);
        Matcher p = PITCH.matcher(json);
        try {
            if (y.find()) PhoneBoxClient.viewYaw = Float.parseFloat(y.group(1));
            if (p.find()) PhoneBoxClient.viewPitch = Math.max(-30f, Math.min(60f, Float.parseFloat(p.group(1))));
        } catch (NumberFormatException ignored) {
        }
        PhoneBoxClient.viewRequestedAt = System.currentTimeMillis();
    }

    // ---------- WebSocket mínimo (RFC 6455) ----------

    private void connect() throws IOException {
        int port = AGENT.getPort() > 0 ? AGENT.getPort() : 80;
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress(AGENT.getHost(), port), 2000);
        s.setSoTimeout(3000);

        byte[] keyBytes = new byte[16];
        rnd.nextBytes(keyBytes);
        String req = "GET " + AGENT.getRawPath() + " HTTP/1.1\r\n"
                + "Host: " + AGENT.getHost() + ":" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(keyBytes) + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        OutputStream o = new BufferedOutputStream(s.getOutputStream(), 8192);
        o.write(req.getBytes(StandardCharsets.US_ASCII));
        o.flush();

        // Leer la respuesta hasta la línea vacía y comprobar el 101.
        InputStream in = s.getInputStream();
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int c = in.read();
            if (c < 0 || head.length() > 4096) throw new IOException("handshake cortado");
            head.append((char) c);
        }
        if (!head.toString().startsWith("HTTP/1.1 101")) {
            s.close();
            throw new IOException("handshake rechazado");
        }
        s.setSoTimeout(0);
        socket = s;
        out = o;
        Thread reader = new Thread(() -> readLoop(s), "Deckito lector");
        reader.setDaemon(true);
        reader.start();
        // Conexión nueva: el agente/celular no tienen nada; se manda todo de nuevo.
        sentTextures.clear();
        failedTextures.clear();
        sentSkin = null;
        last = null;
        PhoneBoxClient.resetLast();
        connected = true;
    }

    private void disconnect() {
        connected = false;
        pending = null;
        pendingFrame = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        socket = null;
        out = null;
    }

    private void send(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Un frame WebSocket de cliente (enmascarado). opcode 1 = texto, 2 = binario. */
    private void sendFrame(int opcode, byte[] payload) throws IOException {
        int n = payload.length;
        out.write(0x80 | opcode); // FIN + tipo
        if (n < 126) {
            out.write(0x80 | n);
        } else if (n < 65536) {
            out.write(0x80 | 126);
            out.write(n >>> 8);
            out.write(n);
        } else {
            out.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) out.write((int) ((long) n >>> (8 * i)));
        }
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        out.write(mask);
        for (int i = 0; i < n; i++) payload[i] ^= mask[i & 3];
        out.write(payload);
        out.flush();
    }
}
