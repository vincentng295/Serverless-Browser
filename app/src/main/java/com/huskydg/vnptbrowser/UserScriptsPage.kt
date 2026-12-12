package com.huskydg.vnptbrowser

import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch

/** The user script list: import, switch on/off, edit code and page rules, reorder, delete. */
class UserScriptsPage(
    ui: Ui, private val repo: UserScriptRepo, private val host: PageHost, private val site: String?,
    private val readOnly: Boolean, private val pickFiles: () -> Unit, private val changed: () -> Unit,
) : BasePage(ui) {

    init {
        val actions = mutableListOf<View>()
        if (!readOnly) {
            actions += ui.iconBtn(R.drawable.ic_download, ctx.getString(R.string.us_import)) { pickFiles() }
            actions += ui.iconBtn(R.drawable.ic_add, ctx.getString(R.string.us_new)) { edit(null) }
            actions += ui.iconBtn(R.drawable.ic_more_vert, ctx.getString(R.string.us_more)) { v ->
                ui.menu(v, listOf(
                    ctx.getString(R.string.us_enable_all) to { repo.setAllEnabled(true); apply() },
                    ctx.getString(R.string.us_disable_all) to { repo.setAllEnabled(false); apply() },
                    ctx.getString(R.string.us_delete_all) to { confirm(ctx.getString(R.string.us_delete_all)) { repo.clear(); apply() } },
                ))
            }
        }
        actions += ui.iconBtn(R.drawable.ic_close, ctx.getString(R.string.close)) { host.close() }
        setHeader(ui.header(ctx.getString(R.string.us_title), null, actions))
        refresh()
    }

    override fun onBack() = false

    private fun apply() { changed(); refresh() }

    fun refresh() {
        val out = mutableListOf<() -> View>()
        if (readOnly) out += { ui.section(ctx.getString(R.string.us_read_only)) }
        val scripts = repo.list()
        if (scripts.isEmpty()) out += { ui.empty(ctx.getString(R.string.us_empty)) }
        for (s in scripts) out += { rowFor(s) }
        cells.set(out)
    }

    private fun summary(s: UserScript) = when (s.mode) {
        ScriptMode.ALL -> ctx.getString(R.string.us_mode_all)
        ScriptMode.WHITELIST -> ctx.getString(R.string.us_mode_white) + ": " + s.whitelist.joinToString(", ")
        ScriptMode.BLACKLIST -> ctx.getString(R.string.us_mode_black) + ": " + s.blacklist.joinToString(", ")
    }

    private fun rowFor(s: UserScript): View {
        val trailing = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        if (!readOnly) {
            val sw = MaterialSwitch(ctx).apply { isChecked = s.enabled }
            sw.setOnCheckedChangeListener { _, on -> repo.update(s.copy(enabled = on)); apply() }
            trailing.addView(sw)
            trailing.addView(ui.iconBtn(R.drawable.ic_more_vert, ctx.getString(R.string.us_more)) { v -> menu(v, s) })
        }
        return ui.row(ui.glyphTile(R.drawable.ic_terminal), s.name, summary(s), trailing,
            onClick = { if (!readOnly) rules(s) })
    }

    private fun menu(anchor: View, s: UserScript) = ui.menu(anchor, listOf(
        ctx.getString(R.string.us_rules) to { rules(s) },
        ctx.getString(R.string.us_edit) to { edit(s) },
        ctx.getString(R.string.rename) to { rename(s) },
        ctx.getString(R.string.us_up) to { repo.move(s.id, -1); apply() },
        ctx.getString(R.string.us_down) to { repo.move(s.id, 1); apply() },
        ctx.getString(R.string.delete) to { confirm(s.name) { repo.remove(s.id); apply() } },
    ))

    private fun confirm(title: String, yes: () -> Unit) {
        MaterialAlertDialogBuilder(ctx).setTitle(title).setMessage(R.string.us_delete_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ -> yes() }.show()
    }

    private fun input(text: String, hintText: String, lines: Int) = EditText(ctx).apply {
        setText(text); hint = hintText; textSize = 14f
        inputType = if (lines == 1) InputType.TYPE_CLASS_TEXT
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        if (lines > 1) { minLines = lines; maxLines = 14; gravity = Gravity.TOP }
        setPadding(ui.dp(24), ui.dp(8), ui.dp(24), ui.dp(8))
    }

    private fun rename(s: UserScript) {
        val name = input(s.name, "", 1)
        MaterialAlertDialogBuilder(ctx).setTitle(R.string.rename).setView(name)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val n = name.text.toString().trim()
                if (n.isNotEmpty()) { repo.update(s.copy(name = n)); apply() }
            }.show()
    }

    /** All pages / whitelist / blacklist, one rule per line. Each list is kept when switching modes. */
    private fun rules(s: UserScript) {
        var white = s.whitelist.joinToString("\n")
        var black = s.blacklist.joinToString("\n")
        var mode = s.mode
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val group = RadioGroup(ctx).apply { setPadding(ui.dp(20), 0, ui.dp(20), 0) }
        val field = input("", "example.com\n*.google.*\nhttps://site.com/path*", 5)
        val addSite = ui.tv(ctx.getString(R.string.us_add_site, site ?: ""), 14f, pal.primary, bold = true).apply {
            setPadding(ui.dp(24), ui.dp(12), ui.dp(24), ui.dp(12)); background = ui.ripple(false); isClickable = true
            setOnClickListener {
                val cur = field.text.toString().trimEnd()
                if (site != null && site !in cur.lines()) field.setText(if (cur.isEmpty()) site else "$cur\n$site")
            }
        }
        fun keep() {
            if (mode == ScriptMode.WHITELIST) white = field.text.toString()
            if (mode == ScriptMode.BLACKLIST) black = field.text.toString()
        }
        fun show() {
            field.setText(if (mode == ScriptMode.WHITELIST) white else black)
            field.visibility = if (mode == ScriptMode.ALL) View.GONE else View.VISIBLE
            addSite.visibility = if (mode == ScriptMode.ALL || site == null) View.GONE else View.VISIBLE
        }
        val labels = listOf(R.string.us_mode_all, R.string.us_mode_white, R.string.us_mode_black)
        ScriptMode.values().forEachIndexed { i, m ->
            val b = RadioButton(ctx).apply { id = View.generateViewId(); text = ctx.getString(labels[i]) }
            group.addView(b)
            if (m == mode) group.check(b.id)
            b.setOnClickListener { keep(); mode = m; show() }
        }
        box.addView(group); box.addView(field); box.addView(addSite)
        show()
        MaterialAlertDialogBuilder(ctx).setTitle(s.name).setView(ScrollView(ctx).apply { addView(box) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                keep()
                fun lines(t: String) = t.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                repo.update(s.copy(mode = mode, whitelist = lines(white), blacklist = lines(black))); apply()
            }.show()
    }

    private fun edit(s: UserScript?) {
        val old = if (s == null) TEMPLATE else repo.code(s.id)
        if (old.length > 200_000) { host.toast(ctx.getString(R.string.us_too_big)); return }
        val code = input(old, "", 10)
        MaterialAlertDialogBuilder(ctx).setTitle(s?.name ?: ctx.getString(R.string.us_new)).setView(code)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val text = code.text.toString()
                if (text.isNotBlank()) {
                    if (s == null) repo.add(text, "script") else repo.setCode(s.id, text)
                    apply()
                }
            }.show()
    }

    private companion object {
        const val TEMPLATE = "// ==UserScript==\n// @name     My script\n// @run-at   document-end\n// ==/UserScript==\n\n"
    }
}
