package com.kevintv.firetv

import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * The same /api/... endpoints the web app's Python server exposes, answered from the on-device
 * catalog. The page (assets/web/app.js) calls these exactly as it does in a browser.
 */
class Api(private val cat: Catalog, private val epg: Epg, private val prof: Profiles) {
    class Resp(val code: Int, val body: String)

    companion object {
        private val FILLER_GROUPS = setOf("DramaBite", "Tabii", "Turkish", "Multi Sub", "Biblical")
        private val MOVIE_ROWS = listOf("New Releases", "Action", "Comedy", "Thriller", "Horror", "Sci-Fi", "Crime", "Romance",
            "Animation", "Kids", "Documentary", "Classic", "Christmas", "Sports", "4K")
        private val SHOW_ROWS = listOf("Drama", "Crime", "Comedy", "Sci-Fi", "Action", "Mystery", "Reality", "Animation", "Anime",
            "Documentary", "Family", "Western", "War", "4K")
        private val LIVE_ROWS = listOf("EN | Sports", "EN | News", "EN | Entertainment", "EN | Kids", "EN | Documentary", "EN | Cinema")
        private val MOVIE_ROW_LABEL = mapOf("New Releases" to "New Release Movies", "Kids" to "Kids & Family Movies",
            "Classic" to "Classics", "Christmas" to "Holiday Movies", "Sports" to "Sports Movies & Docs", "4K" to "Movies in 4K")
        private val NOT_FOUND = Resp(404, "{\"error\":\"not found\"}")
        private val NORM_STRIP = Regex("[^a-z0-9\\u4e00-\\u9fff ]+")
        private val SPACES = Regex("\\s+")

        fun norm(s: String?): String =
            SPACES.replace(NORM_STRIP.replace((s ?: "").lowercase(Locale.ROOT), " "), " ").trim()
    }

    private fun ok(o: Any) = Resp(200, o.toString())

    // ---------------------------------------------------------------- GET
    fun get(path: String, u: Uri): Resp {
        fun qs(name: String, def: String = "") = try { u.getQueryParameter(name) } catch (_: Exception) { null } ?: def
        fun qi(name: String, def: Int, lo: Int = 0, hi: Int = 1_000_000_000) =
            (qs(name).toIntOrNull() ?: def).coerceIn(lo, hi)

        if (path == "status") {
            val o = JSONObject().put("configured", Config.login != null).put("ready", cat.ready)
                .put("error", cat.error ?: JSONObject.NULL).put("ffmpeg", false)
                .put("epg", epg.source ?: JSONObject.NULL).put("version", Config.VERSION).put("tv", true)
            if (cat.ready) {
                o.put("counts", cat.meta("counts")?.let { JSONObject(it) } ?: JSONObject.NULL)
                o.put("generated", cat.meta("generated")?.let { JSONArray("[$it]").opt(0) } ?: JSONObject.NULL)
            }
            return ok(o)
        }
        if (path == "profiles")
            return ok(JSONObject().put("profiles", prof.list()).put("colors", JSONArray(Profiles.COLORS)))
        Regex("^profile/(\\w+)/data$").find(path)?.let { m ->
            return prof.data(m.groupValues[1])?.let { ok(it) } ?: NOT_FOUND
        }
        if (!cat.ready)
            return Resp(503, JSONObject().put("loading", true).put("error", cat.error ?: JSONObject.NULL).toString())

        when {
            path == "home" -> return ok(home())
            path == "movies/genres" -> return Resp(200, cat.meta("movie_genres") ?: "[]")
            path == "shows/genres" -> return Resp(200, cat.meta("show_genres") ?: "[]")
            path == "live/groups" -> return Resp(200, cat.meta("live_groups") ?: "[]")
            path == "movies" || path == "shows" -> {
                val g = qs("genre"); val sort = qs("sort", "new")
                val off = qi("offset", 0); val lim = qi("limit", 60, 1, 200)
                val movies = path == "movies"
                val table = if (movies) "movies" else "shows"
                val recent = if (movies) "a" else "lm"
                // Tie-breaks keep the web app's order: its sorts are stable over "recently added".
                val order = when {
                    sort == "top" -> "COALESCE(r,0) DESC, $recent DESC, ord"
                    sort == "az" -> "tl, $recent DESC, ord"
                    sort == "year" && movies -> "COALESCE(y,0) DESC, $recent DESC, ord"
                    else -> "$recent DESC, ord"
                }
                val where = if (g.isNotEmpty()) "WHERE g=?" else ""
                val args = if (g.isNotEmpty()) listOf(g) else emptyList()
                val total = cat.one("SELECT COUNT(*) FROM $table $where", args) { it.getInt(0) } ?: 0
                val items = cat.rows("SELECT ${if (movies) cat.M else cat.S} FROM $table $where ORDER BY $order LIMIT $lim OFFSET $off", args) {
                    if (movies) cat.movie(it) else cat.show(it)
                }
                return ok(JSONObject().put("total", total).put("items", JSONArray(items)))
            }
            path.startsWith("movie/") -> {
                val o = cat.movieFull(path.substring(6)) ?: return NOT_FOUND
                val more = cat.rows("SELECT ${cat.M} FROM movies WHERE g=? ORDER BY a DESC, ord LIMIT 40", listOf(o.getString("g"))) { cat.movie(it) }
                    .filter { it.getString("id") != o.getString("id") }.take(24)
                return ok(o.put("more", JSONArray(more)))
            }
            path.startsWith("show/") -> return cat.showFull(path.substring(5))?.let { ok(it) } ?: NOT_FOUND
            path == "live" -> {
                val g = qs("group")
                val off = qi("offset", 0); val lim = qi("limit", 80, 1, 300)
                val where = if (g.isNotEmpty()) "WHERE g=?" else ""
                val args = if (g.isNotEmpty()) listOf(g) else emptyList()
                val total = cat.one("SELECT COUNT(*) FROM live $where", args) { it.getInt(0) } ?: 0
                val items = cat.rows("SELECT ${cat.L} FROM live $where ORDER BY ord LIMIT $lim OFFSET $off", args) { cat.chan(it) }
                return ok(JSONObject().put("total", total).put("items", JSONArray(items.map { live(it) })))
            }
            path.startsWith("channel/") -> {
                val c = cat.one("SELECT ${cat.L} FROM live WHERE id=?", listOf(path.substring(8))) { cat.chan(it) } ?: return NOT_FOUND
                return ok(live(c).put("schedule", if (c.e != null) epg.schedule(c.e) else JSONArray()))
            }
            path == "search" -> return ok(search(qs("q"), qi("limit", 40, 1, 200)))
            path.startsWith("episode/") -> return episode(path.substring(8))?.let { ok(it) } ?: NOT_FOUND
        }
        return NOT_FOUND
    }

    private fun live(c: Catalog.Chan, withEpg: Boolean = true): JSONObject {
        val o = JSONObject().put("k", "l").put("id", c.id).put("t", c.n).put("p", c.l ?: JSONObject.NULL)
            .put("g", c.g).put("x", c.x ?: JSONObject.NULL)
        if (withEpg && c.e != null) epg.nowNext(c.e)?.let { o.put("now", it.first).put("next", it.second ?: JSONObject.NULL) }
        return o
    }

    private fun episode(eid: String): JSONObject? {
        class Ep(val show: String, val season: String, val flat: Int, val n: Any?, val t: Any?, val x: Any?)
        fun v(c: android.database.Cursor, i: Int): Any = if (c.isNull(i)) JSONObject.NULL else if (c.getType(i) == android.database.Cursor.FIELD_TYPE_INTEGER) c.getLong(i) else c.getString(i)
        val e = cat.one("SELECT show_id,season,flat,n,t,x FROM episodes WHERE id=?", listOf(eid)) {
            Ep(it.getString(0), it.getString(1), it.getInt(2), v(it, 3), v(it, 4), v(it, 5))
        } ?: return null
        val show = cat.showLight(e.show) ?: return null
        val next = cat.one("SELECT id,season,n,t,x FROM episodes WHERE show_id=? AND flat=?", listOf(e.show, e.flat + 1)) {
            JSONObject().put("id", it.getString(0)).put("season", it.getString(1)).put("n", v(it, 2)).put("t", v(it, 3)).put("x", v(it, 4))
        }
        return JSONObject().put("show", show).put("season", e.season).put("id", eid).put("n", e.n).put("t", e.t)
            .put("x", e.x).put("next", next ?: JSONObject.NULL)
    }

    // ---------------------------------------------------------------- search
    private fun search(q: String, limit: Int): JSONObject {
        val nq = norm(q)
        val out = JSONObject()
        if (nq.isEmpty()) return out.put("movies", JSONArray()).put("shows", JSONArray()).put("live", JSONArray())
        val toks = nq.split(" ")
        fun score(name: String) = when {
            name == nq -> 0
            name.startsWith(nq) -> 1
            (" $name").contains(" $nq") -> 2
            else -> 3
        }
        fun ids(table: String): List<String> {
            val where = toks.joinToString(" AND ") { "q LIKE ?" }
            return cat.rows("SELECT id,q FROM $table WHERE $where ORDER BY ord", toks.map { "%$it%" }) { Pair(it.getString(0), it.getString(1)) }
                .sortedWith(compareBy({ score(it.second) }, { it.second.length })).take(limit).map { it.first }
        }
        out.put("movies", JSONArray(ids("movies").mapNotNull { id -> cat.one("SELECT ${cat.M} FROM movies WHERE id=?", listOf(id)) { cat.movie(it) } }))
        out.put("shows", JSONArray(ids("shows").mapNotNull { id -> cat.showLight(id) }))
        out.put("live", JSONArray(ids("live").mapNotNull { id -> cat.one("SELECT ${cat.L} FROM live WHERE id=?", listOf(id)) { cat.chan(it) } }.map { live(it) }))
        return out
    }

    // ---------------------------------------------------------------- home rows
    private var homeCache: JSONObject? = null
    private var homeAt = 0L
    private var homeGen = -1

    @Synchronized private fun home(): JSONObject {
        val nowMs = System.currentTimeMillis()
        homeCache?.let { if (nowMs - homeAt < 300_000 && homeGen == epg.generation) return it }
        val gen = epg.generation
        val rows = JSONArray()
        fun row(id: String, title: String, more: String?, items: List<JSONObject>, kind: String? = null) {
            val r = JSONObject().put("id", id).put("title", title)
            if (more != null) r.put("more", more)
            if (kind != null) r.put("kind", kind)
            rows.put(r.put("items", JSONArray(items)))
        }
        val goodNewMovies = cat.rows("SELECT ${cat.M} FROM movies WHERE p IS NOT NULL AND r>=6.0 ORDER BY a DESC, ord LIMIT 60") { cat.movie(it) }
            .filter { it.getString("g") !in FILLER_GROUPS }
        val filler = FILLER_GROUPS.joinToString(",") { "'$it'" }
        class NewShow(val o: JSONObject, val pl: String?)
        val newShows = cat.rows("SELECT ${cat.S} FROM shows WHERE c IS NOT NULL AND g NOT IN ($filler) ORDER BY lm DESC, ord LIMIT 60") {
            NewShow(cat.show(it), if (it.isNull(9)) null else it.getString(9))
        }
        val thisYear = Calendar.getInstance().get(Calendar.YEAR)
        var hero = ArrayList<JSONObject>()
        newShows.filter { !it.o.isNull("b") && it.pl != null && it.o.optInt("y", 0) >= thisYear - 3 }.take(4)
            .forEach { hero.add(JSONObject(it.o.toString()).put("pl", it.pl)) }
        goodNewMovies.take(4).forEach { hero.add(it) }
        val a = hero.take(4); val b = hero.drop(4)
        val mixed = ArrayList<JSONObject>()
        for (i in 0 until minOf(a.size, b.size)) { mixed.add(a[i]); mixed.add(b[i]) }
        mixed.addAll(hero.drop(8))
        hero = mixed

        row("continue", "Continue Watching", null, emptyList())
        row("new-movies", "New Movies", "#/movies?sort=new", goodNewMovies.take(30))
        row("new-shows", "New Episodes & Updated Shows", "#/shows?sort=new", newShows.take(30).map { it.o })
        row("top-movies", "Top Rated Movies", "#/movies?sort=top",
            cat.rows("SELECT ${cat.M} FROM movies WHERE top IS NOT NULL ORDER BY top LIMIT 30") { cat.movie(it) })
        row("top-shows", "Top Rated Shows", "#/shows?sort=top",
            cat.rows("SELECT ${cat.S} FROM shows WHERE top IS NOT NULL ORDER BY top LIMIT 30") { cat.show(it) })

        // Live row: round-robin across the main groups, channels with a programme on now, one per channel family.
        val onNow = epg.onNow()
        val groups = LIVE_ROWS.map { g -> cat.rows("SELECT ${cat.L} FROM live WHERE g=? ORDER BY ord", listOf(g)) { cat.chan(it) } }
        val pools = groups.map { ArrayDeque(it.filter { c -> c.e != null && c.e in onNow }) }
        val lv = ArrayList<Catalog.Chan>()
        val seen = HashSet<String>()
        val nonAZ = Regex("[^A-Z]")
        while (lv.size < 30 && pools.any { it.isNotEmpty() }) {
            for (pool in pools) {
                while (pool.isNotEmpty()) {
                    val c = pool.removeFirst()
                    val stem = nonAZ.replace(c.n.uppercase(Locale.ROOT), "").take(6)
                    if (seen.add(stem)) { lv.add(c); break }
                }
            }
        }
        if (lv.size < 12) {
            val have = lv.map { it.id }.toHashSet()
            lv.addAll(groups.flatten().filter { it.id !in have }.take(30 - lv.size))
        }
        row("live", "Live TV · On Now", "#/live", lv.take(30).map { live(it) }, "live")

        var mi = 0; var si = 0
        while (mi < MOVIE_ROWS.size || si < SHOW_ROWS.size) {
            if (mi < MOVIE_ROWS.size) {
                val g = MOVIE_ROWS[mi++]
                val items = cat.rows("SELECT ${cat.M} FROM movies WHERE g=? AND p IS NOT NULL ORDER BY a DESC, ord LIMIT 30", listOf(g)) { cat.movie(it) }
                if (items.isNotEmpty()) row("mg-$g", MOVIE_ROW_LABEL[g] ?: "$g Movies", "#/movies?genre=" + Uri.encode(g), items)
            }
            if (si < SHOW_ROWS.size) {
                val g = SHOW_ROWS[si++]
                val items = cat.rows("SELECT ${cat.S} FROM shows WHERE g=? AND c IS NOT NULL ORDER BY lm DESC, ord LIMIT 30", listOf(g)) { cat.show(it) }
                if (items.isNotEmpty()) row("sg-$g", if (g == "4K") "Shows in 4K" else "$g Shows", "#/shows?genre=" + Uri.encode(g), items)
            }
        }
        val v = JSONObject().put("hero", JSONArray(hero)).put("rows", rows)
        homeCache = v; homeAt = nowMs; homeGen = gen
        return v
    }

    // ---------------------------------------------------------------- POST (reaches us through the JS bridge)
    fun post(path: String, body: String): Resp {
        return try {
            val data = if (body.isBlank()) JSONObject() else JSONObject(body)
            when {
                path == "/api/setup" -> setup(data)
                path == "/api/stop" -> ok(JSONObject().put("ok", true))
                path == "/api/forget" -> { Config.forget(); ok(JSONObject().put("ok", true)) }
                path.startsWith("/api/profiles") || path.startsWith("/api/profile/") -> profilePost(path, data)
                else -> NOT_FOUND
            }
        } catch (e: Exception) {
            Log.w("KevinTV", "POST $path failed: ${e.javaClass.simpleName}")
            Resp(400, "{\"error\":\"bad request\"}")
        }
    }

    private fun optStr(o: JSONObject, k: String): String? = if (o.has(k) && !o.isNull(k)) o.optString(k) else null

    private fun profilePost(p: String, data: JSONObject): Resp {
        try {
            if (p == "/api/profiles") return ok(prof.create(optStr(data, "name"), optStr(data, "color")))
            Regex("^/api/profiles/(\\w+)(/delete)?$").find(p)?.let { m ->
                if (m.groupValues[2].isNotEmpty()) { prof.delete(m.groupValues[1]); return ok(JSONObject().put("ok", true)) }
                return prof.update(m.groupValues[1], optStr(data, "name"), optStr(data, "color"))?.let { ok(it) } ?: NOT_FOUND
            }
            Regex("^/api/profile/(\\w+)/(progress|mylist)$").find(p)?.let { m ->
                val pid = m.groupValues[1]
                val done = if (m.groupValues[2] == "progress") prof.setProgress(pid, data.optJSONObject("items"))
                else prof.setMyList(pid, data.optJSONArray("list"))
                return Resp(if (done) 200 else 404, JSONObject().put("ok", done).toString())
            }
        } catch (e: Profiles.UserError) {
            return Resp(400, JSONObject().put("error", e.message).toString())
        }
        return NOT_FOUND
    }

    private fun setup(data: JSONObject): Resp {
        val c = try {
            Config.parseM3uLink(data.optString("link"))
        } catch (e: IllegalArgumentException) {
            return ok(JSONObject().put("ok", false).put("error", e.message))
        }
        var status = "unchecked"
        var exp: String? = null
        var maxc: Any? = null
        try {
            val conn = URL(Config.apiUrl(c)).openConnection() as HttpURLConnection
            conn.setRequestProperty("User-Agent", Config.UA)
            conn.connectTimeout = 15000; conn.readTimeout = 15000
            val text = try { conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) } } finally { conn.disconnect() }
            val info = JSONObject(text).optJSONObject("user_info") ?: JSONObject()
            if (info.opt("auth")?.toString() == "0")
                return ok(JSONObject().put("ok", false).put("error", "The provider rejected that login. Check the link."))
            status = info.optString("status").ifEmpty { "unknown" }
            maxc = info.opt("max_connections")
            info.optString("exp_date").toLongOrNull()?.let {
                exp = SimpleDateFormat("MMM dd, yyyy", Locale.US).format(Date(it * 1000))
            }
        } catch (e: Exception) {
            status = "unreachable"
            Log.w("KevinTV", "Setup: could not verify login now: ${e.javaClass.simpleName}")
        }
        Config.save(c)
        epg.poke()
        return ok(JSONObject().put("ok", true).put("status", status).put("exp", exp ?: JSONObject.NULL)
            .put("max_connections", maxc ?: JSONObject.NULL))
    }
}
