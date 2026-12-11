package com.kevintv.firetv

import android.content.Context
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Poster / logo fetcher with a disk cache (the page asks for /img?u=<url>, as in the web app). */
class Images(ctx: Context) {
    private val dir = File(ctx.cacheDir, "img")
    private val headers = mapOf("Cache-Control" to "max-age=604800")

    fun response(url: String?, hq: Boolean): WebResourceResponse {
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://")))
            return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        // Cards are ~250 px wide on a 1080p TV: ask TMDB for a matching size instead of 600x900 (saves memory on the stick).
        val u = if (hq) url else url.replace("/t/p/w600_and_h900_bestv2/", "/t/p/w300_and_h450_bestv2/")
        val h = MessageDigest.getInstance("SHA-1").digest(u.toByteArray()).joinToString("") { "%02x".format(it) }
        val file = File(File(dir, h.substring(0, 2)), h)
        // The fetch happens when the WebView reads the stream, so a slow image host never blocks other requests.
        // An empty body makes the <img> fire "error", which the page treats as "no poster".
        val stream: InputStream = if (file.exists()) file.inputStream() else Lazy { fetch(u, file) }
        return WebResourceResponse("image/jpeg", null, 200, "OK", headers, stream)
    }

    private fun fetch(u: String, file: File): InputStream {
        val miss = File(file.path + ".miss")
        val empty = ByteArrayInputStream(ByteArray(0))
        if (miss.exists() && System.currentTimeMillis() - miss.lastModified() < 3 * 86400_000L) return empty
        try {
            var url = URL(u)
            var body: ByteArray? = null
            var ctype = ""
            for (hop in 0..3) {
                val conn = url.openConnection() as HttpURLConnection
                try {
                    conn.setRequestProperty("User-Agent", Config.UA)
                    conn.setRequestProperty("Accept", "image/*")
                    conn.connectTimeout = 8000; conn.readTimeout = 8000
                    val code = conn.responseCode
                    if (code in 300..399) {
                        url = URL(url, conn.getHeaderField("Location") ?: throw java.io.IOException("bad redirect"))
                        continue
                    }
                    if (code != 200) throw java.io.IOException("HTTP $code")
                    ctype = conn.contentType ?: ""
                    body = conn.inputStream.use { readLimited(it, 4_000_000) }
                } finally {
                    conn.disconnect()
                }
                break
            }
            val b = body ?: throw java.io.IOException("too many redirects")
            val head = String(b, 0, minOf(b.size, 200), Charsets.ISO_8859_1).lowercase()
            if (b.isEmpty() || (!ctype.contains("image") && head.contains("<html"))) throw java.io.IOException("not an image")
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(b)
            tmp.renameTo(file)
            return ByteArrayInputStream(b)
        } catch (_: Exception) {
            try { file.parentFile?.mkdirs(); miss.writeBytes(ByteArray(0)) } catch (_: Exception) {}
            return empty
        }
    }

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(32 * 1024)
        while (out.size() < max) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Keeps the poster cache from filling the stick's small storage. */
    fun trim(maxBytes: Long = 200L * 1024 * 1024, target: Long = 140L * 1024 * 1024) {
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= target) break
            total -= f.length()
            f.delete()
        }
    }

    private class Lazy(private val open: () -> InputStream) : InputStream() {
        private var inner: InputStream? = null
        private fun s(): InputStream = inner ?: open().also { inner = it }
        override fun read(): Int = s().read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = s().read(b, off, len)
        override fun available(): Int = inner?.available() ?: 0
        override fun close() { inner?.close() }
    }
}
