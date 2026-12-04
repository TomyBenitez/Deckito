package com.tomas.phonebox

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Internet de la PC cuando el celular no tiene (datos apagados, Wi-Fi sin salida, solo el cable).
 *
 * Interceptor de OkHttp para todo lo que la app baja de internet (noticias, clima, imágenes,
 * actualizaciones): si el celular no tiene una red con internet comprobada, o si el pedido directo
 * falla, lo pide al agente (`GET /fetch?url=…`, ver `fetch.rs`) por la misma vía de la conexión
 * actual: USB (`http://127.0.0.1:8765`, con `X-Deckito`) o Wi-Fi vinculado (`https://<ip>:<puerto>`
 * con el certificado fijado y el token). Solo GET a https.
 */
object PcNet : Interceptor {
    /** Por dónde se llega al agente ahora (null = sin conexión). Lo actualiza AgentClient. */
    class Route(val base: String, client: OkHttpClient, val token: String?) {
        // La PC baja todo antes de contestar (un APK tarda): tiempos largos.
        val client: OkHttpClient = client.newBuilder()
            .pingInterval(0, TimeUnit.SECONDS)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(150, TimeUnit.SECONDS)
            .callTimeout(160, TimeUnit.SECONDS)
            .build()
    }

    @Volatile var route: Route? = null
    @Volatile private var connectivity: ConnectivityManager? = null

    fun init(ctx: Context) {
        connectivity = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    /** ¿El celular tiene internet propio? (red "validada" por Android). Si no se sabe, se supone que sí. */
    private fun phoneOnline(): Boolean = runCatching {
        val cm = connectivity ?: return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            return cm.activeNetworkInfo?.isConnected == true
        }
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val r = route
        if (r == null || req.method != "GET" || !req.url.isHttps) return chain.proceed(req)
        if (!phoneOnline()) return viaPc(req, r)
        return try {
            chain.proceed(req)
        } catch (e: IOException) {
            if (chain.call().isCanceled()) throw e
            try {
                viaPc(req, r)
            } catch (_: IOException) {
                throw e
            }
        }
    }

    private fun viaPc(req: Request, r: Route): Response {
        val url = "${r.base}/fetch".toHttpUrl().newBuilder().addQueryParameter("url", req.url.toString()).build()
        val b = Request.Builder().url(url).header("X-Deckito", "1")
        req.header("User-Agent")?.let { b.header("User-Agent", it) }
        req.header("Accept")?.let { b.header("Accept", it) }
        r.token?.let { b.header("Authorization", "Bearer $it") }
        val resp = r.client.newCall(b.build()).execute()
        // Para quien pidió, es la respuesta de su URL.
        return resp.newBuilder().request(req).build()
    }
}
