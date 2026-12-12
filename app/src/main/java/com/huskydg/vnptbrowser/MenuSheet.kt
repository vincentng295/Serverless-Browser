package com.huskydg.vnptbrowser

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch

/** What the sheet can trigger. Kept as lambdas so the sheet knows nothing about MainActivity. */
class MenuActions(
    val newTab: () -> Unit, val newIsolatedTab: () -> Unit, val bookmarks: () -> Unit, val history: () -> Unit, val downloads: () -> Unit,
    val share: () -> Unit, val install: () -> Unit, val find: () -> Unit, val home: () -> Unit, val settings: () -> Unit,
    val setDesktop: (Boolean) -> Unit, val setWebRtc: (Boolean) -> Unit, val setBgPlay: (Boolean) -> Unit, val toggleVpn: () -> Unit,
    val cthulhuToggle: (Boolean) -> Unit, val cthulhuConfig: () -> Unit,
    val clearData: () -> Unit, val trafficLog: () -> Unit, val crashLogs: () -> Unit, val console: () -> Unit, val userScripts: () -> Unit, val connTest: () -> Unit, val engineInfo: () -> Unit,
    val defaultBrowser: () -> Unit,
    val profiles: () -> Unit, val profileName: String,
    val adblockToggle: (Boolean) -> Unit, val adblockUpdate: () -> Unit, val adblockSub: String,
    val adblockDashboard: () -> Unit,
    val vpnActive: () -> Boolean,
)

/**
 * The "..." menu as a bottom sheet instead of a 16-line popup:
 *  - 2 rows of 4 shortcut tiles (browse + page actions),
 *  - 4 switches (desktop site, WebRTC, VPN mode, fingerprint spoofing),
 *  - "More tools" folded away by default (clear data, traffic log, connection test, engine info).
 */
class MenuSheet(private val ui: Ui, private val store: Store, private val a: MenuActions) {
    private val ctx = ui.ctx
    private val pal = ui.pal
    private val dialog = BottomSheetDialog(ctx)

    fun show() {
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, ui.dp(20), 0, ui.dp(12)) }

        root.addView(tiles(listOf(
            Tile(R.drawable.ic_add, R.string.new_tab, a.newTab),
            Tile(R.drawable.ic_mask, R.string.menu_isolated_tab, a.newIsolatedTab),
            Tile(R.drawable.ic_star, R.string.page_bookmarks, a.bookmarks),
            Tile(R.drawable.ic_history, R.string.menu_history, a.history))))
        root.addView(tiles(listOf(
            Tile(R.drawable.ic_download, R.string.menu_downloads, a.downloads),
            Tile(R.drawable.ic_share, R.string.menu_share, a.share),
            Tile(R.drawable.ic_search, R.string.find_in_page, a.find),
            Tile(R.drawable.ic_settings, R.string.settings, a.settings))))

        root.addView(ui.divider(), LinearLayout.LayoutParams(-1, ui.dp(1)).apply { topMargin = ui.dp(8); bottomMargin = ui.dp(4) })

        root.addView(row(R.drawable.ic_install, ctx.getString(R.string.menu_install), a.install))
        root.addView(row(R.drawable.ic_person, ctx.getString(R.string.profile_current, a.profileName), a.profiles))
        root.addView(row(R.drawable.ic_terminal, R.string.menu_console, a.console))
        root.addView(row(R.drawable.ic_file, R.string.us_title, a.userScripts))

        root.addView(switchRow(R.drawable.ic_desktop, ctx.getString(R.string.menu_desktop), null, store.desktop,
            { on -> a.setDesktop(on) }))
        root.addView(switchRow(R.drawable.ic_shield, ctx.getString(R.string.menu_webrtc), null, store.webrtcGuard,
            { on -> a.setWebRtc(on) }))
        root.addView(switchRow(R.drawable.ic_play_circle, ctx.getString(R.string.menu_bgplay), null, store.bgPlay,
            { on -> a.setBgPlay(on) }))
        root.addView(switchRow(R.drawable.ic_block, ctx.getString(R.string.menu_adblock), a.adblockSub, store.adblock,
            { on -> a.adblockToggle(on) }, onRow = { dialog.dismiss(); a.adblockDashboard() }))
        root.addView(switchRow(R.drawable.ic_vpn_key, ctx.getString(R.string.menu_vpn), null, a.vpnActive(),
            { _ -> dialog.dismiss(); a.toggleVpn() }))
        root.addView(switchRow(R.drawable.ic_visibility_off, ctx.getString(R.string.menu_cthulhu_short),
            ctx.getString(R.string.cthulhu_tap_config), store.cthulhu,
            { on -> a.cthulhuToggle(on) }, onRow = { dialog.dismiss(); a.cthulhuConfig() }))

        root.addView(ui.divider(), LinearLayout.LayoutParams(-1, ui.dp(1)).apply { topMargin = ui.dp(4) })

        // ---- folded tools ----
        val tools = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        tools.addView(row(R.drawable.ic_delete, R.string.menu_clear_data, a.clearData))
        tools.addView(row(R.drawable.ic_file, R.string.menu_traffic_log, a.trafficLog))
        tools.addView(row(R.drawable.ic_file, R.string.menu_crash_logs, a.crashLogs))
        tools.addView(row(R.drawable.ic_refresh, R.string.menu_adblock_update, a.adblockUpdate))
        tools.addView(row(R.drawable.ic_refresh, R.string.menu_conn_test, a.connTest))
        tools.addView(row(R.drawable.ic_info, R.string.menu_engine_info, a.engineInfo))
        tools.addView(row(R.drawable.ic_check, R.string.menu_default_browser, a.defaultBrowser))
        val chevron = icon(R.drawable.ic_arrow_down, pal.onSurfaceVariant)
        val more = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = ui.dp(52)
            setPadding(ui.dp(24), 0, ui.dp(24), 0); background = ui.ripple(false); isClickable = true
            addView(ui.tv(ctx.getString(R.string.menu_more_tools), 15f, pal.onSurfaceVariant, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(chevron)
            setOnClickListener {
                val open = tools.visibility != View.VISIBLE
                tools.visibility = if (open) View.VISIBLE else View.GONE
                chevron.setImageResource(if (open) R.drawable.ic_arrow_up else R.drawable.ic_arrow_down)
            }
        }
        root.addView(more)
        root.addView(tools)

        dialog.setContentView(ScrollView(ctx).apply { addView(root) })
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
                sheet.background = GradientDrawable().apply {
                    setColor(pal.surfaceContainer); val r = ui.dp(28).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                }
                BottomSheetBehavior.from(sheet).state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
        dialog.show()
    }

    private class Tile(val icon: Int, val label: Int, val action: () -> Unit)

    private fun icon(res: Int, tint: Int = pal.onSurface) = ImageView(ctx).apply {
        setImageResource(res); imageTintList = ColorStateList.valueOf(tint)
        layoutParams = LinearLayout.LayoutParams(ui.dp(24), ui.dp(24))
    }

    private fun tiles(items: List<Tile>): View = LinearLayout(ctx).apply {
        setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4))
        items.forEach { t ->
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding(ui.dp(2), ui.dp(6), ui.dp(2), ui.dp(6))
                background = ui.ripple(false); isClickable = true
                setOnClickListener { dialog.dismiss(); t.action() }
                addView(iconPill(t.icon))
                addView(ui.tv(ctx.getString(t.label), 12f, pal.onSurface).apply {
                    gravity = Gravity.CENTER; setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(6) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    /** Tonal rounded icon holder, like Material 3 action tiles. */
    private fun iconPill(res: Int): View = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER; background = ui.shape(pal.secondaryContainer, 16)
        addView(icon(res, pal.onSecondaryContainer))
        layoutParams = LinearLayout.LayoutParams(ui.dp(56), ui.dp(40))
    }

    private fun row(res: Int, title: Int, action: () -> Unit): View = row(res, ctx.getString(title), action)

    private fun row(res: Int, title: String, action: () -> Unit): View = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL; minimumHeight = ui.dp(52)
        setPadding(ui.dp(24), 0, ui.dp(24), 0); background = ui.ripple(false); isClickable = true
        setOnClickListener { dialog.dismiss(); action() }
        addView(icon(res))
        addView(ui.tv(title, 16f, pal.onSurface), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(24) })
    }

    private fun switchRow(res: Int, title: String, sub: String?, on: Boolean, onToggle: (Boolean) -> Unit, onRow: (() -> Unit)? = null): View {
        val sw = MaterialSwitch(ctx).apply { isChecked = on }
        return LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = ui.dp(56)
            setPadding(ui.dp(24), ui.dp(4), ui.dp(16), ui.dp(4))
            addView(icon(res))
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            col.addView(ui.tv(title, 16f, pal.onSurface))
            if (!sub.isNullOrEmpty()) col.addView(ui.tv(sub, 12f, pal.onSurfaceVariant))
            addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(24) })
            addView(sw)
            sw.setOnCheckedChangeListener { _, c -> onToggle(c) }
            background = ui.ripple(false); isClickable = true
            setOnClickListener { if (onRow != null) onRow() else sw.toggle() }
        }
    }
}
