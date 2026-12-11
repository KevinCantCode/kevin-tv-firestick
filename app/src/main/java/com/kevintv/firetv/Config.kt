package com.kevintv.firetv

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONObject
import java.net.URLEncoder

/** Provider login. Seeded from the copy baked into the app, changeable on the setup screen. */
object Config {
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) KevinTV/1.0"
    const val VERSION = "1.0"

    class Login(val base: String, val username: String, val password: String)

    private lateinit var prefs: SharedPreferences
    @Volatile var login: Login? = null
        private set

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("config", Context.MODE_PRIVATE)
        // Import the baked-in login once per distinct baked value (so a rebuilt app with a new
        // login takes effect, but "forget" or a login typed on the TV isn't overwritten each launch).
        try {
            val raw = ctx.assets.open("default_config.json").use { it.readBytes().toString(Charsets.UTF_8) }
            val stamp = raw.hashCode().toString()
            if (prefs.getString("seed", null) != stamp) {
                val j = JSONObject(raw)
                val l = Login(j.optString("base"), j.optString("username"), j.optString("password"))
                if (l.base.isNotEmpty() && l.username.isNotEmpty() && l.password.isNotEmpty()) save(l)
                prefs.edit().putString("seed", stamp).apply()
            }
        } catch (_: Exception) {
            // no baked login: the setup screen will ask for it
        }
        login = read()
    }

    private fun read(): Login? {
        val b = prefs.getString("base", "") ?: ""
        val u = prefs.getString("username", "") ?: ""
        val p = prefs.getString("password", "") ?: ""
        return if (b.isNotEmpty() && u.isNotEmpty() && p.isNotEmpty()) Login(b, u, p) else null
    }

    fun save(l: Login) {
        prefs.edit().putString("base", l.base).putString("username", l.username).putString("password", l.password).apply()
        login = l
    }

    fun forget() {
        prefs.edit().remove("base").remove("username").remove("password").apply()
        login = null
    }

    /** Accepts the provider get.php / player_api.php link, or a .../live/user/pass/123.ts style link. */
    fun parseM3uLink(link: String): Login {
        val u = Uri.parse(link.trim())
        val scheme = u.scheme ?: ""
        if ((scheme != "http" && scheme != "https") || u.host.isNullOrEmpty())
            throw IllegalArgumentException("That doesn't look like a link. It should start with http://")
        var user = ""
        var pw = ""
        try {
            user = u.getQueryParameter("username") ?: ""
            pw = u.getQueryParameter("password") ?: ""
        } catch (_: Exception) {
        }
        if (user.isEmpty() || pw.isEmpty()) {
            val parts = u.pathSegments
            if (parts.size >= 3 && parts[0] in setOf("live", "movie", "series")) {
                user = parts[1]; pw = parts[2]
            }
        }
        if (user.isEmpty() || pw.isEmpty())
            throw IllegalArgumentException("The link needs to include username=... and password=...")
        return Login("$scheme://${u.encodedAuthority}", user, pw)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun streamUrl(kind: String, id: String, ext: String): String? {
        val c = login ?: return null
        return "${c.base}/$kind/${enc(c.username)}/${enc(c.password)}/$id.$ext"
    }

    fun apiUrl(l: Login? = login): String? {
        val c = l ?: return null
        return "${c.base}/player_api.php?username=${enc(c.username)}&password=${enc(c.password)}"
    }

    fun xmltvUrl(): String? {
        val c = login ?: return null
        return "${c.base}/xmltv.php?username=${enc(c.username)}&password=${enc(c.password)}"
    }

    /** Keeps the login out of anything we log. */
    fun redact(s: String?): String {
        var out = s ?: ""
        login?.let { out = out.replace(it.username, "***").replace(it.password, "***") }
        return out
    }
}
