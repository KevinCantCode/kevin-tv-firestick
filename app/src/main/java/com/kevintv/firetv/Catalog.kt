package com.kevintv.firetv

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The catalog (movies, shows, episodes, live channels) as a read-only SQLite database.
 * tools/build_catalog.py builds it from the web app's catalog.json.gz; it ships inside the APK
 * and is copied to app storage on first launch (and again whenever the app is updated).
 */
class Catalog(private val ctx: Context) {
    @Volatile var ready = false
        private set
    @Volatile var error: String? = null
        private set
    private lateinit var db: SQLiteDatabase
    private val metaCache = HashMap<String, String?>()

    fun load() {
        val t0 = System.currentTimeMillis()
        try {
            val stamp = ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
            val file = File(ctx.filesDir, "catalog-$stamp.db")
            if (!file.exists()) {
                ctx.filesDir.listFiles()?.filter { it.name.startsWith("catalog-") }?.forEach { it.delete() }
                val tmp = File(ctx.filesDir, "catalog.tmp")
                ctx.assets.open("catalog.db").use { i -> tmp.outputStream().use { o -> i.copyTo(o, 256 * 1024) } }
                if (!tmp.renameTo(file)) throw java.io.IOException("could not store the catalog")
            }
            db = SQLiteDatabase.openDatabase(file.path, null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            ready = true
            Log.i("KevinTV", "Catalog ready (${System.currentTimeMillis() - t0} ms)")
        } catch (e: Exception) {
            error = "Could not open the catalog (${e.javaClass.simpleName})"
            Log.e("KevinTV", error, e)
        }
    }

    // ---------------------------------------------------------------- helpers
    fun <T> rows(sql: String, args: List<Any?> = emptyList(), fn: (Cursor) -> T): List<T> {
        val out = ArrayList<T>()
        db.rawQuery(sql, args.map { it?.toString() }.toTypedArray()).use { c -> while (c.moveToNext()) out.add(fn(c)) }
        return out
    }

    fun <T> one(sql: String, args: List<Any?>, fn: (Cursor) -> T): T? = rows(sql, args, fn).firstOrNull()

    fun meta(k: String): String? = synchronized(metaCache) {
        metaCache.getOrPut(k) { one("SELECT v FROM meta WHERE k=?", listOf(k)) { it.getString(0) } }
    }

    private fun Cursor.str(i: Int): Any = if (isNull(i)) JSONObject.NULL else getString(i)
    private fun Cursor.int(i: Int): Any = if (isNull(i)) JSONObject.NULL else getLong(i)
    private fun Cursor.num(i: Int): Any = if (isNull(i)) JSONObject.NULL else getDouble(i)

    // ---------------------------------------------------------------- movies
    val M = "id,t,y,p,r,g,x,a,tm"
    fun movie(c: Cursor): JSONObject = JSONObject().put("k", "m").put("id", c.getString(0)).put("t", c.getString(1))
        .put("y", c.int(2)).put("p", c.str(3)).put("r", c.num(4)).put("g", c.getString(5)).put("x", c.str(6))

    fun movieFull(id: String): JSONObject? = one("SELECT $M FROM movies WHERE id=?", listOf(id)) { c ->
        movie(c).put("a", c.int(7)).put("tm", c.str(8))
    }

    // ---------------------------------------------------------------- shows
    val S = "id,t,y,c,b,r,g,ne,ns,pl,gr,cast_,lm"
    fun show(c: Cursor): JSONObject = JSONObject().put("k", "s").put("id", c.getString(0)).put("t", c.getString(1))
        .put("y", c.int(2)).put("p", c.str(3)).put("b", c.str(4)).put("r", c.num(5)).put("g", c.getString(6))
        .put("ne", c.int(7)).put("ns", c.int(8))

    fun showLight(id: String): JSONObject? = one("SELECT $S FROM shows WHERE id=?", listOf(id)) { show(it) }

    fun showFull(id: String): JSONObject? {
        val o = one("SELECT $S FROM shows WHERE id=?", listOf(id)) { c ->
            show(c).put("pl", c.str(9)).put("gr", c.str(10)).put("cast", c.str(11)).put("lm", c.int(12))
        } ?: return null
        val seasons = JSONObject()
        db.rawQuery("SELECT season,id,n,t,x,p,d,pl FROM episodes WHERE show_id=? ORDER BY flat", arrayOf(id)).use { c ->
            while (c.moveToNext()) {
                val sn = c.getString(0)
                var arr = seasons.optJSONArray(sn)
                if (arr == null) { arr = JSONArray(); seasons.put(sn, arr) }
                arr.put(JSONObject().put("id", c.getString(1)).put("n", c.int(2)).put("t", c.str(3)).put("x", c.str(4))
                    .put("p", c.str(5)).put("d", c.int(6)).put("pl", c.str(7)))
            }
        }
        return o.put("seasons", seasons)
    }

    // ---------------------------------------------------------------- live
    val L = "id,n,l,g,x,e"
    class Chan(val id: String, val n: String, val l: String?, val g: String, val x: String?, val e: String?)
    fun chan(c: Cursor) = Chan(c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getString(2),
        c.getString(3), if (c.isNull(4)) null else c.getString(4), if (c.isNull(5)) null else c.getString(5))

    /** Guide channel ids used by the catalog's live channels (the only ones worth keeping from the guide). */
    fun epgChannels(): Set<String>? =
        rows("SELECT DISTINCT e FROM live WHERE e IS NOT NULL") { it.getString(0) }.toHashSet().ifEmpty { null }
}
