package com.kevintv.firetv

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.GregorianCalendar
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * TV guide. Downloaded from the provider (xmltv.php) every 12 hours while the app is open and
 * stream-parsed straight into a small SQLite file, keeping only the channels in the catalog.
 */
class Epg(ctx: Context, private val catalog: Catalog) {
    private val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(File(ctx.filesDir, "epg.db"), null)
    @Volatile var source: String? = null
        private set
    /** Bumped whenever the guide changes, so cached home rows know to rebuild. */
    @Volatile var generation = 0
        private set
    private val wake = Object()

    init {
        db.enableWriteAheadLogging()
        db.execSQL("CREATE TABLE IF NOT EXISTS prog(ch TEXT, s INTEGER, e INTEGER, t TEXT, d TEXT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS prog_ch ON prog(ch, s)")
        db.execSQL("CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT)")
        if (latestEnd() > now()) source = "provider (cached)"
    }

    private fun now() = System.currentTimeMillis() / 1000

    private fun meta(k: String): String? =
        db.rawQuery("SELECT v FROM meta WHERE k=?", arrayOf(k)).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun latestEnd(): Long =
        db.rawQuery("SELECT MAX(e) FROM prog", null).use { if (it.moveToFirst()) it.getLong(0) else 0 }

    /** Background loop: refresh when the saved guide is older than 12 hours (checked every 30 min). */
    fun start() {
        Thread({
            while (!catalog.ready && catalog.error == null) Thread.sleep(300)
            while (true) {
                try {
                    val fetched = meta("fetched")?.toLongOrNull() ?: 0
                    if (Config.login != null && now() - fetched >= 12 * 3600) refresh()
                } catch (e: Exception) {
                    Log.w("KevinTV", "Guide refresh failed: ${e.javaClass.simpleName} ${Config.redact(e.message).take(120)}")
                }
                synchronized(wake) { wake.wait(30 * 60 * 1000L) }
            }
        }, "epg").apply { isDaemon = true }.start()
    }

    /** Called after the login changes so the guide is fetched right away. */
    fun poke() {
        db.execSQL("DELETE FROM meta WHERE k='fetched'")
        synchronized(wake) { wake.notifyAll() }
    }

    private fun refresh() {
        val url = Config.xmltvUrl() ?: return
        val wanted = catalog.epgChannels()
        var conn = URL(url).openConnection() as HttpURLConnection
        var hops = 0
        while (true) {
            conn.setRequestProperty("User-Agent", Config.UA)
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            if (code in 300..399 && hops++ < 4) {   // http <-> https redirects aren't followed automatically
                val loc = conn.getHeaderField("Location") ?: throw java.io.IOException("redirect without location")
                val next = URL(conn.url, loc)
                conn.disconnect()
                conn = next.openConnection() as HttpURLConnection
                continue
            }
            if (code != 200) { conn.disconnect(); throw java.io.IOException("HTTP $code") }
            break
        }
        var count = 0
        try {
            val raw = PushbackInputStream(conn.inputStream.buffered(256 * 1024), 2)
            val magic = ByteArray(2)
            val n = raw.read(magic)
            if (n > 0) raw.unread(magic, 0, n)
            val input: InputStream = if (n == 2 && magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte()) GZIPInputStream(raw, 64 * 1024) else raw
            db.beginTransaction()
            try {
                db.execSQL("DROP TABLE IF EXISTS prog_new")
                db.execSQL("CREATE TABLE prog_new(ch TEXT, s INTEGER, e INTEGER, t TEXT, d TEXT)")
                count = parse(input, wanted)
                if (count > 0) {
                    db.execSQL("DROP INDEX IF EXISTS prog_ch")
                    db.execSQL("DROP TABLE prog")
                    db.execSQL("ALTER TABLE prog_new RENAME TO prog")
                    db.execSQL("CREATE INDEX prog_ch ON prog(ch, s)")
                    db.execSQL("INSERT OR REPLACE INTO meta VALUES('fetched', ?)", arrayOf(now().toString()))
                    db.setTransactionSuccessful()
                }
            } finally {
                db.endTransaction()
            }
        } finally {
            conn.disconnect()
        }
        if (count > 0) {
            source = "provider"
            generation++
            Log.i("KevinTV", "TV guide loaded from provider: $count programmes")
        }
    }

    private fun parse(input: InputStream, wanted: Set<String>?): Int {
        val p = Xml.newPullParser()
        try { p.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) } catch (_: Exception) {}
        p.setInput(input, null)
        val ins = db.compileStatement("INSERT INTO prog_new VALUES(?,?,?,?,?)")
        val cutoff = now() - 6 * 3600
        val cal = GregorianCalendar(TimeZone.getTimeZone("UTC"))
        var count = 0
        var keep = false
        var ch = ""; var st = 0L; var sp = 0L
        var title: String? = null; var desc: String? = null
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (p.name) {
                    "programme" -> {
                        ch = p.getAttributeValue(null, "channel") ?: ""
                        keep = wanted == null || ch in wanted
                        if (keep) {
                            st = xmltvTime(p.getAttributeValue(null, "start"), cal)
                            sp = xmltvTime(p.getAttributeValue(null, "stop"), cal)
                            keep = sp > cutoff
                        }
                        title = null; desc = null
                    }
                    "title" -> if (keep && title == null) title = text(p)
                    "desc" -> if (keep && desc == null) desc = text(p).take(300)
                }
            } else if (ev == XmlPullParser.END_TAG && p.name == "programme" && keep) {
                ins.bindString(1, ch); ins.bindLong(2, st); ins.bindLong(3, sp)
                ins.bindString(4, title ?: ""); ins.bindString(5, desc ?: "")
                ins.executeInsert()
                count++
                keep = false
            }
            ev = p.next()
        }
        return count
    }

    /** Text content of the current element (tolerates nested markup). Leaves the parser on its end tag. */
    private fun text(p: XmlPullParser): String {
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.TEXT -> sb.append(p.text)
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return sb.toString()
            }
        }
        return sb.toString()
    }

    /** "20261126153000 +0100" -> unix seconds. */
    private fun xmltvTime(raw: String?, cal: GregorianCalendar): Long {
        val s = (raw ?: "").trim()
        if (s.length < 14) return 0
        for (i in 0 until 14) if (s[i] !in '0'..'9') return 0
        cal.clear()
        cal.set(s.substring(0, 4).toInt(), s.substring(4, 6).toInt() - 1, s.substring(6, 8).toInt(),
            s.substring(8, 10).toInt(), s.substring(10, 12).toInt(), s.substring(12, 14).toInt())
        var ts = cal.timeInMillis / 1000
        val tz = s.substring(14).trim()
        if (tz.length >= 5 && (tz[0] == '+' || tz[0] == '-')) {
            val h = tz.substring(1, 3).toIntOrNull()
            val m = tz.substring(3, 5).toIntOrNull()
            if (h != null && m != null) ts -= (if (tz[0] == '+') 1 else -1) * (h * 3600L + m * 60L)
        }
        return ts
    }

    /** What's on now and next on a guide channel, as the [now, next] pair the page expects (or null). */
    fun nowNext(ch: String): Pair<JSONObject, JSONObject?>? {
        val now = now()
        try {
            val cur = db.rawQuery("SELECT s,e,t,d FROM prog WHERE ch=? AND s<=? AND e>? ORDER BY s LIMIT 1",
                arrayOf(ch, now.toString(), now.toString())).use {
                if (!it.moveToFirst()) return null
                JSONObject().put("t", it.getString(2)).put("s", it.getLong(0)).put("e", it.getLong(1)).put("d", it.getString(3))
            }
            val next = db.rawQuery("SELECT s,e,t FROM prog WHERE ch=? AND s>? ORDER BY s LIMIT 1",
                arrayOf(ch, cur.getLong("s").toString())).use {
                if (it.moveToFirst()) JSONObject().put("t", it.getString(2)).put("s", it.getLong(0)).put("e", it.getLong(1)) else null
            }
            return Pair(cur, next)
        } catch (_: Exception) {
            return null   // guide table being swapped
        }
    }

    /** Guide channels that have something on right now. */
    fun onNow(): Set<String> {
        val now = now().toString()
        val out = HashSet<String>()
        try {
            db.rawQuery("SELECT DISTINCT ch FROM prog WHERE s<=? AND e>?", arrayOf(now, now)).use {
                while (it.moveToNext()) out.add(it.getString(0))
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun schedule(ch: String, hours: Int = 12): JSONArray {
        val now = now()
        val out = JSONArray()
        try {
            db.rawQuery("SELECT s,e,t,d FROM prog WHERE ch=? AND e>? AND s<? ORDER BY s",
                arrayOf(ch, now.toString(), (now + hours * 3600).toString())).use {
                while (it.moveToNext())
                    out.put(JSONObject().put("t", it.getString(2)).put("s", it.getLong(0)).put("e", it.getLong(1)).put("d", it.getString(3)))
            }
        } catch (_: Exception) {
        }
        return out
    }
}
