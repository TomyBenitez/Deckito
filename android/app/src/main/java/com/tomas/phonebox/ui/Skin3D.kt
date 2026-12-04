package com.tomas.phonebox.ui

import android.graphics.Bitmap
import android.graphics.LightingColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

private const val DEFAULT_YAW = 28f
private const val DEFAULT_PITCH = 14f

/**
 * Jugador en 3D (proyección ortográfica) armado con las cajas del modelo del juego y las caras
 * recortadas de la skin. Se gira arrastrando; doble toque vuelve a la vista inicial.
 */
@Composable
internal fun Skin3D(img: ImageBitmap, slim: Boolean, modifier: Modifier = Modifier) {
    val faces = remember(img, slim) { buildFaces(img.asAndroidBitmap(), slim) }
    var yaw by remember { mutableFloatStateOf(DEFAULT_YAW) }
    var pitch by remember { mutableFloatStateOf(DEFAULT_PITCH) }
    val paints = remember { HashMap<Float, Paint>() }
    val matrix = remember { Matrix() }

    Canvas(
        modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectDragGestures { _, drag ->
                    yaw += drag.x * 0.6f
                    pitch = (pitch + drag.y * 0.4f).coerceIn(-20f, 70f)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = {
                    yaw = DEFAULT_YAW
                    pitch = DEFAULT_PITCH
                })
            },
    ) {
        val cy = cos(Math.toRadians(yaw.toDouble())).toFloat()
        val sy = sin(Math.toRadians(yaw.toDouble())).toFloat()
        val cp = cos(Math.toRadians(pitch.toDouble())).toFloat()
        val sp = sin(Math.toRadians(pitch.toDouble())).toFloat()
        // Escala fija (no según la rotación) para que no "respire" al girar.
        val scale = minOf(size.width / 22f, size.height / 38f)
        val ox = size.width / 2
        val oy = size.height / 2

        // Proyecta (x, y, z) del modelo → (pantalla x, pantalla y, profundidad). Centro en y=16.
        val out = FloatArray(3)
        fun project(p: FloatArray) {
            val x1 = p[0] * cy + p[2] * sy
            val z1 = -p[0] * sy + p[2] * cy
            val y1 = p[1] - 16f
            val y2 = y1 * cp - z1 * sp
            val z2 = y1 * sp + z1 * cp
            out[0] = ox + x1 * scale
            out[1] = oy - y2 * scale
            out[2] = z2
        }

        class Drawn(val face: Face, val pts: FloatArray, val depth: Float)
        val visible = ArrayList<Drawn>(faces.size)
        for (f in faces) {
            val pts = FloatArray(6)
            var depth = 0f
            for (k in 0 until 3) {
                project(f.corners[k])
                pts[k * 2] = out[0]
                pts[k * 2 + 1] = out[1]
                if (k > 0) depth += out[2] / 2 // centro = punto medio de TR y BL
            }
            // Cara de espaldas: el producto cruz en pantalla da negativo.
            val ax = pts[2] - pts[0]
            val ay = pts[3] - pts[1]
            val bx = pts[4] - pts[0]
            val by = pts[5] - pts[1]
            if (ax * by - ay * bx <= 0f) continue
            // Agrandar apenas la cara para tapar las rayitas entre caras vecinas.
            val grow = 1f + 0.9f / maxOf(hypot(ax, ay), hypot(bx, by), 1f)
            val cx = (pts[2] + pts[4]) / 2
            val cyy = (pts[3] + pts[5]) / 2
            for (k in 0 until 3) {
                pts[k * 2] = cx + (pts[k * 2] - cx) * grow
                pts[k * 2 + 1] = cyy + (pts[k * 2 + 1] - cyy) * grow
            }
            visible += Drawn(f, pts, depth + f.bias)
        }
        visible.sortBy { it.depth } // de atrás para adelante

        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            for (d in visible) {
                val w = d.face.bmp.width.toFloat()
                val h = d.face.bmp.height.toFloat()
                matrix.setPolyToPoly(floatArrayOf(0f, 0f, w, 0f, 0f, h), 0, d.pts, 0, 3)
                val paint = paints.getOrPut(d.face.shade) {
                    val c = (255 * d.face.shade).toInt().coerceIn(0, 255)
                    Paint().apply {
                        isFilterBitmap = false // pixel art
                        isAntiAlias = false
                        colorFilter = LightingColorFilter((c shl 16) or (c shl 8) or c, 0)
                    }
                }
                native.drawBitmap(d.face.bmp, matrix, paint)
            }
        }
    }
}

/** Una cara: su recorte de la skin y 3 esquinas en el modelo (arriba-izq, arriba-der, abajo-izq). */
private class Face(val bmp: Bitmap, val corners: Array<FloatArray>, val shade: Float, val bias: Float)

/**
 * Cajas del modelo del jugador (en píxeles de skin; y hacia arriba, el jugador mira hacia +z y su
 * derecha queda en -x). u, v = esquina de la caja en la textura, con el desplegado estándar.
 */
private fun buildFaces(skin: Bitmap, slim: Boolean): List<Face> {
    val legacy = skin.height * 2 == skin.width
    val aw = if (slim) 3f else 4f
    val faces = ArrayList<Face>()

    fun box(
        x0: Float, y0: Float, z0: Float, w: Float, h: Float, d: Float,
        u: Int, v: Int, inflate: Float = 0f, mirror: Boolean = false, layer: Boolean = false,
    ) {
        val a = floatArrayOf(x0 - inflate, y0 - inflate, z0 - inflate)
        val b = floatArrayOf(x0 + w + inflate, y0 + h + inflate, z0 + d + inflate)
        addBox(faces, skin, a, b, u, v, w.toInt(), h.toInt(), d.toInt(), mirror, if (layer) 0.01f else 0f)
    }

    // Base
    box(-4f, 24f, -4f, 8f, 8f, 8f, 0, 0) // cabeza
    box(-4f, 12f, -2f, 8f, 12f, 4f, 16, 16) // torso
    box(-4f - aw, 12f, -2f, aw, 12f, 4f, 40, 16) // brazo derecho
    box(-4f, 0f, -2f, 4f, 12f, 4f, 0, 16) // pierna derecha
    if (legacy) {
        box(4f, 12f, -2f, aw, 12f, 4f, 40, 16, mirror = true)
        box(0f, 0f, -2f, 4f, 12f, 4f, 0, 16, mirror = true)
    } else {
        box(4f, 12f, -2f, aw, 12f, 4f, 32, 48)
        box(0f, 0f, -2f, 4f, 12f, 4f, 16, 48)
    }
    // Capa exterior, un poco más grande (como en el juego)
    box(-4f, 24f, -4f, 8f, 8f, 8f, 32, 0, inflate = 0.5f, layer = true) // sombrero
    if (!legacy) {
        box(-4f, 12f, -2f, 8f, 12f, 4f, 16, 32, inflate = 0.25f, layer = true)
        box(-4f - aw, 12f, -2f, aw, 12f, 4f, 40, 32, inflate = 0.25f, layer = true)
        box(4f, 12f, -2f, aw, 12f, 4f, 48, 48, inflate = 0.25f, layer = true)
        box(-4f, 0f, -2f, 4f, 12f, 4f, 0, 32, inflate = 0.25f, layer = true)
        box(0f, 0f, -2f, 4f, 12f, 4f, 0, 48, inflate = 0.25f, layer = true)
    }
    return faces
}

private fun addBox(
    out: MutableList<Face>, skin: Bitmap, a: FloatArray, b: FloatArray,
    u: Int, v: Int, w: Int, h: Int, d: Int, mirror: Boolean, bias: Float,
) {
    val (x0, y0, z0) = a
    val (x1, y1, z1) = b
    fun p(x: Float, y: Float, z: Float) = floatArrayOf(x, y, z)
    // Regiones del desplegado: (u, v, ancho, alto)
    val top = intArrayOf(u + d, v, w, d)
    val bottom = intArrayOf(u + d + w, v, w, d)
    val right = intArrayOf(u, v + d, d, h) // lado derecho del jugador (-x)
    val front = intArrayOf(u + d, v + d, w, h)
    val left = intArrayOf(u + d + w, v + d, d, h) // lado izquierdo del jugador (+x)
    val back = intArrayOf(u + 2 * d + w, v + d, w, h)
    // En las skins viejas el brazo/pierna izquierdos son el espejo de los derechos.
    val negX = if (mirror) left else right
    val posX = if (mirror) right else left

    fun face(r: IntArray, tl: FloatArray, tr: FloatArray, bl: FloatArray, shade: Float) {
        val bmp = crop(skin, r, mirror) ?: return
        out += Face(bmp, arrayOf(tl, tr, bl), shade, bias)
    }
    face(front, p(x0, y1, z1), p(x1, y1, z1), p(x0, y0, z1), 0.92f)
    face(back, p(x1, y1, z0), p(x0, y1, z0), p(x1, y0, z0), 0.7f)
    face(negX, p(x0, y1, z0), p(x0, y1, z1), p(x0, y0, z0), 0.78f)
    face(posX, p(x1, y1, z1), p(x1, y1, z0), p(x1, y0, z1), 0.78f)
    face(top, p(x0, y1, z0), p(x1, y1, z0), p(x0, y1, z1), 1f)
    face(bottom, p(x0, y0, z1), p(x1, y0, z1), p(x0, y0, z0), 0.6f)
}

/** Recorte de una región (escalada para skins HD). null si queda afuera o es todo transparente. */
private fun crop(skin: Bitmap, r: IntArray, mirror: Boolean): Bitmap? {
    val k = skin.width / 64
    val x = r[0] * k
    val y = r[1] * k
    val w = r[2] * k
    val h = r[3] * k
    if (w <= 0 || h <= 0 || x + w > skin.width || y + h > skin.height) return null
    val px = IntArray(w * h)
    skin.getPixels(px, 0, w, x, y, w, h)
    if (px.all { it ushr 24 == 0 }) return null
    val m = Matrix()
    if (mirror) m.preScale(-1f, 1f)
    return Bitmap.createBitmap(skin, x, y, w, h, m, false)
}
