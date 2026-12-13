package org.dpdns.jbnet.tv

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * The same public channel list the website uses (iptv-org). The app loads it once in the background
 * and keeps a copy on the phone, so the player can suggest channels from the same category even when
 * the website only sends one channel.
 */
object Catalog {
    class Entry(val name: String, val logo: String, val cats: List<String>, val url: String)

    private const val SOURCE = "https://iptv-org.github.io/iptv/index.m3u"
    private const val FRESH_MS = 6L * 3600 * 1000

    @Volatile private var entries: List<Entry> = emptyList()
    @Volatile private var urlIndex: Map<String, Entry> = emptyMap()
    @Volatile private var catIndex: Map<String, List<Entry>> = emptyMap()
    @Volatile private var loading = false
    private val waiting = ArrayList<() -> Unit>()
    private val pool = Executors.newSingleThreadExecutor()
    private val logoRe = Regex("tvg-logo=\"([^\"]*)\"")
    private val groupRe = Regex("group-title=\"([^\"]*)\"")

    val ready: Boolean get() = entries.isNotEmpty()

    fun byUrl(url: String): Entry? = urlIndex[url]

    /** Channels that share a category with [cats]; the ones with a logo come first. */
    fun related(cats: Set<String>, limit: Int): List<Entry> {
        val withLogo = ArrayList<Entry>()
        val without = ArrayList<Entry>()
        for (c in cats) {
            val list = catIndex[c] ?: continue
            for (e in list) {
                if (e.logo.isNotEmpty()) {
                    if (withLogo.size < limit) withLogo.add(e)
                } else if (without.size < limit) {
                    without.add(e)
                }
                if (withLogo.size >= limit) break
            }
        }
        return (withLogo + without).distinctBy { it.url }.take(limit)
    }

    /** Loads the list in the background if needed. [onReady] is called from a background thread once it is available. */
    fun ensure(context: Context, onReady: (() -> Unit)? = null) {
        if (ready) {
            onReady?.invoke()
            return
        }
        var start = false
        synchronized(this) {
            if (onReady != null) waiting.add(onReady)
            if (!loading) {
                loading = true
                start = true
            }
        }
        if (!start) return
        val app = context.applicationContext
        pool.execute {
            try {
                val file = File(app.cacheDir, "index.m3u")
                val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < FRESH_MS
                if (!fresh) download(file)
                if (file.exists()) install(parse(file))
            } catch (e: Exception) {
            }
            val callbacks: List<() -> Unit>
            synchronized(this) {
                loading = false
                callbacks = ArrayList(waiting)
                waiting.clear()
            }
            if (ready) callbacks.forEach {
                try {
                    it()
                } catch (e: Exception) {
                }
            }
        }
    }

    private fun download(target: File) {
        try {
            val c = URL(SOURCE).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 40000
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (c.responseCode != 200) return
            val tmp = File(target.parentFile, "index.m3u.tmp")
            c.inputStream.use { input -> tmp.outputStream().use { out -> input.copyTo(out) } }
            if (tmp.length() > 1000) {
                target.delete()
                tmp.renameTo(target)
            }
        } catch (e: Exception) {
            // keep an older copy if there is one
        }
    }

    private fun parse(f: File): List<Entry> {
        val out = ArrayList<Entry>(12000)
        var name = ""
        var logo = ""
        var cats: List<String> = emptyList()
        var have = false
        f.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val l = raw.trim()
                if (l.startsWith("#EXTINF")) {
                    name = l.substring(l.lastIndexOf(',') + 1).trim().ifEmpty { "Unknown" }
                    logo = logoRe.find(l)?.groupValues?.get(1)?.trim() ?: ""
                    val g = groupRe.find(l)?.groupValues?.get(1) ?: ""
                    cats = g.split(';').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("Uncategorized") }
                    have = true
                } else if (have && l.isNotEmpty() && !l.startsWith("#")) {
                    out.add(Entry(name, logo, cats, l))
                    have = false
                }
            }
        }
        return out
    }

    private fun install(list: List<Entry>) {
        if (list.isEmpty()) return
        val byCat = HashMap<String, MutableList<Entry>>()
        for (e in list) for (c in e.cats) byCat.getOrPut(c) { ArrayList() }.add(e)
        urlIndex = list.associateBy { it.url }
        catIndex = byCat
        entries = list
    }
}
