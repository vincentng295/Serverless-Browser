package com.huskydg.vnptbrowser

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.widget.doAfterTextChanged
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * Console (Menu -> Console): like the DevTools console, per tab.
 *  - collects console.log/info/warn/error/debug and uncaught JS errors (WebChromeClient.onConsoleMessage),
 *  - collects failed / blocked sub-resource requests (WebViewClient.onReceivedError / onReceivedHttpError),
 *  - lets you run JavaScript in the current tab (global scope) and shows the result.
 */

object ConLevel {
    const val LOG = 0
    const val DEBUG = 1
    const val WARN = 2
    const val ERROR = 3
    const val NET = 4     // failed / blocked request
    const val INPUT = 5   // what the user typed
    const val RESULT = 6  // value of the typed expression
    const val RESULT_ERR = 7
    const val SYS = 8     // separators ("navigated to ...")
}

class ConEntry(val ts: Long, val level: Int, val text: String, val src: String = "")

/** Ring buffer of console entries of one tab. Touched on the UI thread only. */
class ConsoleLog {
    private val items = ArrayList<ConEntry>()
    val history = ArrayList<String>() // commands typed in the console, oldest first
    var listener: (() -> Unit)? = null

    fun add(level: Int, text: String, src: String = "") {
        items.add(ConEntry(System.currentTimeMillis(), level, text.take(MAX_TEXT), src))
        if (items.size > MAX_ENTRIES) items.subList(0, MAX_ENTRIES / 10).clear()
        listener?.invoke()
    }

    fun snapshot(): List<ConEntry> = ArrayList(items)

    fun clear() { items.clear(); listener?.invoke() }

    fun remember(cmd: String) {
        history.remove(cmd); history.add(cmd)
        if (history.size > 50) history.removeAt(0)
    }

    companion object {
        const val MAX_ENTRIES = 1000
        const val MAX_TEXT = 20_000

        /**
         * Runs user code in the page's global scope (indirect eval) and returns the formatted value as a string.
         * Errors come back prefixed with \u0000ERR. A thenable is reported as pending; its settled value is then
         * written with console.log / console.error, so it shows up in the console like any other message.
         * __CODE__ is replaced by a JSON string literal.
         */
        const val EVAL_JS = """(function(code){
  function fmt(v){
    var t = typeof v;
    if (v === undefined) return 'undefined';
    if (v === null) return 'null';
    if (t === 'string') return JSON.stringify(v);
    if (t === 'bigint') return v + 'n';
    if (t === 'symbol' || t === 'function') return String(v);
    if (v instanceof Error) return v.stack || String(v);
    if (typeof Node !== 'undefined' && v instanceof Node) return v.outerHTML || v.nodeValue || String(v);
    try {
      var seen = [];
      var s = JSON.stringify(v, function(k, x){
        if (typeof x === 'bigint') return x + 'n';
        if (typeof x === 'function') return '[Function]';
        if (typeof x === 'object' && x !== null) { if (seen.indexOf(x) >= 0) return '[Circular]'; seen.push(x); }
        return x;
      }, 2);
      return s === undefined ? String(v) : s;
    } catch (e) { return String(v); }
  }
  try {
    var r = (0, eval)(code);
    if (r && typeof r.then === 'function') {
      r.then(function(v){ console.log('Promise resolved: ' + fmt(v)); },
             function(e){ console.error('Promise rejected: ' + fmt(e)); });
      return 'Promise {<pending>}';
    }
    return fmt(r);
  } catch (e) {
    return '\u0000ERR' + (e && e.stack ? e.stack : String(e));
  }
})(__CODE__)"""
    }
}

class ConsolePage(
    private val ui: Ui,
    private val log: ConsoleLog,
    private val title: String,
    private val host: PageHost,
    private val onRun: (String) -> Unit,
) : Page {
    private val ctx = ui.ctx
    private val pal = ui.pal
    private val dark = ColorUtils.calculateLuminance(pal.surface) < 0.5
    private val warnColor = if (dark) 0xFFFFB74D.toInt() else 0xFF8A5300.toInt()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var levelFilter = 0 // 0 all, 1 errors, 2 warnings, 3 logs, 4 debug
    private var textFilter = ""
    private val expanded = HashSet<ConEntry>()
    private var shown: List<ConEntry> = emptyList()
    private var histPos = -1

    private val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(pal.surface); isClickable = true }
    private val headerHolder = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val filterInput = EditText(ctx).apply {
        background = null; textSize = 15f; setTextColor(pal.onSurface); setHintTextColor(pal.onSurfaceVariant)
        hint = ctx.getString(R.string.console_filter_hint); setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT
        setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)); visibility = View.GONE
    }
    private val list = ListView(ctx).apply {
        divider = null; selector = ColorDrawable(Color.TRANSPARENT); setBackgroundColor(pal.surface)
        transcriptMode = ListView.TRANSCRIPT_MODE_NORMAL // follow new messages only while scrolled to the bottom
    }
    private val emptyView = ui.empty(ctx.getString(R.string.console_empty)).apply { setPadding(ui.dp(32), 0, ui.dp(32), 0) }
    private val input = EditText(ctx).apply {
        background = ui.shape(pal.surfaceContainerHigh, 20)
        typeface = Typeface.MONOSPACE; textSize = 14f; setTextColor(pal.onSurface); setHintTextColor(pal.onSurfaceVariant)
        hint = ctx.getString(R.string.console_input_hint)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        maxLines = 4; setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10))
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, convert: View?, parent: ViewGroup?): View = rowFor(shown[i])
    }

    override val view: View get() = root

    init {
        showHeader()
        root.addView(headerHolder, LinearLayout.LayoutParams(-1, -2))
        root.addView(filterInput, LinearLayout.LayoutParams(-1, -2))
        root.addView(ui.divider())
        val body = android.widget.FrameLayout(ctx)
        body.addView(list, android.widget.FrameLayout.LayoutParams(-1, -1))
        body.addView(emptyView, android.widget.FrameLayout.LayoutParams(-1, -1))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(ui.divider())

        val run = ui.iconBtn(R.drawable.ic_play, ctx.getString(R.string.console_run)) { run() }
        val hist = ui.iconBtn(R.drawable.ic_arrow_up, ctx.getString(R.string.console_history)) { prevCommand() }
        root.addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(8), ui.dp(6), ui.dp(4), ui.dp(6))
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(hist); addView(run)
        }, LinearLayout.LayoutParams(-1, -2))

        list.adapter = adapter
        filterInput.doAfterTextChanged { textFilter = it?.toString()?.trim()?.lowercase() ?: ""; refresh() }
        log.listener = { refresh() }
        refresh()
        list.post { list.setSelection(adapter.count - 1) }
    }

    private fun showHeader() {
        headerHolder.removeAllViews()
        headerHolder.addView(ui.header(ctx.getString(R.string.console_title) + " · " + title, null, listOf(
            ui.iconBtn(R.drawable.ic_search, ctx.getString(R.string.search)) { toggleFilter() },
            ui.iconBtn(R.drawable.ic_sort, ctx.getString(R.string.console_level)) { v -> levelMenu(v) },
            ui.iconBtn(R.drawable.ic_more_vert, ctx.getString(R.string.console_more)) { v -> moreMenu(v) },
            ui.iconBtn(R.drawable.ic_close, ctx.getString(R.string.close)) { host.close() },
        )))
    }

    private fun toggleFilter() {
        if (filterInput.visibility == View.VISIBLE) {
            filterInput.setText(""); filterInput.visibility = View.GONE; ui.hideKeyboard(filterInput)
        } else {
            filterInput.visibility = View.VISIBLE; filterInput.requestFocus()
            (ctx.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(filterInput, 0)
        }
    }

    private fun levelMenu(anchor: View) {
        val names = listOf(R.string.console_level_all, R.string.console_level_errors, R.string.console_level_warnings,
            R.string.console_level_logs, R.string.console_level_debug).map { ctx.getString(it) }
        ui.menu(anchor, names.mapIndexed { i, n -> (if (i == levelFilter) "✓ " else "    ") + n to { levelFilter = i; refresh() } })
    }

    private fun moreMenu(anchor: View) {
        ui.menu(anchor, listOf(
            ctx.getString(R.string.console_copy_all) to { ui.copy(dump()); host.toast(ctx.getString(R.string.console_copied)) },
            ctx.getString(R.string.share) to {
                try { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, dump()), null)) }
                catch (_: Exception) {}
            },
            ctx.getString(R.string.console_clear) to { log.clear(); expanded.clear() },
        ))
    }

    private fun dump(): String = shown.joinToString("\n") {
        "[${timeFmt.format(Date(it.ts))}] ${prefix(it.level)}${it.text}" + if (it.src.isNotEmpty()) "  (${it.src})" else ""
    }

    private fun run() {
        val code = input.text.toString().trim()
        if (code.isEmpty()) return
        input.setText(""); histPos = -1
        onRun(code)
    }

    private fun prevCommand() {
        if (log.history.isEmpty()) return
        histPos = if (histPos < 0) log.history.lastIndex else histPos - 1
        if (histPos < 0) { input.setText(""); return }
        input.setText(log.history[histPos]); input.setSelection(input.text.length)
    }

    private fun visible(e: ConEntry): Boolean {
        when (e.level) {
            ConLevel.INPUT, ConLevel.RESULT, ConLevel.RESULT_ERR, ConLevel.SYS -> return true
        }
        val ok = when (levelFilter) {
            1 -> e.level == ConLevel.ERROR || e.level == ConLevel.NET
            2 -> e.level == ConLevel.WARN
            3 -> e.level == ConLevel.LOG
            4 -> e.level == ConLevel.DEBUG
            else -> true
        }
        return ok && (textFilter.isEmpty() || e.text.lowercase().contains(textFilter) || e.src.lowercase().contains(textFilter))
    }

    private fun refresh() {
        shown = log.snapshot().filter { visible(it) }
        adapter.notifyDataSetChanged()
        emptyView.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun prefix(level: Int) = when (level) {
        ConLevel.INPUT -> "› "
        ConLevel.RESULT -> "← "
        ConLevel.RESULT_ERR -> "✖ "
        ConLevel.ERROR -> "✖ "
        ConLevel.WARN -> "⚠ "
        ConLevel.NET -> "⇄ "
        else -> ""
    }

    private fun rowFor(e: ConEntry): View {
        if (e.level == ConLevel.SYS) return ui.tv(e.text, 11f, pal.onSurfaceVariant).apply {
            gravity = Gravity.CENTER; setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6)); setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE
            setBackgroundColor(pal.surfaceContainer)
        }
        val (fg, bg) = when (e.level) {
            ConLevel.ERROR, ConLevel.NET, ConLevel.RESULT_ERR -> pal.error to ColorUtils.setAlphaComponent(pal.error, 0x1C)
            ConLevel.WARN -> warnColor to ColorUtils.setAlphaComponent(warnColor, 0x1C)
            ConLevel.INPUT -> pal.primary to Color.TRANSPARENT
            ConLevel.DEBUG -> pal.onSurfaceVariant to Color.TRANSPARENT
            else -> pal.onSurface to Color.TRANSPARENT
        }
        val open = e in expanded
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); isClickable = true
            setPadding(ui.dp(12), ui.dp(5), ui.dp(12), ui.dp(5))
            setOnClickListener { if (!expanded.remove(e)) expanded.add(e); adapter.notifyDataSetChanged() }
            setOnLongClickListener {
                ui.menu(it, listOf(ctx.getString(R.string.console_copy) to { ui.copy(e.text); host.toast(ctx.getString(R.string.console_copied)) }))
                true
            }
        }
        col.addView(TextView(ctx).apply {
            typeface = Typeface.MONOSPACE; textSize = 12f; setTextColor(fg); text = prefix(e.level) + e.text
            if (!open) { maxLines = MAX_LINES; ellipsize = TextUtils.TruncateAt.END }
        })
        val meta = timeFmt.format(Date(e.ts)) + if (e.src.isNotEmpty()) "  " + e.src else ""
        col.addView(ui.tv(meta, 10f, pal.onSurfaceVariant).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE })
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(col, LinearLayout.LayoutParams(-1, -2))
            addView(ui.divider())
        }
    }

    override fun onBack(): Boolean {
        if (filterInput.visibility == View.VISIBLE) { toggleFilter(); return true }
        return false
    }

    override fun dispose() { log.listener = null }

    private companion object { const val MAX_LINES = 8 }
}
