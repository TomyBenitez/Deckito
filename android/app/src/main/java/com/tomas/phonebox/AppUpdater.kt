package com.tomas.phonebox

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Actualización de la app desde los Releases de GitHub. Android no deja que una app se instale
 * sola: se avisa, se baja el APK (verificando SHA-256 y que esté firmado con la misma clave) y se
 * abre el instalador del sistema, donde el usuario toca "Actualizar".
 *
 * Las versiones de Android Studio (debuggable) no se ofrecen a actualizar: tienen otra firma y
 * pisarían lo que se está desarrollando.
 */
object AppUpdater {
    private const val REPO = "TomyBenitez/Deckito"
    private const val EVERY_MS = 6 * 3600_000L
    private const val PREFS = "phonebox_update"

    sealed class State {
        data object Idle : State()
        data object Checking : State()
        data object UpToDate : State()
        data class Available(val version: String, val url: String, val sha256: String?, val size: Long) : State()
        data class Downloading(val version: String, val progress: Float) : State()
        /**
         * Bajado y verificado: falta instalar. `needsPermission` = hay que permitir "instalar apps
         * desconocidas" para Deckito (se abrió esa pantalla) y volver a tocar Instalar.
         */
        data class Ready(val version: String, val file: File, val needsPermission: Boolean) : State()
        data class Error(val msg: String, val retry: Available?) : State()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    /** Versión que el usuario dejó para más tarde (no se vuelve a avisar hasta que salga otra). */
    private val _dismissed = MutableStateFlow<String?>(null)
    val dismissed: StateFlow<String?> = _dismissed

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).addInterceptor(PcNet).build()
    }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var busy = false

    fun currentVersion(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"

    fun isDevBuild(ctx: Context) = ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    fun dismiss(ctx: Context, version: String) {
        _dismissed.value = version
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("dismissed", version).apply()
    }

    /** Busca si pasaron 6 h desde la última vez (o siempre, con `force`). Hilo principal. */
    fun checkIfDue(ctx: Context, force: Boolean = false) {
        val app = ctx.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (_dismissed.value == null) _dismissed.value = prefs.getString("dismissed", null)
        if (busy || isDevBuild(app)) return
        if (_state.value is State.Downloading || _state.value is State.Ready) return
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong("checked", 0) < EVERY_MS && _state.value !is State.Idle) return
        busy = true
        prefs.edit().putLong("checked", now).apply()
        _state.value = State.Checking
        Thread {
            val result = runCatching { fetchLatest(currentVersion(app)) }
            main.post {
                busy = false
                _state.value = result.getOrElse { State.Error("No se pudo buscar actualizaciones", null) }
            }
        }.start()
    }

    private fun fetchLatest(current: String): State {
        val req = Request.Builder().url("https://api.github.com/repos/$REPO/releases/latest")
            .header("Accept", "application/vnd.github+json").header("User-Agent", "Deckito-Android/$current").build()
        val body = http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("GitHub ${r.code}")
            r.body!!.string()
        }
        val o = JSONObject(body)
        val tag = o.optString("tag_name")
        if (!newer(tag, current)) return State.UpToDate
        val assets = o.optJSONArray("assets") ?: return State.UpToDate
        val prefix = "https://github.com/$REPO/releases/download/"
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val url = a.optString("browser_download_url")
            if (!a.optString("name").endsWith(".apk") || !url.startsWith(prefix)) continue
            val sha = a.optString("digest").removePrefix("sha256:").lowercase().takeIf { it.length == 64 }
            return State.Available(tag.trimStart('v', 'V'), url, sha, a.optLong("size"))
        }
        return State.UpToDate
    }

    private fun parse(v: String) = v.trim().trimStart('v', 'V').split('.', '-', '+').take(3).map { it.toIntOrNull() ?: -1 }
        .let { it + List(3 - it.size) { 0 } }

    fun newer(latest: String, current: String): Boolean {
        val l = parse(latest)
        val c = parse(current)
        if (l[0] < 0) return false
        for (i in 0..2) if (l[i] != c[i]) return l[i] > c[i]
        return false
    }

    /** Baja el APK y abre el instalador. Hilo principal. */
    fun download(ctx: Context, a: State.Available) {
        if (busy) return
        busy = true
        val app = ctx.applicationContext
        _state.value = State.Downloading(a.version, 0f)
        Thread {
            val res = runCatching {
                // Android 5–6 no tiene FileProvider para el instalador: carpeta externa propia (la puede leer).
                val dir = File(if (Build.VERSION.SDK_INT < 24) app.externalCacheDir ?: app.cacheDir else app.cacheDir, "updates")
                dir.mkdirs()
                dir.listFiles()?.forEach { it.delete() }
                val file = File(dir, "deckito-${a.version}.apk")
                val md = MessageDigest.getInstance("SHA-256")
                val req = Request.Builder().url(a.url).header("User-Agent", "Deckito-Android").build()
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw java.io.IOException("la descarga falló (${r.code})")
                    val body = r.body!!
                    val total = body.contentLength().takeIf { it > 0 } ?: a.size
                    var done = 0L
                    var last = 0L
                    body.byteStream().use { input ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                md.update(buf, 0, n)
                                done += n
                                if (total > 0 && done - last > 128 * 1024) {
                                    last = done
                                    val p = done.toFloat() / total
                                    main.post { _state.value = State.Downloading(a.version, p.coerceIn(0f, 1f)) }
                                }
                            }
                        }
                    }
                }
                val got = md.digest().joinToString("") { "%02x".format(it) }
                if (a.sha256 != null && got != a.sha256) {
                    file.delete()
                    throw java.io.IOException("la descarga no coincide con la publicada")
                }
                checkSignature(app, file)
                file
            }
            main.post {
                busy = false
                res.onSuccess { install(app, a.version, it) }
                    .onFailure { _state.value = State.Error("No se pudo actualizar: ${it.message}", a) }
            }
        }.start()
    }

    /** El APK tiene que estar firmado con la misma clave que la app instalada (si no, Android no lo instala). */
    @Suppress("DEPRECATION")
    private fun checkSignature(ctx: Context, file: File) {
        val pm = ctx.packageManager
        val flag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        fun sigs(p: PackageInfo?) = if (Build.VERSION.SDK_INT >= 28) {
            p?.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
        } else {
            p?.signatures?.map { it.toCharsString() }?.toSet()
        }
        val mine = sigs(pm.getPackageInfo(ctx.packageName, flag))
        val theirs = sigs(pm.getPackageArchiveInfo(file.path, flag))
        if (theirs == null || theirs.isEmpty() || theirs != mine || pm.getPackageArchiveInfo(file.path, 0)?.packageName != ctx.packageName) {
            file.delete()
            throw java.io.IOException("el APK no está firmado igual que esta app (si la instalaste desde Android Studio, desinstalala y bajá la del Release)")
        }
    }

    /** Abre el instalador del sistema. Hilo principal. */
    fun install(ctx: Context, version: String, file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            _state.value = State.Ready(version, file, needsPermission = true)
            runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return
        }
        val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", file) else Uri.fromFile(file)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { ctx.startActivity(intent) }
            .onSuccess { _state.value = State.Ready(version, file, needsPermission = false) } // si cancela, queda "Instalar"
            .onFailure { _state.value = State.Error("No se pudo abrir el instalador", null) }
    }
}
