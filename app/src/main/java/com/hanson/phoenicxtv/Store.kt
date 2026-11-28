package com.hanson.phoenicxtv

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Saved playlists (one is active at a time) and a cached channel list per playlist,
 * so the app opens instantly and switching playlists doesn't always re-download.
 */
object Store {
    private const val PREFS = "phoenicxtv"
    private const val KEY_SOURCES = "sources"
    private const val KEY_ACTIVE = "active"
    private const val KEY_DEFAULT_SETUP = "default_setup_v1"

    // Built-in playlist, always available and selected on first launch.
    const val DEFAULT_ID = "south-indian"
    private const val DEFAULT_NAME = "South Indian Channels"
    private const val DEFAULT_URL = "https://raw.githubusercontent.com/hansonds/iptvphoenicx/main/TVSouth.m3u"

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val memory = HashMap<String, List<Channel>>()
    private val lastFetched = HashMap<String, Long>()

    /**
     * The exact channel list shown on the open channel screen. The player uses it, so the channel you
     * click is the channel that plays — even if the playlist was updated in the background meanwhile.
     */
    @Volatile var openGroup: Pair<String, List<Channel>>? = null

    /** True if this playlist was downloaded in the last [ms] milliseconds (avoids re-downloading on every rotation). */
    fun fetchedRecently(id: String, ms: Long): Boolean = synchronized(lastFetched) {
        val t = lastFetched[id] ?: return false
        android.os.SystemClock.elapsedRealtime() - t < ms
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun defaultSource() = Source(DEFAULT_ID, "m3u", DEFAULT_NAME, DEFAULT_URL, "", "")

    /**
     * Runs once (first launch, or first launch after updating from an older version):
     * removes the previously saved playlist and its cache, and selects the built-in South Indian playlist.
     */
    private fun ensureSetup(ctx: Context) {
        val p = prefs(ctx)
        if (p.getBoolean(KEY_DEFAULT_SETUP, false)) return
        File(ctx.filesDir, "channels.json").delete()            // cache of the old single-playlist version
        p.edit()
            .remove("source")                                     // old single-playlist setting
            .putString(KEY_SOURCES, JSONArray().put(defaultSource().toJsonObject()).toString())
            .putString(KEY_ACTIVE, DEFAULT_ID)
            .putBoolean(KEY_DEFAULT_SETUP, true)
            .apply()
        synchronized(memory) { memory.clear() }
    }

    // ---------------------------------------------------------------- playlists

    fun sources(ctx: Context): List<Source> {
        ensureSetup(ctx)
        val list = ArrayList<Source>()
        try {
            val arr = JSONArray(prefs(ctx).getString(KEY_SOURCES, "[]"))
            for (i in 0 until arr.length()) list.add(Source.fromJsonObject(arr.getJSONObject(i)))
        } catch (e: Exception) { }
        // The built-in playlist is always first and can't be lost.
        if (list.none { it.id == DEFAULT_ID }) list.add(0, defaultSource())
        return list
    }

    private fun saveSources(ctx: Context, list: List<Source>) {
        val arr = JSONArray()
        for (s in list) arr.put(s.toJsonObject())
        prefs(ctx).edit().putString(KEY_SOURCES, arr.toString()).apply()
    }

    fun active(ctx: Context): Source {
        val all = sources(ctx)
        val id = prefs(ctx).getString(KEY_ACTIVE, DEFAULT_ID)
        return all.firstOrNull { it.id == id } ?: all.first()
    }

    fun setActive(ctx: Context, id: String) {
        prefs(ctx).edit().putString(KEY_ACTIVE, id).apply()
    }

    /** Adds a new playlist and makes it the active one. */
    fun addSource(ctx: Context, s: Source) {
        val list = sources(ctx).toMutableList()
        list.add(s)
        saveSources(ctx, list)
        setActive(ctx, s.id)
    }

    /** Removes a playlist you added (the built-in one stays). */
    fun removeSource(ctx: Context, id: String) {
        if (id == DEFAULT_ID) return
        val wasActive = active(ctx).id == id
        saveSources(ctx, sources(ctx).filter { it.id != id })
        cacheFile(ctx, id).delete()
        synchronized(memory) { memory.remove(id) }
        if (wasActive) setActive(ctx, DEFAULT_ID)
    }

    fun newId(): String = "p" + System.currentTimeMillis()

    // ---------------------------------------------------------------- channels of the active playlist

    private fun cacheFile(ctx: Context, id: String) = File(ctx.filesDir, "channels_$id.json")

    /** Channels of the active playlist from memory or disk cache; null if it hasn't been loaded yet. */
    fun cached(ctx: Context): List<Channel>? = cachedFor(ctx, active(ctx).id)

    private fun cachedFor(ctx: Context, id: String): List<Channel>? {
        synchronized(memory) { memory[id]?.let { return it } }
        val f = cacheFile(ctx, id)
        if (!f.exists()) return null
        return try {
            val arr = JSONArray(f.readText())
            val list = ArrayList<Channel>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    Channel(
                        o.getString("n"), o.getString("u"),
                        if (o.has("l")) o.getString("l") else null,
                        o.optString("g", "Other"),
                        if (o.has("a")) o.getString("a") else null,
                        if (o.has("r")) o.getString("r") else null
                    )
                )
            }
            synchronized(memory) { memory[id] = list }
            list
        } catch (e: Exception) {
            null
        }
    }

    fun groups(ctx: Context): List<Group> = Playlist.groupsOf(cached(ctx) ?: emptyList())

    fun group(ctx: Context, name: String): Group? = groups(ctx).firstOrNull { it.name == name }

    /** Downloads a playlist on a background thread and caches the result. Callbacks run on the main thread. */
    fun refresh(ctx: Context, source: Source, onDone: (List<Channel>) -> Unit, onError: (String) -> Unit) {
        val app = ctx.applicationContext
        io.execute {
            try {
                val list = Playlist.load(source)
                if (list.isEmpty()) {
                    main.post { onError(app.getString(R.string.setup_error_none)) }
                    return@execute
                }
                val arr = JSONArray()
                for (c in list) {
                    val o = JSONObject().put("n", c.name).put("u", c.url).put("g", c.group)
                    if (c.logo != null) o.put("l", c.logo)
                    if (c.userAgent != null) o.put("a", c.userAgent)
                    if (c.referer != null) o.put("r", c.referer)
                    arr.put(o)
                }
                // Write to a temporary file first, then swap it in: an interrupted save can't damage the cache.
                val target = cacheFile(app, source.id)
                val tmp = File(target.path + ".tmp")
                tmp.writeText(arr.toString())
                if (!tmp.renameTo(target)) { target.delete(); tmp.renameTo(target) }
                synchronized(memory) { memory[source.id] = list }
                synchronized(lastFetched) { lastFetched[source.id] = android.os.SystemClock.elapsedRealtime() }
                main.post { onDone(list) }
            } catch (e: Exception) {
                main.post { onError(e.message ?: e.javaClass.simpleName) }
            }
        }
    }
}
