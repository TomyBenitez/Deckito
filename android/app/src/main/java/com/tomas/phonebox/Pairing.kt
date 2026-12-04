package com.tomas.phonebox

import android.content.Context
import android.net.Uri

/**
 * Vinculación por Wi-Fi, leída del QR del panel del agente:
 *   deckito://pair?h=192.168.1.3,10.0.0.5&p=8766&t=<token 64 hex>&f=<sha256 del certificado, 64 hex>
 * Las IP van en orden de preferencia; la app prueba una por una.
 */
data class Pairing(val hosts: List<String>, val port: Int, val token: String, val fingerprint: String) {

    companion object {
        private const val PREFS = "pairing"
        private val HEX64 = Regex("^[0-9a-f]{64}$")

        fun parse(text: String?): Pairing? {
            if (text.isNullOrBlank()) return null
            val u = try {
                Uri.parse(text.trim())
            } catch (_: Exception) {
                return null
            }
            if (u.scheme != "deckito" || u.host != "pair") return null
            val hosts = u.getQueryParameter("h")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            val port = u.getQueryParameter("p")?.toIntOrNull() ?: return null
            val token = u.getQueryParameter("t")?.lowercase() ?: return null
            val fp = u.getQueryParameter("f")?.lowercase() ?: return null
            if (hosts.isEmpty() || port !in 1..65535 || !HEX64.matches(token) || !HEX64.matches(fp)) return null
            return Pairing(hosts, port, token, fp)
        }

        fun load(ctx: Context): Pairing? {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val hosts = p.getString("hosts", null)?.split(',')?.filter { it.isNotEmpty() } ?: return null
            return Pairing(
                hosts,
                p.getInt("port", 0),
                p.getString("token", null) ?: return null,
                p.getString("fp", null) ?: return null,
            )
        }

        fun save(ctx: Context, pairing: Pairing?) {
            val e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (pairing == null) {
                e.clear()
            } else {
                e.putString("hosts", pairing.hosts.joinToString(","))
                    .putInt("port", pairing.port)
                    .putString("token", pairing.token)
                    .putString("fp", pairing.fingerprint)
            }
            e.apply()
        }
    }
}
