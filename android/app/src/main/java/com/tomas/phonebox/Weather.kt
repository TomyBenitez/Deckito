package com.tomas.phonebox

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Clima actual. `code` = código WMO (lo usa Open-Meteo); `at` = elapsedRealtime() al bajarlo. */
data class WeatherInfo(
    val temp: Float,
    val feels: Float?,
    val max: Float?,
    val min: Float?,
    val code: Int,
    val day: Boolean,
    val city: String?,
    val at: Long,
)

/**
 * Clima para el widget "weather": ubicación aproximada del celular (permiso de ubicación
 * aproximada, se pide recién al tocar el widget) + Open-Meteo (gratis, sin clave). La ubicación
 * se manda redondeada a 2 decimales (~1 km). Se actualiza cada 15 min mientras el widget está en
 * pantalla; si falla, reintenta al minuto.
 */
object WeatherRepo {
    private const val FRESH_MS = 15 * 60_000L
    private const val RETRY_MS = 60_000L

    private val _state = MutableStateFlow<WeatherInfo?>(null)
    val state: StateFlow<WeatherInfo?> = _state

    /** Por qué no hay clima (null = todo bien o todavía buscando). */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val http by lazy { OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build() }
    private val main = Handler(Looper.getMainLooper())
    private var busy = false
    private var lastTry = 0L

    fun hasPermission(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Actualiza si hace falta. Hilo principal. */
    fun refreshIfStale(ctx: Context) {
        val now = SystemClock.elapsedRealtime()
        val cur = _state.value
        if (busy || !hasPermission(ctx)) return
        if (cur != null && now - cur.at < FRESH_MS) return
        if (lastTry != 0L && now - lastTry < RETRY_MS) return
        busy = true
        lastTry = now
        val app = ctx.applicationContext
        locate(app) { loc ->
            if (loc == null) {
                busy = false
                _error.value = "Sin ubicación: activala en el celular"
            } else {
                fetch(app, loc)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun locate(ctx: Context, done: (Location?) -> Unit) {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER, LocationManager.GPS_PROVIDER)
        val last = providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
        // Para el clima alcanza con una ubicación de las últimas 3 horas.
        if (last != null && System.currentTimeMillis() - last.time < 3 * 3600_000L) {
            done(last)
            return
        }
        val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        if (provider == null) {
            done(last)
            return
        }
        var finished = false
        val finish = { l: Location? ->
            if (!finished) {
                finished = true
                done(l ?: last)
            }
        }
        val signal = CancellationSignal()
        LocationManagerCompat.getCurrentLocation(lm, provider, signal, ContextCompat.getMainExecutor(ctx)) { finish(it) }
        main.postDelayed({
            signal.cancel()
            finish(null)
        }, 20_000)
    }

    private fun fetch(ctx: Context, loc: Location) {
        val lat = String.format(Locale.US, "%.2f", loc.latitude)
        val lon = String.format(Locale.US, "%.2f", loc.longitude)
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,weather_code,is_day" +
            "&daily=temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=1"
        http.newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                main.post {
                    busy = false
                    _error.value = "No se pudo bajar el clima"
                }
            }

            // Hilo de OkHttp: acá también se busca el nombre de la ciudad (Geocoder bloquea).
            override fun onResponse(call: Call, response: Response) {
                val info = response.use { r -> if (r.isSuccessful) runCatching { parse(r.body!!.string()) }.getOrNull() else null }
                val city = if (info != null) cityName(ctx, loc) else null
                main.post {
                    busy = false
                    if (info == null) {
                        _error.value = "No se pudo bajar el clima"
                    } else {
                        _error.value = null
                        _state.value = info.copy(city = city ?: _state.value?.city)
                    }
                }
            }
        })
    }

    private fun parse(body: String): WeatherInfo {
        val o = JSONObject(body)
        val c = o.getJSONObject("current")
        val d = o.optJSONObject("daily")
        fun JSONObject.num(k: String) = optDouble(k).takeUnless { it.isNaN() }?.toFloat()
        fun first(k: String) = d?.optJSONArray(k)?.optDouble(0)?.takeUnless { it.isNaN() }?.toFloat()
        return WeatherInfo(
            temp = c.getDouble("temperature_2m").toFloat(),
            feels = c.num("apparent_temperature"),
            max = first("temperature_2m_max"),
            min = first("temperature_2m_min"),
            code = c.optInt("weather_code"),
            day = c.optInt("is_day", 1) == 1,
            city = null,
            at = SystemClock.elapsedRealtime(),
        )
    }

    private fun cityName(ctx: Context, loc: Location): String? = try {
        if (!Geocoder.isPresent()) {
            null
        } else {
            @Suppress("DEPRECATION")
            Geocoder(ctx, Locale("es", "AR")).getFromLocation(loc.latitude, loc.longitude, 1)
                ?.firstOrNull()?.let { it.locality ?: it.subAdminArea ?: it.adminArea }
        }
    } catch (_: Exception) {
        null
    }
}

/** Descripción del código WMO de Open-Meteo. */
fun weatherText(code: Int): String = when (code) {
    0 -> "Despejado"
    1 -> "Mayormente despejado"
    2 -> "Parcialmente nublado"
    3 -> "Nublado"
    45, 48 -> "Niebla"
    51, 53, 55 -> "Llovizna"
    56, 57 -> "Llovizna helada"
    61 -> "Lluvia leve"
    63 -> "Lluvia"
    65 -> "Lluvia fuerte"
    66, 67 -> "Lluvia helada"
    71, 73, 75 -> "Nieve"
    77 -> "Granizo fino"
    80, 81 -> "Chaparrones"
    82 -> "Chaparrones fuertes"
    85, 86 -> "Nevadas"
    95 -> "Tormenta"
    96, 99 -> "Tormenta con granizo"
    else -> "–"
}
