package com.huskydg.vnptbrowser

/* User script model, "==UserScript==" metadata, URL rules and the injected wrapper. No Android imports. */

/** Where a script runs: every page, only the listed pages, or every page except the listed ones. */
enum class ScriptMode { ALL, WHITELIST, BLACKLIST }

data class UserScript(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val mode: ScriptMode = ScriptMode.ALL,
    val whitelist: List<String> = emptyList(),
    val blacklist: List<String> = emptyList(),
)

class ScriptMeta(
    val name: String?, val version: String?, val matches: List<String>, val excludes: List<String>,
    val runAt: String, val noFrames: Boolean, val unsupported: List<String>,
)

object UserScripts {
    private val SUPPORTED_GRANTS = setOf("none", "unsafeWindow", "window.close", "GM_addStyle", "GM_getValue", "GM_setValue",
        "GM_deleteValue", "GM_listValues", "GM_log", "GM_info", "GM_openInTab", "GM_setClipboard",
        "GM.addStyle", "GM.getValue", "GM.setValue", "GM.deleteValue", "GM.listValues", "GM.info", "GM.openInTab", "GM.setClipboard")

    fun parseMeta(code: String): ScriptMeta {
        val tags = mutableListOf<Pair<String, String>>()
        var inside = false
        for (line in code.lineSequence()) {
            val t = line.trim()
            if (!t.startsWith("//")) continue
            val body = t.removePrefix("//").trim()
            if (body == "==UserScript==") inside = true
            else if (body == "==/UserScript==") break
            else if (inside && body.startsWith("@")) {
                val p = body.drop(1).split(Regex("\\s+"), 2)
                tags += p[0] to p.getOrElse(1) { "" }.trim()
            }
        }
        fun all(k: String) = tags.filter { it.first == k && it.second.isNotEmpty() }.map { it.second }
        val unsupported = all("grant").filter { it !in SUPPORTED_GRANTS }.toMutableList()
        if (all("require").isNotEmpty()) unsupported += "@require"
        if (all("resource").isNotEmpty()) unsupported += "@resource"
        return ScriptMeta(all("name").firstOrNull(), all("version").firstOrNull(), all("match") + all("include"),
            all("exclude") + all("exclude-match"), all("run-at").firstOrNull() ?: "document-idle",
            tags.any { it.first == "noframes" }, unsupported.distinct())
    }

    fun matchesEverything(p: String) = p == "*" || p == "*://*/*" || p == "http*://*/*"

    private fun glob(s: String, star: String): String {
        val b = StringBuilder()
        for (c in s) when {
            c == '*' -> b.append(star)
            c in "\\^$.|?+()[]{}/" -> b.append('\\').append(c)
            else -> b.append(c)
        }
        return b.toString()
    }

    /**
     * A rule -> regular expression over the page URL (without #fragment). Accepted forms:
     * "example.com" (and subdomains), "example.com/path" (prefix), "*.google.*", "https://site.com/a*", "/regex/".
     */
    fun toRegex(rule: String): String? {
        val r = rule.trim()
        if (r.isEmpty()) return null
        if (r.length > 2 && r.startsWith("/") && r.endsWith("/")) return r.substring(1, r.length - 1)
        if (matchesEverything(r)) return "^(https?|file):"
        val full = "://" in r
        val scheme = if (full) r.substringBefore("://") else "*"
        val rest = if (full) r.substringAfter("://") else r
        var host = rest.substringBefore('/')
        var path = if ('/' in rest) "/" + rest.substringAfter('/') else ""
        if (!full) {
            if (!host.startsWith("*")) host = "*.$host"
            if (path.isNotEmpty() && !path.endsWith("*")) path += "*"
        }
        val schemeRe = if (scheme == "*" || scheme == "http*") "https?" else glob(scheme, "[a-z]*")
        val tld = host.endsWith(".tld")
        if (tld) host = host.removeSuffix(".tld")
        var hostRe = when {
            host == "*" -> "[^/]*"
            host.startsWith("*.") -> "([^/]*\\.)?" + glob(host.drop(2), "[^/]*")
            else -> glob(host, "[^/]*")
        }
        if (tld) hostRe += "\\.[a-z]{2,}(\\.[a-z]{2})?"
        val pathRe = if (path.isEmpty()) "([\\/?].*)?" else glob(path, ".*")
        return "^$schemeRe:\\/\\/$hostRe(:\\d+)?$pathRe$"
    }

    private fun jsStr(s: String): String {
        val b = StringBuilder("\"")
        for (c in s) when {
            c == '"' || c == '\\' -> b.append('\\').append(c)
            c < ' ' || c == '\u2028' || c == '\u2029' || c == '<' -> b.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> b.append(c)
        }
        return b.append('"').toString()
    }

    private fun jsList(rules: List<String>) = rules.mapNotNull { toRegex(it) }.joinToString(",", "[", "]") { jsStr(it) }

    /** The document-start script for [s]: checks the rules, then runs the code at its @run-at moment. */
    fun wrap(s: UserScript, code: String): String {
        val m = parseMeta(code)
        val include = when (s.mode) { ScriptMode.WHITELIST -> jsList(s.whitelist); else -> "null" }
        val exclude = jsList(m.excludes + if (s.mode == ScriptMode.BLACKLIST) s.blacklist else emptyList())
        val frames = if (m.noFrames) "if (window.top !== window) return;" else ""
        return """(function(){
if (!/^(https?|file):$/.test(location.protocol)) return;
$frames
var url = location.href.split('#')[0];
function hit(l){ return l.some(function(r){ try { return new RegExp(r, 'i').test(url); } catch (e) { return false; } }); }
var inc = $include;
if ((inc && !hit(inc)) || hit($exclude)) return;
var P = 'us:' + ${jsStr(s.id)} + ':';
var GM_info = {script: {name: ${jsStr(s.name)}, version: ${jsStr(m.version ?: "")}}, scriptHandler: 'MagicBrowser'};
var unsafeWindow = window;
function GM_getValue(k, d){ try { var v = localStorage.getItem(P + k); return v === null ? d : JSON.parse(v); } catch (e) { return d; } }
function GM_setValue(k, v){ try { localStorage.setItem(P + k, JSON.stringify(v)); } catch (e) {} }
function GM_deleteValue(k){ try { localStorage.removeItem(P + k); } catch (e) {} }
function GM_listValues(){ try { return Object.keys(localStorage).filter(function(k){ return k.indexOf(P) === 0; }).map(function(k){ return k.slice(P.length); }); } catch (e) { return []; } }
function GM_addStyle(css){ var e = document.createElement('style'); e.textContent = css;
  var add = function(){ (document.head || document.documentElement).appendChild(e); };
  if (document.documentElement) add(); else document.addEventListener('DOMContentLoaded', add); return e; }
function GM_log(){ console.log.apply(console, arguments); }
function GM_openInTab(u){ return window.open(u, '_blank'); }
function GM_setClipboard(t){ if (navigator.clipboard) navigator.clipboard.writeText(t); }
function later(f){ return function(a, b){ return Promise.resolve(f(a, b)); }; }
var GM = {info: GM_info, getValue: later(GM_getValue), setValue: later(GM_setValue), deleteValue: later(GM_deleteValue),
  listValues: later(GM_listValues), addStyle: later(GM_addStyle), openInTab: later(GM_openInTab), setClipboard: later(GM_setClipboard)};
function run(){
try {
$code
} catch (e) { console.error('[userscript ' + GM_info.script.name + ']', e); }
}
var at = ${jsStr(m.runAt)};
if (at === 'document-start') run();
else if (at === 'document-idle') {
  if (document.readyState === 'complete') run(); else window.addEventListener('load', run, {once: true});
} else if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', run, {once: true});
else run();
})();"""
    }
}
