package com.huskydg.vnptbrowser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** ts = creation/visit time (ms, 0 = unknown/legacy), size = bytes (downloads), folder = bookmark folder key, src = source host (downloads). */
data class Entry(
    val title: String, val url: String,
    val ts: Long = 0L, val size: Long = 0L, val folder: String = "", val src: String = ""
)

/** A user profile besides the main one. [id] is stable (used for file/WebView names), [name] is what the user sees. */
/** [window]: 1 = the normal window, 2 = the second window (own process). */
data class UserProfile(val id: String, val name: String, val window: Int = 1)

/**
 * Stores settings, bookmarks and history in the app's SharedPreferences.
 *
 * Profiles: the main profile uses the original "vnpt" file. Any other profile has its own file that holds only the
 * settings it overrides; a setting that isn't there is read from the main profile (inheritance). Bookmarks, history,
 * downloads and the fingerprint seed are never inherited: each profile has its own.
 */
class Store(ctx: Context, val profileId: String = activeId(ctx)) {
    private val main = ctx.getSharedPreferences("vnpt", Context.MODE_PRIVATE)
    val isMain = profileId == MAIN
    /** Main profile: the main file. Other profiles: their own file (overrides + their own data). */
    private val sp = if (isMain) main else ctx.getSharedPreferences(PROFILE_SP + profileId, Context.MODE_PRIVATE)
    /** Where to read an inheritable setting from: the profile's override if it has one, else the main profile. */
    private fun rd(k: String) = if (sp.contains(k)) sp else main

    /** Name of the WebView profile holding this profile's cookies/storage/cache; null for the main profile (WebView's default). */
    val webProfile: String? get() = if (isMain) null else webProfileName(profileId)
    /**
     * Connection settings (mode, Worker, Outbound, secret, proxy) are one group: a profile either inherits all of it
     * from the main profile (default) or has its own complete copy. They never mix.
     */
    val ownConnection: Boolean get() = !isMain && sp.getBoolean("conn_own", false)
    private fun rc(k: String) = if (isMain || (ownConnection && sp.contains(k))) sp else main
    /** Switches this profile between its own connection settings (starting from a copy of the current ones) and the main profile's. */
    fun useOwnConnection(own: Boolean) {
        if (isMain || own == ownConnection) return
        sp.edit().apply {
            if (own) {
                putString("worker", workerHost); putString("ip", forcedIp); putInt("mode", mode); putString("pxhost", proxyHost)
                putInt("pxport", proxyPort); putString("pxuser", proxyUser); putString("pxpass", proxyPass); putString("secret", workerSecret); putBoolean("h3", http3)
            }
            putBoolean("conn_own", own)
        }.apply()
    }
    /** How many settings this profile overrides (always 0 for the main profile); its own connection counts as one. */
    fun overrideCount() = if (isMain) 0 else SETTING_KEYS.count { it !in CONNECTION_KEYS && sp.contains(it) } + if (ownConnection) 1 else 0
    /** Drops every override: the profile follows the main profile again. Its own data is kept. */
    fun resetToMain() { if (!isMain) sp.edit().apply { SETTING_KEYS.forEach { remove(it) }; remove("conn_own") }.apply() }

    var workerHost: String
        get() = rc("worker").getString("worker", "http-proxy.thevi917.workers.dev")!!
        set(v) = sp.edit().putString("worker", v).apply()
    var forcedIp: String
        get() = rc("ip").getString("ip", OUTBOUND_DEFAULT)!!
        set(v) = sp.edit().putString("ip", v).apply()
    /** What the engine actually connects to: the Outbound domain, or the Worker's own host when that field is left empty. */
    val outboundHost: String
        get() = forcedIp.trim().ifEmpty { workerHost.trim() }
    /** 0 = Compat (MITM rewrite), 1 = Blind (end-to-end TLS through a TCP-relay Worker) */
    var mode: Int
        get() = rc("mode").getInt("mode", 0)
        set(v) = sp.edit().putInt("mode", v).apply()
    /** Compat and Blind: try HTTP/3 (QUIC) to the Worker first, fall back to TCP (HTTP/2 or WebSocket). */
    var http3: Boolean
        get() = rc("h3").getBoolean("h3", true)
        set(v) = sp.edit().putBoolean("h3", v).apply()
    /** Upstream proxy for HTTP / SOCKS5 modes (no Worker, no engine). */
    var proxyHost: String
        get() = rc("pxhost").getString("pxhost", "") ?: ""
        set(v) = sp.edit().putString("pxhost", v).apply()
    var proxyPort: Int
        get() = rc("pxport").getInt("pxport", 0)
        set(v) = sp.edit().putInt("pxport", v).apply()
    var proxyUser: String
        get() = rc("pxuser").getString("pxuser", "") ?: ""
        set(v) = sp.edit().putString("pxuser", v).apply()
    var proxyPass: String
        get() = rc("pxpass").getString("pxpass", "") ?: ""
        set(v) = sp.edit().putString("pxpass", v).apply()
    /** Optional shared secret for Blind mode (must match SECRET in worker.js) */
    var workerSecret: String
        get() = rc("secret").getString("secret", "")!!
        set(v) = sp.edit().putString("secret", v).apply()
    var home: String
        get() = rd("home").getString("home", HOME_DEFAULT)!!.let { if (it == "https://example.com") HOME_DEFAULT else it }
        set(v) = sp.edit().putString("home", v).apply()
    /** True once the first-run "host your own server" notice has been shown. */
    var welcomed: Boolean
        get() = main.getBoolean("welcomed", false)
        set(v) = main.edit().putBoolean("welcomed", v).apply()
    var desktop: Boolean
        get() = rd("desktop").getBoolean("desktop", false)
        set(v) = sp.edit().putBoolean("desktop", v).apply()

    /** Hide the real IPs from WebRTC (see WebRtcGuard). Real WebRTC connections don't work while on. */
    var webrtcGuard: Boolean
        get() = rd("rtcguard").getBoolean("rtcguard", true)
        set(v) = sp.edit().putBoolean("rtcguard", v).apply()

    /** Keep videos/audio playing in the background (see BgPlay). */
    var bgPlay: Boolean
        get() = rd("bgplay").getBoolean("bgplay", true)
        set(v) = sp.edit().putBoolean("bgplay", v).apply()

    /** CthulhuJs fingerprint spoofing (see Cthulhu). Off by default: it can break picky sites. */
    var cthulhu: Boolean
        get() = rd("cthulhu").getBoolean("cthulhu", false)
        set(v) = sp.edit().putBoolean("cthulhu", v).apply()
    /** Stable per-install seed so the spoofed fingerprint doesn't change on every page load. */
    val cthulhuSeed: Int
        get() = sp.getInt("cthseed", 0).let { s ->
            if (s != 0) s else (1..Int.MAX_VALUE).random().also { sp.edit().putInt("cthseed", it).apply() }
        }
    /** Safe mode: keeps real values where possible (UA, WebGL renderer) and only adds small noise. */
    var cthulhuSafe: Boolean
        get() = rd("cthsafe").getBoolean("cthsafe", true)
        set(v) = sp.edit().putBoolean("cthsafe", v).apply()
    /** CthulhuJs cheaters turned off by the user (names like "canvas"). */
    var cthulhuOff: Set<String>
        get() = rd("cthoff").getString("cthoff", null)?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: Cthulhu.DEFAULT_OFF
        set(v) = sp.edit().putString("cthoff", v.joinToString(",")).apply()
    fun newCthulhuSeed() { sp.edit().putInt("cthseed", (1..Int.MAX_VALUE).random()).apply() }

    /** uBlock Origin network filtering (see AdBlock). On by default; lists are shared, each profile has its own switch. */
    var adblock: Boolean
        get() = rd("adblock").getBoolean("adblock", true)
        set(v) = sp.edit().putBoolean("adblock", v).apply()

    /** Sites where the blocker is switched off (a host also covers its subdomains). Inherited like other settings. */
    var adWhitelist: Set<String>
        get() = rd("adwhite").getString("adwhite", "")!!.split(",").filter { it.isNotEmpty() }.toSet()
        set(v) = sp.edit().putString("adwhite", v.joinToString(",")).apply()
    fun adAllowedSite(host: String) = adWhitelist.any { host == it || host.endsWith(".$it") }
    /** The blocker applies to pages of this URL. */
    fun adblockOn(pageUrl: String) = adblock && !adAllowedSite(hostName(pageUrl).removePrefix("www."))

    /** Third-party cookies in WebView (off by default, like Chrome's "blocked"). */
    var thirdPartyCookies: Boolean
        get() = rd("cookies3p").getBoolean("cookies3p", false)
        set(v) = sp.edit().putBoolean("cookies3p", v).apply()

    var searchEngine: Int
        get() = rd("search").getInt("search", 0)
        set(v) = sp.edit().putInt("search", v).apply()
    /** 0 = follow system, 1 = light, 2 = dark */
    var darkMode: Int
        get() = rd("dark").getInt("dark", 0)
        set(v) = sp.edit().putInt("dark", v).apply()
    var textZoom: Int
        get() = rd("zoom").getInt("zoom", 100)
        set(v) = sp.edit().putInt("zoom", v).apply()

    fun downloads() = load("downloads")
    fun addDownload(name: String, uri: String, size: Long = 0L, src: String = "") {
        val l = downloads(); l.add(0, Entry(name, uri, System.currentTimeMillis(), size, "", src)); save("downloads", l.take(200))
    }
    fun removeDownload(uri: String) { save("downloads", downloads().filter { it.url != uri }) }
    fun clearDownloads() { sp.edit().remove("downloads").apply() }

    companion object {
        const val OUTBOUND_DEFAULT = "alpha-rigel-core.huskydg.dpdns.org"
        const val REPO_URL = "https://github.com/vincentng295/Magic_Browser"
        const val HOME_DEFAULT = "https://duckduckgo.com/"
        const val F_MOBILE = "mobile"
        const val F_BAR = "bar"
        const val F_OTHER = "other"
        val DEFAULT_FOLDERS = listOf(F_MOBILE, F_BAR, F_OTHER)
        const val CUSTOM_PREFIX = "c:"
        const val MODE_DIRECT = 2
        const val MODE_HTTP = 3
        const val MODE_SOCKS = 4
        val MODE_NAMES = listOf("Compat", "Blind", "Direct", "HTTP", "SOCKS5")
        val SEARCH_NAMES = listOf("DuckDuckGo", "Google", "Bing")
        val SEARCH_ACTIONS = listOf("https://duckduckgo.com/", "https://www.google.com/search", "https://www.bing.com/search")

        // ---- user profiles ----
        const val MAIN = "main"
        const val WEB_PREFIX = "u_"
        private const val PROFILE_SP = "vnpt_p_"
        /** Settings a profile can override. Everything else (bookmarks, history, downloads, fingerprint seed) is always per profile. */
        val SETTING_KEYS = setOf("worker", "ip", "mode", "pxhost", "pxport", "pxuser", "pxpass", "secret", "h3", "home", "desktop",
            "rtcguard", "cthulhu", "cthsafe", "cthoff", "cookies3p", "search", "dark", "zoom", "adblock", "adwhite")
        val CONNECTION_KEYS = setOf("worker", "ip", "mode", "pxhost", "pxport", "pxuser", "pxpass", "secret", "h3")
        fun webProfileName(id: String) = WEB_PREFIX + id

        private fun mainSp(ctx: Context) = ctx.getSharedPreferences("vnpt", Context.MODE_PRIVATE)
        /** Profiles besides the main one. */
        fun profiles(ctx: Context): List<UserProfile> {
            val a = JSONArray(mainSp(ctx).getString("profiles", "[]"))
            return List(a.length()) { val o = a.getJSONObject(it); UserProfile(o.getString("id"), o.getString("name"), o.optInt("win", 1)) }
        }
        private fun saveProfiles(ctx: Context, l: List<UserProfile>) {
            val a = JSONArray(); l.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("win", it.window)) }
            mainSp(ctx).edit().putString("profiles", a.toString()).apply()
        }
        /** The profile the app starts in; falls back to the main one if it no longer exists. */
        fun activeId(ctx: Context): String {
            if (SecondWindow.active) return SecondWindow.profileId ?: MAIN
            val id = mainSp(ctx).getString("active_profile", MAIN) ?: MAIN
            return if (id == MAIN || profiles(ctx).any { it.id == id && it.window == 1 }) id else MAIN
        }
        fun setActive(ctx: Context, id: String) { if (!SecondWindow.active) mainSp(ctx).edit().putString("active_profile", id).apply() }
        fun windowOf(ctx: Context, id: String) = profiles(ctx).firstOrNull { it.id == id }?.window ?: 1
        fun setWindow(ctx: Context, id: String, window: Int) {
            saveProfiles(ctx, profiles(ctx).map { if (it.id == id) it.copy(window = window) else it })
        }
        /** @return the new profile, or null if the name is blank, too long or already used */
        fun addProfile(ctx: Context, name: String): UserProfile? {
            val n = name.trim(); val l = profiles(ctx)
            if (n.isEmpty() || n.length > 40 || l.any { it.name.equals(n, true) }) return null
            val p = UserProfile("p" + java.util.UUID.randomUUID().toString().replace("-", "").take(8), n)
            saveProfiles(ctx, l + p); return p
        }
        fun renameProfile(ctx: Context, id: String, name: String): Boolean {
            val n = name.trim(); val l = profiles(ctx)
            if (n.isEmpty() || n.length > 40 || l.any { it.id != id && it.name.equals(n, true) }) return false
            saveProfiles(ctx, l.map { if (it.id == id) it.copy(name = n) else it }); return true
        }
        /** Removes the profile and its saved settings/bookmarks/history. Its WebView profile (cookies, cache) is deleted by the caller. */
        fun removeProfile(ctx: Context, id: String) {
            saveProfiles(ctx, profiles(ctx).filter { it.id != id })
            ctx.deleteSharedPreferences(PROFILE_SP + id)
        }
    }

    /** Open tabs of this profile ("" = New Tab page) and the selected one. Not inherited. */
    var session: Pair<List<String>, Int>
        get() {
            val a = JSONArray(sp.getString("session", "[]"))
            return List(a.length()) { a.getString(it) } to sp.getInt("session_at", 0)
        }
        set(v) { sp.edit().putString("session", JSONArray(v.first).toString()).putInt("session_at", v.second).commit() }

    fun bookmarks() = load("bookmarks")
    fun history() = load("history")

    fun isBookmarked(url: String) = bookmarks().any { it.url == url }

    /** @return true if just added, false if just removed. */
    fun toggleBookmark(title: String, url: String): Boolean {
        val l = bookmarks()
        val i = l.indexOfFirst { it.url == url }
        if (i >= 0) { l.removeAt(i); save("bookmarks", l); return false }
        l.add(0, Entry(title.ifBlank { url }, url, System.currentTimeMillis(), 0L, F_MOBILE)); save("bookmarks", l); return true
    }

    // ---- bookmark folders: 3 built-in keys + user folders stored as "c:<name>" ----
    fun folderOf(e: Entry) = e.folder.ifBlank { F_MOBILE }
    fun customFolders(): List<String> {
        val a = JSONArray(sp.getString("bfolders", "[]"))
        return List(a.length()) { a.getString(it) }
    }
    fun allFolders() = DEFAULT_FOLDERS + customFolders()
    fun bookmarksIn(key: String) = bookmarks().filter { folderOf(it) == key }
    private fun saveFolders(l: List<String>) { sp.edit().putString("bfolders", JSONArray(l).toString()).apply() }
    /** @return the new folder key, or null if the name is blank or already used */
    fun addFolder(name: String): String? {
        val n = name.trim(); if (n.isEmpty()) return null
        val key = CUSTOM_PREFIX + n
        val l = customFolders(); if (key in l) return null
        saveFolders(l + key); return key
    }
    fun renameFolder(key: String, name: String): Boolean {
        val n = name.trim(); val nk = CUSTOM_PREFIX + n
        val l = customFolders()
        if (n.isEmpty() || key !in l || (nk != key && nk in l)) return false
        saveFolders(l.map { if (it == key) nk else it })
        save("bookmarks", bookmarks().map { if (folderOf(it) == key) it.copy(folder = nk) else it })
        return true
    }
    /** Deletes the folder together with the bookmarks inside it. */
    fun deleteFolder(key: String) {
        saveFolders(customFolders().filter { it != key })
        save("bookmarks", bookmarks().filter { folderOf(it) != key })
    }
    fun moveBookmark(url: String, key: String) {
        save("bookmarks", bookmarks().map { if (it.url == url) it.copy(folder = key) else it })
    }

    fun removeBookmark(url: String) { save("bookmarks", bookmarks().filter { it.url != url }) }
    fun removeHistory(url: String) { save("history", history().filter { it.url != url }) }
    fun clearHistory() { sp.edit().remove("history").apply() }

    fun addHistory(title: String, url: String) {
        if (!url.startsWith("http")) return
        val l = history()
        l.removeAll { it.url == url }
        l.add(0, Entry(title.ifBlank { url }, url, System.currentTimeMillis()))
        while (l.size > 500) l.removeAt(l.lastIndex)
        save("history", l)
    }

    private fun load(k: String): MutableList<Entry> {
        val a = JSONArray(sp.getString(k, "[]"))
        return MutableList(a.length()) {
            val o = a.getJSONObject(it)
            Entry(o.getString("t"), o.getString("u"), o.optLong("d", 0L), o.optLong("s", 0L), o.optString("f", ""), o.optString("h", ""))
        }
    }

    private fun save(k: String, l: List<Entry>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("t", it.title).put("u", it.url).put("d", it.ts).put("s", it.size).put("f", it.folder).put("h", it.src)) }
        sp.edit().putString(k, a.toString()).apply()
    }
}
