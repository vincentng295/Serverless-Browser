package com.huskydg.vnptbrowser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Installed user scripts (shared by all profiles): the list and its order in "userscripts" preferences, the code in
 * files/userscripts/<id>.js. Edited in the first window only (preferences aren't multi-process safe).
 */
class UserScriptRepo(context: Context) {
    private val app = context.applicationContext
    private val sp = app.getSharedPreferences("userscripts", Context.MODE_PRIVATE)
    private val dir = File(app.filesDir, "userscripts")

    private fun strings(a: JSONArray?) = if (a == null) emptyList() else List(a.length()) { a.getString(it) }

    fun list(): List<UserScript> = try {
        val a = JSONArray(sp.getString("list", "[]"))
        List(a.length()) {
            val o = a.getJSONObject(it)
            UserScript(o.getString("id"), o.getString("name"), o.optBoolean("on", true),
                ScriptMode.values().getOrElse(o.optInt("mode")) { ScriptMode.ALL },
                strings(o.optJSONArray("white")), strings(o.optJSONArray("black")))
        }
    } catch (e: Exception) { emptyList() }

    private fun save(l: List<UserScript>) {
        val a = JSONArray()
        l.forEach {
            a.put(JSONObject().put("id", it.id).put("name", it.name).put("on", it.enabled).put("mode", it.mode.ordinal)
                .put("white", JSONArray(it.whitelist)).put("black", JSONArray(it.blacklist)))
        }
        sp.edit().putString("list", a.toString()).apply()
    }

    private fun file(id: String) = File(dir, "$id.js")
    fun code(id: String): String = try { file(id).readText() } catch (e: Exception) { "" }

    /** Adds a script; its @match / @include rules become the initial whitelist. */
    fun add(code: String, fallbackName: String): UserScript {
        val m = UserScripts.parseMeta(code)
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        val limited = m.matches.isNotEmpty() && m.matches.none { UserScripts.matchesEverything(it) }
        val s = UserScript(id, m.name ?: fallbackName.removeSuffix(".js").removeSuffix(".user"),
            mode = if (limited) ScriptMode.WHITELIST else ScriptMode.ALL, whitelist = if (limited) m.matches else emptyList())
        dir.mkdirs()
        file(id).writeText(code)
        save(list() + s)
        return s
    }

    fun setCode(id: String, code: String) { dir.mkdirs(); file(id).writeText(code) }
    fun update(s: UserScript) = save(list().map { if (it.id == s.id) s else it })
    fun setAllEnabled(on: Boolean) = save(list().map { it.copy(enabled = on) })
    fun remove(id: String) { save(list().filter { it.id != id }); file(id).delete() }
    fun clear() { list().forEach { file(it.id).delete() }; save(emptyList()) }
    fun move(id: String, by: Int) {
        val l = list().toMutableList()
        val i = l.indexOfFirst { it.id == id }
        if (i < 0 || i + by !in l.indices) return
        l.add(i + by, l.removeAt(i)); save(l)
    }

    /** What to inject, in list order. */
    fun injections(): List<String> = list().filter { it.enabled }.mapNotNull { s ->
        val c = code(s.id)
        if (c.isBlank()) null else UserScripts.wrap(s, c)
    }
}
