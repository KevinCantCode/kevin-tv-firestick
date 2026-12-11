package com.kevintv.firetv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Profiles with their Continue Watching progress and My List, kept in profiles.json in the
 * app's private storage. Same file format and rules as the web app's data/profiles.json.
 */
class Profiles(ctx: Context) {
    companion object {
        val COLORS = listOf("#7c5cff", "#2f80ed", "#00b3a4", "#2fb344", "#f2b705", "#f2711c", "#e5484d", "#d6409f")
        private val PROGRESS_FIELDS = setOf("pos", "dur", "id", "title", "poster", "x", "showId", "showTitle", "season", "n", "at")
        private val MYLIST_FIELDS = setOf("k", "id", "t", "y", "p", "r", "g", "x", "ne")
        private val COLOR_RE = Regex("#[0-9a-fA-F]{6}")
    }

    class UserError(msg: String) : Exception(msg)

    private val file = File(ctx.filesDir, "profiles.json")
    private var d: JSONObject? = null

    private fun load(): JSONObject {
        d?.let { return it }
        var j: JSONObject? = null
        try {
            j = JSONObject(file.readText(Charsets.UTF_8))
            val ps = j.optJSONArray("profiles")
            if (ps == null || ps.length() == 0) j = null
        } catch (_: Exception) {
        }
        if (j == null) {
            j = JSONObject().put("version", 1).put("next", 4).put("profiles", JSONArray()
                .put(JSONObject().put("id", "1").put("name", "Kevin").put("color", COLORS[0]))
                .put(JSONObject().put("id", "2").put("name", "Guest 1").put("color", COLORS[1]))
                .put(JSONObject().put("id", "3").put("name", "Guest 2").put("color", COLORS[2])))
        }
        if (j!!.optJSONObject("data") == null) j.put("data", JSONObject())
        d = j
        return j
    }

    private fun save() {
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().use { o ->
            o.write(d!!.toString().toByteArray(Charsets.UTF_8))
            o.fd.sync()
        }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    private fun profiles(): JSONArray = load().getJSONArray("profiles")

    private fun find(pid: String): JSONObject? {
        val ps = profiles()
        for (i in 0 until ps.length()) if (ps.getJSONObject(i).optString("id") == pid) return ps.getJSONObject(i)
        return null
    }

    private fun pd(pid: String): JSONObject? {
        if (find(pid) == null) return null
        val data = load().getJSONObject("data")
        var p = data.optJSONObject(pid)
        if (p == null) {
            p = JSONObject().put("progress", JSONObject()).put("mylist", JSONArray())
            data.put(pid, p)
        }
        if (p.optJSONObject("progress") == null) p.put("progress", JSONObject())
        if (p.optJSONArray("mylist") == null) p.put("mylist", JSONArray())
        return p
    }

    private fun cleanName(n: String?): String {
        val s = (n ?: "").replace(Regex("\\s+"), " ").trim().take(20)
        if (s.isEmpty()) throw UserError("Please enter a name.")
        return s
    }

    private fun cleanColor(c: String?) = if (c != null && COLOR_RE.matches(c)) c else COLORS[0]

    @Synchronized fun list(): JSONArray = JSONArray(profiles().toString())

    @Synchronized fun create(name: String?, color: String?): JSONObject {
        val root = load()
        val ps = profiles()
        if (ps.length() >= 8) throw UserError("You can have up to 8 profiles.")
        val pid = root.optInt("next", ps.length() + 1)
        root.put("next", pid + 1)
        val p = JSONObject().put("id", pid.toString()).put("name", cleanName(name)).put("color", cleanColor(color))
        ps.put(p)
        save()
        return p
    }

    @Synchronized fun update(pid: String, name: String?, color: String?): JSONObject? {
        val p = find(pid) ?: return null
        if (name != null) p.put("name", cleanName(name))
        if (color != null) p.put("color", cleanColor(color))
        save()
        return p
    }

    @Synchronized fun delete(pid: String) {
        val root = load()
        val ps = profiles()
        if (ps.length() <= 1) throw UserError("Keep at least one profile.")
        val keep = JSONArray()
        for (i in 0 until ps.length()) if (ps.getJSONObject(i).optString("id") != pid) keep.put(ps.getJSONObject(i))
        root.put("profiles", keep)
        root.getJSONObject("data").remove(pid)
        save()
    }

    @Synchronized fun data(pid: String): JSONObject? = pd(pid)?.let { JSONObject(it.toString()) }

    @Synchronized fun setProgress(pid: String, items: JSONObject?): Boolean {
        val prog = pd(pid)?.getJSONObject("progress") ?: return false
        if (items != null) {
            for (key in items.keys().asSequence().toList()) {
                val rec = items.optJSONObject(key) ?: continue
                if (key.length > 40) continue
                if (rec.optBoolean("_del")) { prog.remove(key); continue }
                val old = prog.optJSONObject(key)
                if (old != null && old.optDouble("at", 0.0) > rec.optDouble("at", 0.0)) continue
                val clean = JSONObject()
                for (k in rec.keys()) if (k in PROGRESS_FIELDS) clean.put(k, rec.get(k))
                prog.put(key, clean)
            }
        }
        if (prog.length() > 3000) {
            val oldest = prog.keys().asSequence().toList()
                .sortedBy { prog.optJSONObject(it)?.optDouble("at", 0.0) ?: 0.0 }.take(500)
            for (k in oldest) prog.remove(k)
        }
        save()
        return true
    }

    @Synchronized fun setMyList(pid: String, list: JSONArray?): Boolean {
        val p = pd(pid) ?: return false
        val out = JSONArray()
        if (list != null) {
            for (i in 0 until minOf(list.length(), 500)) {
                val it = list.optJSONObject(i) ?: continue
                val clean = JSONObject()
                for (k in it.keys()) if (k in MYLIST_FIELDS) clean.put(k, it.get(k))
                out.put(clean)
            }
        }
        p.put("mylist", out)
        save()
        return true
    }
}
