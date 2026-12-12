package com.huskydg.vnptbrowser

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.os.SystemClock
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import engine.Engine
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import com.google.android.material.R as MR

class Tab(val web: WebView) {
    var title = ""
    var url = ""
    var thumb: Bitmap? = null
    var rtc: androidx.webkit.ScriptHandler? = null
    var cth: androidx.webkit.ScriptHandler? = null
    var ubo: androidx.webkit.ScriptHandler? = null
    var bgp: androidx.webkit.ScriptHandler? = null
    var userScripts: List<androidx.webkit.ScriptHandler> = emptyList()
    /** Isolated tab ("Tab độc lập"): name of its temporary WebView profile (own cookies/storage/cache), null for normal tabs. */
    var profile: String? = null
    var cookies: CookieManager? = null
    var storage: WebStorage? = null
    var seed = 0 // per-profile fingerprint seed
    var ntp = false // local New Tab page is showing (must be rebuilt when colors change)
    /** Menu -> Console: console.* messages, JS errors and failed requests of this tab. */
    val console = ConsoleLog()
}

const val TMP_PREFIX = "tmp_"
private const val ISO_BG = 0xFF000000.toInt()
private const val ISO_BAR = 0xFF0B0B0B.toInt()
private const val ISO_PILL = 0xFF1E1E1E.toInt()
private const val ISO_TEXT = 0xFFEDEDED.toInt()
private const val ISO_SUB = 0xFF9A9A9A.toInt()

private class Sug(val icon: Int, val title: String, val sub: String?, val target: String)

class Dl(val name: String) {
    @Volatile var done = 0L
    @Volatile var total = -1L
    @Volatile var state = 0 // 0 loading, 1 done, 2 error
    @Volatile var cancelled = false
}

open class MainActivity : AppCompatActivity() {
    private val DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    // Mobile UA like regular Chrome: drop "; wv" and "Version/x.y" so Google doesn't treat it as an embedded WebView
    private val mobileUa by lazy {
        WebSettings.getDefaultUserAgent(this).replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "")
    }

    companion object {
        const val ACTION_STOP_VPN = "com.huskydg.vnptbrowser.action.STOP_VPN"
        private const val EXTRA_SHOW_PROFILES = "show_profiles"
        /** Browser + web app windows living in this process; they share the engine, cookies and filters. */
        val instances = java.util.Collections.synchronizedSet(mutableSetOf<MainActivity>())
        /** Any window up? VpnModeService stops the engine itself when VPN Mode ends after the last one is gone. */
        val alive get() = instances.isNotEmpty()
    }

    /** True in [WebAppActivity]: one site, full screen, no address/tab bars, no saved session (see WebShortcut). */
    protected open val webApp = false
    private var live = false
    private var appColor = 0

    private lateinit var store: Store
    private lateinit var pal: Palette
    private lateinit var urlPill: LinearLayout
    private val icons = mutableListOf<ImageView>()
    private var statusKind = 0
    private lateinit var mainCol: LinearLayout
    private lateinit var fullHolder: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var urlBar: EditText
    private lateinit var status: ImageView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var webArea: FrameLayout
    private lateinit var connect: ConnectScreen
    private lateinit var container: FrameLayout
    private lateinit var suggestList: ListView
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var starBtn: ImageButton
    private lateinit var tabBtn: TextView
    private lateinit var isoBadge: ImageView
    private lateinit var rootFrame: FrameLayout
    private var page: Page? = null
    private var pageMaker: (() -> Page)? = null

    private val tabs = mutableListOf<Tab>()
    private var cur: Tab? = null
    private var ready = false
    @Volatile private var exitIp = "" // IP that websites see through the Worker (for the WebRTC guard)
    private var proxyPort = 0
    private var proxyHost = "127.0.0.1"
    @Volatile private var caCert: X509Certificate? = null

    private var settingUrl = false
    private var suggestTargets: List<String> = emptyList()
    private var scrollAccum = 0
    private var barsHidden = false
    private var barsLockUntil = 0L // after hiding/showing the bars, ignore scroll events caused by WebView resizing
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var permCb: ((Map<String, Boolean>) -> Unit)? = null
    private val running = mutableListOf<Dl>()

    private val fileLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
        fileCb = null
    }
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        permCb?.invoke(r); permCb = null
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun night() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    // ============================== UI ==============================
    override fun onCreate(s: Bundle?) {
        if (SecondWindow.active && SecondWindow.profileId == null) { super.onCreate(null); finish(); return } // its profile is gone
        store = Store(this)
        if (!store.isMain && !isolatedSupported()) { Store.setActive(this, Store.MAIN); store = Store(this) } // no WebView profiles: user profiles can't keep their data apart
        applyNightMode()
        super.onCreate(s)
        pal = Palette(this)
        AdBlock.clearLog() // the log never carries over to another user profile
        AdBlock.init(applicationContext) // uBlock Origin filter engine (process-wide; loads its saved lists in the background)
        AdBlock.onContentScript = { instances.toList().forEach { a -> a.runOnUiThread { if (a.live) a.tabs.forEach { a.installUbo(it) } } } } // lists (re)loaded: new cosmetic/scriptlet script

        mainCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // --- Top bar: [home] [ (status) address (reload) ] ---
        status = ImageView(this).apply {
            setPadding(dp(14), dp(12), dp(6), dp(12)); contentDescription = getString(R.string.engine_status_desc)
            setOnClickListener { showSiteInfo() }
        }
        urlBar = EditText(this).apply {
            background = null; textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(); setPadding(dp(4), dp(8), dp(4), dp(8))
            hint = getString(R.string.url_hint); imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, _, _ -> go(text.toString()); true }
            setOnFocusChangeListener { _, f -> if (!f) hideSuggestions() }
        }
        urlBar.doAfterTextChanged { if (urlBar.hasFocus() && !settingUrl) updateSuggestions(it?.toString() ?: "") }
        urlPill = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        urlPill.addView(status, LinearLayout.LayoutParams(dp(44), dp(48)))
        urlPill.addView(urlBar, LinearLayout.LayoutParams(0, -2, 1f))
        urlPill.addView(iconBtn(R.drawable.ic_refresh, getString(R.string.reload)) { cur?.web?.reload() }, LinearLayout.LayoutParams(dp(44), dp(48)))

        topBar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(6), dp(12), dp(6)) }
        topBar.addView(iconBtn(R.drawable.ic_home, getString(R.string.home)) { go(store.home) }, LinearLayout.LayoutParams(dp(48), dp(48)))
        topBar.addView(urlPill, LinearLayout.LayoutParams(0, dp(48), 1f))

        progress = LinearProgressIndicator(this).apply { max = 100; trackThickness = dp(3); visibility = View.GONE }

        findBar = LinearLayout(this).apply { visibility = View.GONE; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(8), 0) }
        findInput = EditText(this).apply { hint = getString(R.string.find_in_page); background = null; setSingleLine() }
        findInput.doAfterTextChanged { cur?.web?.findAllAsync(it?.toString() ?: "") }
        findBar.addView(findInput, LinearLayout.LayoutParams(0, -2, 1f))
        findBar.addView(iconBtn(R.drawable.ic_arrow_up, getString(R.string.find_prev)) { cur?.web?.findNext(false) }, LinearLayout.LayoutParams(dp(48), dp(48)))
        findBar.addView(iconBtn(R.drawable.ic_arrow_down, getString(R.string.find_next)) { cur?.web?.findNext(true) }, LinearLayout.LayoutParams(dp(48), dp(48)))
        findBar.addView(iconBtn(R.drawable.ic_close, getString(R.string.close)) { closeFind() }, LinearLayout.LayoutParams(dp(48), dp(48)))

        // Suggestion list (local bookmarks + history, no network calls outside the engine)
        suggestList = ListView(this).apply { visibility = View.GONE; divider = null }
        suggestList.setOnItemClickListener { _, _, i, _ -> go(suggestTargets[i]) }

        container = FrameLayout(this)
        swipe = SwipeRefreshLayout(this).apply {
            addView(container, ViewGroup.LayoutParams(-1, -1))
            setOnChildScrollUpCallback { _, _ -> (cur?.web?.scrollY ?: 0) > 0 }
            setOnRefreshListener { cur?.web?.reload() }
        }

        // --- Bottom bar ---
        bottomBar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        starBtn = iconBtn(R.drawable.ic_star_border, "Bookmark") { toggleBookmark() }
        tabBtn = TextView(this).apply {
            gravity = Gravity.CENTER; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; text = "1"
        }
        val tabCell = FrameLayout(this).apply {
            background = ripple(); contentDescription = "Tab"; setOnClickListener { showTabs() }
            addView(tabBtn, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            isoBadge = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_mask); imageTintList = ColorStateList.valueOf(pal.primary); visibility = View.GONE
            }
            addView(isoBadge, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(2), dp(2), 0) })
        }
        listOf(
            iconBtn(R.drawable.ic_arrow_back, getString(R.string.back)) { cur?.web?.let { if (it.canGoBack()) it.goBack() } },
            iconBtn(R.drawable.ic_arrow_forward, getString(R.string.forward)) { cur?.web?.let { if (it.canGoForward()) it.goForward() } },
            starBtn, tabCell,
            iconBtn(R.drawable.ic_more_vert, "Menu") { showMenu(it) }
        ).forEach { bottomBar.addView(it, LinearLayout.LayoutParams(0, dp(56), 1f)) }

        mainCol.addView(topBar)
        mainCol.addView(progress, LinearLayout.LayoutParams(-1, dp(3)))
        mainCol.addView(findBar)
        mainCol.addView(suggestList, LinearLayout.LayoutParams(-1, 0, 1f))
        // the web area: pages, with the "Establishing connection…" screen over them until the proxy is ready
        connect = ConnectScreen(Ui(this, pal), { startEngine() }, { showSettings() })
        webArea = FrameLayout(this).apply {
            addView(swipe, FrameLayout.LayoutParams(-1, -1))
            addView(connect.view, FrameLayout.LayoutParams(-1, -1))
        }
        mainCol.addView(webArea, LinearLayout.LayoutParams(-1, 0, 1f))
        mainCol.addView(bottomBar)

        fullHolder = FrameLayout(this).apply { visibility = View.GONE; setBackgroundColor(Color.BLACK) }
        rootFrame = FrameLayout(this)
        rootFrame.addView(mainCol, FrameLayout.LayoutParams(-1, -1))
        rootFrame.addView(fullHolder, FrameLayout.LayoutParams(-1, -1))
        // targetSdk 35+ forces edge-to-edge: pad the root by the system bars / cutout / IME ourselves.
        // (Bars are hidden in video fullscreen, so the insets drop to 0 and fullHolder still fills the screen.)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { v, insets ->
            val b = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(rootFrame)
        // targetSdk 36+: onBackPressed() is no longer called (predictive back) -> use the dispatcher
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { handleBack(this) }
        })

        recolor()
        live = true; instances.add(this)
        if (webApp) { topBar.visibility = View.GONE; bottomBar.visibility = View.GONE; barsHidden = true; appTaskDescription(null) }
        showLastCrash()
        // Keep a live WebView (offline New Tab page) from the very start: before, there was none until the engine
        // was ready, and the WebView browser process idled with no WebView -> native SIGTRAP after ~10 s.
        if (tabs.isEmpty()) newTab(null)
        container.post { sweepProfiles() } // temporary profiles left by a killed app (after the UI is up)
        startEngine(reuse = Engine.vpnActive() || (instances.size > 1 && Engine.proxyPort() != 0L)) // another window already runs it
        takeLink(intent)
        if (intent?.action == ACTION_STOP_VPN) stopVpn(true) // "Stop" in the notification started a fresh Activity
        if (!store.welcomed && !SecondWindow.active && !webApp) showWelcome()
    }

    /** First launch only: introduces the browser and recommends self-hosting the Worker. */
    private fun showWelcome() {
        store.welcomed = true
        showPage {
            IntroPage(Ui(this, pal), { setDefaultBrowser() },
                guide = { closePage(); linkUrl = Store.REPO_URL; openLink() }, done = { closePage() })
        }
    }

    private val roleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) toast(getString(R.string.default_browser_done))
    }

    /** Android 12+ only hands web links from other apps to the default browser. */
    private fun setDefaultBrowser() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = getSystemService(android.app.role.RoleManager::class.java)
                val role = android.app.role.RoleManager.ROLE_BROWSER
                if (rm.isRoleHeld(role)) { toast(getString(R.string.default_browser_done)); return }
                // the system silently refuses the request after the user declined it twice: settings still work then
                if (rm.isRoleAvailable(role) && !getPreferences(MODE_PRIVATE).getBoolean("asked_role", false)) {
                    getPreferences(MODE_PRIVATE).edit().putBoolean("asked_role", true).apply()
                    roleLauncher.launch(rm.createRequestRoleIntent(role)); return
                }
            }
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        } catch (e: Exception) { toast(getString(R.string.default_browser_manual)) }
    }

    // ---- links from other apps ----
    private var linkUrl: String? = null // waits until the connection is up and the profile is open

    /** Takes the web link out of [i] (a tapped link, or shared text), so it isn't opened again later. */
    private fun takeLink(i: Intent?) {
        if (i == null || (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 && !webApp)) return
        val text = when (i.action) {
            Intent.ACTION_VIEW -> i.dataString
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        } ?: return
        // http(s) only: this Activity is exported, other apps must not get javascript: or file: URLs loaded
        linkUrl = Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(text.trim())?.value ?: return
        setIntent(Intent(this, javaClass))
    }

    private fun openLink() {
        val u = linkUrl ?: return
        if (!ready || locked() || pickerOpen) return
        linkUrl = null
        if (page !is IntroPage) closePage()
        exitFullscreen()
        if (webApp && cur != null) { cur?.web?.loadUrl(u); return } // a web app has one window: load into it
        newTab(u)
    }

    private fun ripple(): Drawable? {
        val a = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
        return a.getDrawable(0).also { a.recycle() }
    }

    private fun iconBtn(res: Int, desc: String, onClick: (View) -> Unit) = ImageButton(this).apply {
        setImageResource(res); contentDescription = desc; background = ripple()
        scaleType = ImageView.ScaleType.CENTER; setPadding(0, 0, 0, 0); setOnClickListener(onClick)
    }.also { icons += it }

    private fun shape(color: Int, radiusDp: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radiusDp).toFloat() }

    /** 4 = Direct / HTTP / SOCKS5 mode: not tunneled through the Worker (red broken padlock). 0 = starting, 1 = secure (ECH), 2 = error, 3 = connected but this page's site has no ECH (name visible) */
    private fun setStatus(k: Int) {
        statusKind = k
        when (k) {
            0 -> connect.connecting(connectHow())
            2 -> {} // showError() fills in the message
            else -> connect.hide()
        }
        status.setImageResource(when (k) { 1 -> R.drawable.ic_lock; 2 -> R.drawable.ic_warning; 3 -> R.drawable.ic_lock_alert; 4 -> R.drawable.ic_lock_broken; else -> R.drawable.ic_search })
        status.imageTintList = ColorStateList.valueOf(when (k) { 1 -> pal.primary; 2, 4 -> pal.error; 3 -> Color.rgb(0xF9, 0xA8, 0x25); else -> pal.onSurfaceVariant })
    }

    /** Padlock with "!" when the current page's host is a Cloudflare site reached without ECH (Blind mode). */
    private fun refreshLock() {
        if (statusKind != 1 && statusKind != 3) return
        val host = try { Uri.parse(cur?.url ?: "").host } catch (e: Exception) { null }
        val noEch = host != null && try { Engine.hostNoECH(host) } catch (e: Throwable) { false }
        val want = if (noEch) 3 else 1
        if (want != statusKind) setStatus(want)
    }

    private fun applyNightMode() {
        AppCompatDelegate.setDefaultNightMode(
            when (store.darkMode) { 1 -> AppCompatDelegate.MODE_NIGHT_NO; 2 -> AppCompatDelegate.MODE_NIGHT_YES; else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM }
        )
    }

    /** Re-applies the theme (+ Monet) after a light/dark switch without Activity recreation, then reloads the palette. */
    private fun refreshTheme() {
        theme.applyStyle(R.style.Theme_VnptBrowser, true)
        DynamicColors.applyToActivityIfAvailable(this)
        pal = Palette(this)
    }

    private fun recolor() {
        refreshTheme()
        val n = night()
        window.statusBarColor = pal.surface
        window.navigationBarColor = pal.surfaceContainer
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !n; isAppearanceLightNavigationBars = !n
        }
        mainCol.setBackgroundColor(pal.surface)
        rootFrame.setBackgroundColor(pal.surface)
        topBar.setBackgroundColor(pal.surface)
        urlPill.background = shape(pal.surfaceContainerHigh, 24)
        urlBar.setTextColor(pal.onSurface); urlBar.setHintTextColor(pal.onSurfaceVariant)
        findBar.setBackgroundColor(pal.surfaceContainer)
        findInput.setTextColor(pal.onSurface); findInput.setHintTextColor(pal.onSurfaceVariant)
        suggestList.setBackgroundColor(pal.surface)
        bottomBar.setBackgroundColor(pal.surfaceContainer)
        swipe.setColorSchemeColors(pal.primary)
        swipe.setProgressBackgroundColorSchemeColor(pal.surfaceContainerHigh)
        progress.setIndicatorColor(pal.primary); progress.trackColor = pal.surfaceContainerHigh
        val tint = ColorStateList.valueOf(pal.onSurfaceVariant)
        icons.forEach { it.imageTintList = tint }
        updateTabBtn()
        setStatus(statusKind)
        updateStar()
        tabs.forEach { applyWeb(it.web); it.web.setBackgroundColor(if (it.profile != null) ISO_BG else pal.surface) }
        tabs.filter { it.ntp }.forEach { loadNewTabPage(it) }
        applyIsoChrome()
        pageMaker?.let { showPage(it) } // an open History/Bookmarks/Downloads page picks up the new colors
    }

    override fun onConfigurationChanged(c: Configuration) { super.onConfigurationChanged(c); recolor() }

    // ============================== Tab ==============================
    @SuppressLint("SetJavaScriptEnabled")
    /**
     * @param isolated open it in a brand-new temporary profile (throws if the WebView can't do profiles)
     * @param parent for popups: share the opener's profile
     */
    private fun newTab(url: String?, load: Boolean = true, isolated: Boolean = false, parent: Tab? = null): Tab {
        BgPlay.enabled = store.bgPlay
        val tab = Tab(BgWebView(this))
        val w = tab.web
        val profName = parent?.profile ?: if (isolated) TMP_PREFIX + java.util.UUID.randomUUID().toString().replace("-", "").take(12) else null
        if (profName != null) {
            try {
                // Must happen before the WebView loads anything
                val prof = ProfileStore.getInstance().getOrCreateProfile(profName)
                WebViewCompat.setProfile(w, profName)
                tab.profile = profName; tab.cookies = prof.cookieManager; tab.storage = prof.webStorage
                tab.seed = parent?.seed ?: (1..Int.MAX_VALUE).random()
            } catch (e: Exception) { w.destroy(); throw IllegalStateException(e) }
        } else store.webProfile?.let { name ->
            // User profile: its own persistent WebView profile (cookies/storage/cache). Normal tab otherwise (history etc.).
            try {
                val prof = ProfileStore.getInstance().getOrCreateProfile(name)
                WebViewCompat.setProfile(w, name)
                tab.cookies = prof.cookieManager; tab.storage = prof.webStorage
            } catch (e: Exception) { w.destroy(); throw IllegalStateException(e) }
        }
        w.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(true)
            builtInZoomControls = true; displayZoomControls = false
        }
        ViewCompat.setImportantForAutofill(w, View.IMPORTANT_FOR_AUTOFILL_YES) // Android Autofill (password saving)
        applyWeb(w)
        (tab.cookies ?: CookieManager.getInstance()).setAcceptThirdPartyCookies(w, store.thirdPartyCookies)
        installRtc(tab)
        installCth(tab)
        w.addJavascriptInterface(AdBlockBridge { store.adblockOn(it) }, AdBlock.bridgeName) // pages ask it what the filters do on their site
        installUbo(tab)
        w.addJavascriptInterface(BgPlayBridge(this, tab) { bgTab = it; askNotifications() }, BgPlay.bridgeName)
        installBgPlay(tab)
        installUserScripts(tab, UserScriptRepo(this).injections())
        w.setBackgroundColor(if (tab.profile != null) ISO_BG else pal.surface)

        w.setOnScrollChangeListener { _, _, y, _, oy ->
            if (tab !== cur) return@setOnScrollChangeListener
            if (SystemClock.uptimeMillis() < barsLockUntil) { scrollAccum = 0; return@setOnScrollChangeListener }
            val dy = y - oy
            if (y <= 0) { showBars(); return@setOnScrollChangeListener }
            if (dy * scrollAccum < 0) scrollAccum = 0
            scrollAccum += dy
            if (scrollAccum > dp(64) && y > dp(200)) hideBars() else if (scrollAccum < -dp(64)) showBars()
        }

        w.webViewClient = object : WebViewClient() {
            override fun onReceivedHttpAuthRequest(v: WebView, h: HttpAuthHandler, host: String, realm: String?) {
                // Credentials of the HTTP proxy (the request's host is the proxy itself)
                if (store.mode == Store.MODE_HTTP && store.proxyUser.isNotEmpty() && host.equals(proxyHost, true)) h.proceed(store.proxyUser, store.proxyPass)
                else super.onReceivedHttpAuthRequest(v, h, host, realm)
            }
            // Without this, the death of the WebView renderer process kills the whole app (no Java stack trace, so no crash dialog)
            override fun onRenderProcessGone(v: WebView, d: android.webkit.RenderProcessGoneDetail): Boolean {
                try {
                    java.io.File(filesDir, App.CRASH_FILE).writeText(
                        "WebView renderer process gone\ndidCrash=${d.didCrash()} (false = killed by the system, e.g. low memory)\n" +
                        "priorityAtExit=${if (Build.VERSION.SDK_INT >= 26) d.rendererPriorityAtExit() else -1}\nurl=${tab.url}\nprofile=${tab.profile}\n" +
                        "webview=${WebViewCompat.getCurrentWebViewPackage(this@MainActivity)?.let { it.packageName + " " + it.versionName }}")
                } catch (_: Throwable) {}
                toast("WebView renderer stopped (${if (d.didCrash()) "crash" else "killed"}), tab reset")
                closeTab(tab) // destroys the dead WebView; opens a fresh tab if it was the last one
                return true
            }
            override fun onReceivedSslError(v: WebView, h: SslErrorHandler, e: SslError) {
                if (caCert != null && signedByOurCa(e.certificate)) h.proceed() else h.cancel()
            }
            /** uBlock Origin network filtering: sub-requests only (never the page itself), judged against the page or frame they come from. */
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                if (r.isForMainFrame || !store.adblockOn(tab.url) || !AdBlock.ready) return null
                val u = r.url.toString()
                if (!u.startsWith("http://") && !u.startsWith("https://")) return null
                val origin = r.requestHeaders["Referer"]?.takeIf { it.isNotBlank() } ?: tab.url
                if (origin.isBlank()) return null
                return if (AdBlock.shouldBlock(u, origin, requestType(r), record = tab.profile == null))
                    WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                else null
            }
            // Console: failed / blocked requests (page or sub-resources)
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                tab.console.add(ConLevel.NET, "${r.method} ${r.url} -> ${e.description} (${e.errorCode})")
            }
            override fun onReceivedHttpError(v: WebView, r: WebResourceRequest, e: WebResourceResponse) {
                val blocked = e.statusCode == 403 && e.reasonPhrase == "Blocked"
                tab.console.add(ConLevel.NET, "${r.method} ${r.url} -> " +
                    if (blocked) getString(R.string.console_blocked) else "${e.statusCode} ${e.reasonPhrase ?: ""}".trim())
            }
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val u = r.url.toString()
                if (u.startsWith("http://") || u.startsWith("https://") || u.startsWith("about:") ||
                    u.startsWith("blob:") || u.startsWith("data:")) return false
                if (u.startsWith("file:") || u.startsWith("content:")) return true
                try {
                    val i = Intent.parseUri(u, Intent.URI_INTENT_SCHEME).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE); component = null; selector = null
                    }
                    startActivity(i)
                } catch (e: Exception) { toast(getString(R.string.err_open_link)) }
                return true
            }
            override fun onPageStarted(v: WebView, u: String, f: Bitmap?) {
                if (!isNewTabUrl(u)) tab.console.add(ConLevel.SYS, getString(R.string.console_navigated, u))
                tab.url = if (isNewTabUrl(u)) "" else u
                if (!isNewTabUrl(u)) tab.ntp = false
                if (tab === cur) { setUrlText(tab.url); updateStar(); showBars(); refreshLock() }
            }
            // SPAs change the URL via history.pushState: no onPageStarted/Finished fire, so update here
            override fun doUpdateVisitedHistory(v: WebView, u: String, isReload: Boolean) {
                if (isNewTabUrl(u)) return
                tab.url = u
                if (tab === cur) { if (!urlBar.hasFocus()) setUrlText(u); updateStar(); refreshLock() }
            }
            override fun onPageFinished(v: WebView, u: String) {
                if (isNewTabUrl(u)) { tab.url = ""; tab.title = getString(R.string.new_tab) }
                else { tab.url = u; tab.title = v.title ?: u; if (tab.profile == null) store.addHistory(tab.title, u) } // isolated tabs leave no history
                if (tab === cur) { setUrlText(tab.url); updateStar(); refreshLock() }
                if (webApp && tab === cur) readThemeColor(v)
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, p: Int) {
                if (tab !== cur) return
                progress.progress = p
                refreshLock()
                progress.visibility = if (p >= 100) View.GONE else View.VISIBLE
                if (p >= 100) swipe.isRefreshing = false
            }
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                val lvl = when (m.messageLevel()) {
                    ConsoleMessage.MessageLevel.ERROR -> ConLevel.ERROR
                    ConsoleMessage.MessageLevel.WARNING -> ConLevel.WARN
                    ConsoleMessage.MessageLevel.DEBUG -> ConLevel.DEBUG
                    else -> ConLevel.LOG
                }
                val src = if (m.sourceId().isNullOrEmpty()) "" else "${m.sourceId()}:${m.lineNumber()}"
                tab.console.add(lvl, m.message() ?: "", src)
                return super.onConsoleMessage(m) // keep the copy in logcat
            }
            override fun onReceivedIcon(v: WebView, icon: Bitmap?) {
                val h = try { Uri.parse(v.url ?: "").host } catch (e: Exception) { null }
                if (tab.profile == null) Fav.put(this@MainActivity, h, icon)
            }
            override fun onReceivedTitle(v: WebView, t: String?) { if (!isNewTabUrl(v.url ?: "")) tab.title = t ?: "" }
            override fun onCreateWindow(v: WebView, dialog: Boolean, user: Boolean, msg: Message): Boolean {
                val t = newTab(null, load = false, parent = tab)
                (msg.obj as WebView.WebViewTransport).webView = t.web
                msg.sendToTarget()
                return true
            }
            override fun onCloseWindow(v: WebView) { closeTab(tab) }
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null); fileCb = cb
                return try { fileLauncher.launch(p.createIntent()); true } catch (e: Exception) { fileCb = null; false }
            }
            // Fullscreen video
            override fun onShowCustomView(view: View, cb: CustomViewCallback) {
                if (customView != null) { cb.onCustomViewHidden(); return }
                customView = view; customCb = cb
                fullHolder.addView(view, FrameLayout.LayoutParams(-1, -1))
                fullHolder.visibility = View.VISIBLE; mainCol.visibility = View.GONE
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            }
            override fun onHideCustomView() { exitFullscreen() }
            // Camera / micro
            override fun onPermissionRequest(r: PermissionRequest) {
                val need = mutableListOf<String>(); val grant = mutableListOf<String>(); val label = mutableListOf<String>()
                for (res in r.resources) when (res) {
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE -> { need += Manifest.permission.CAMERA; grant += res; label += getString(R.string.perm_camera) }
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE -> { need += Manifest.permission.RECORD_AUDIO; grant += res; label += getString(R.string.perm_mic) }
                }
                if (need.isEmpty()) { r.deny(); return }
                askPermission(getString(R.string.perm_use, r.origin.host, label.joinToString(getString(R.string.perm_sep))), need, false) { ok ->
                    if (ok) r.grant(grant.toTypedArray()) else r.deny()
                }
            }
            // Location
            override fun onGeolocationPermissionsShowPrompt(origin: String, cb: GeolocationPermissions.Callback) {
                askPermission(getString(R.string.perm_location, origin),
                    listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), true) { ok ->
                    cb.invoke(origin, ok, false)
                }
            }
        }
        w.setDownloadListener { u, ua, cd, mime, _ -> download(u, ua, cd, mime, tab) }

        tabs.add(tab)
        select(tab)
        if (load) { if (url == null) loadNewTabPage(tab) else w.loadUrl(url) }
        return tab
    }

    private fun isNewTabUrl(u: String) = u.isBlank() || u.startsWith("data:") || u == "about:blank"

    private fun loadNewTabPage(tab: Tab) {
        tab.url = ""; tab.title = getString(R.string.new_tab); tab.ntp = true
        val page = if (tab.profile != null) NewTabPage.isolatedHtml(store, getString(R.string.menu_isolated_tab), getString(R.string.isolated_desc), getString(R.string.url_hint))
                   else NewTabPage.html(store, pal, getString(R.string.url_hint))
        tab.web.loadDataWithBaseURL(null, page, "text/html", "utf-8", null)
        if (tab === cur) setUrlText("")
    }

    private fun select(tab: Tab) {
        cur?.let { if (it !== tab) capture(it) }
        cur = tab
        closeFind(); hideSuggestions(); showBars()
        container.removeAllViews()
        (tab.web.parent as? ViewGroup)?.removeView(tab.web)
        container.addView(tab.web, FrameLayout.LayoutParams(-1, -1))
        setUrlText(tab.url)
        progress.visibility = View.GONE
        swipe.isRefreshing = false
        tabBtn.text = tabs.size.toString()
        updateTabBtn()
        applyIsoChrome()
        updateStar()
    }

    private fun closeTab(tab: Tab) {
        val i = tabs.indexOf(tab)
        if (i < 0) return
        tabs.removeAt(i)
        (tab.web.parent as? ViewGroup)?.removeView(tab.web)
        tab.web.destroy()
        tab.thumb = null
        tab.profile?.let { releaseProfile(it) }
        if (tabs.isEmpty()) { cur = null; newTab(null) }
        else if (tab === cur) select(tabs[minOf(i, tabs.lastIndex)])
        else tabBtn.text = tabs.size.toString()
    }

    private fun isolatedSupported() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    private fun newIsolatedTab() {
        if (!isolatedSupported()) { toast(getString(R.string.isolated_unsupported)); return }
        try { newTab(null, isolated = true); toast(getString(R.string.isolated_started)) }
        catch (e: Exception) { toast(getString(R.string.isolated_unsupported)) }
    }

    /** Deletes a temporary profile once no tab uses it. WebView may still hold it for a moment, so retry; leftovers are swept at next start. */
    private fun releaseProfile(name: String, attempt: Int = 0) {
        if (tabs.any { it.profile == name }) return
        if (!live) return
        try { ProfileStore.getInstance().deleteProfile(name) }
        catch (e: IllegalStateException) { if (live && attempt < 10) container.postDelayed({ releaseProfile(name, attempt + 1) }, 700L) }
        catch (e: Exception) { /* unsupported / already gone */ }
    }

    /** If the previous run crashed, show the saved stack trace so it can be copied and reported. */
    private fun showLastCrash() {
        val f = java.io.File(filesDir, App.CRASH_FILE)
        var text = if (f.exists()) try { f.readText() } catch (e: Exception) { "" } else ""
        f.delete()
        if (text.isBlank()) text = lastExitReason() ?: return
        appendCrashHistory(text)
        MaterialAlertDialogBuilder(this).setTitle(getString(R.string.crash_title))
            .setMessage(text.take(3000))
            .setPositiveButton(getString(R.string.crash_copy)) { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("crash", text))
            }.setNegativeButton(getString(R.string.close), null).show()
    }

    // Crash logs are kept in the app's private storage: filesDir/crash_history.txt (oldest first, newest last, capped at ~100 KB).
    // last_crash.txt only holds the crash waiting to be shown at next launch; it is moved here once shown.
    private fun crashHistoryFile() = java.io.File(filesDir, "crash_history.txt")

    private fun appendCrashHistory(text: String) {
        try {
            val f = crashHistoryFile()
            val old = if (f.exists()) f.readText() else ""
            f.writeText((old + "=== ${java.util.Date()} ===\n$text\n\n").takeLast(100_000))
        } catch (_: Throwable) {}
    }

    /** Menu → More tools → Crash logs: read, export to Downloads, or clear. */
    private fun showCrashLogs() {
        val f = crashHistoryFile()
        val text = try { if (f.exists()) f.readText() else "" } catch (_: Exception) { "" }
        val b = MaterialAlertDialogBuilder(this).setTitle(getString(R.string.crash_logs_title))
        if (text.isBlank()) { b.setMessage(getString(R.string.crash_logs_empty)).setPositiveButton(getString(R.string.close), null).show(); return }
        b.setView(monoScroll(text))
            .setPositiveButton(getString(R.string.crash_export)) { _, _ -> exportCrashLogs(text) }
            .setNeutralButton(getString(R.string.crash_clear)) { _, _ -> f.delete(); toast(getString(R.string.cleared)) }
            .setNegativeButton(getString(R.string.close), null).show()
    }

    private fun exportCrashLogs(text: String) {
        val name = "magic-browser-crash-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".txt"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
                contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
                toast(getString(R.string.crash_exported, name)); return
            }
        } catch (_: Throwable) {}
        // Android < 10 or the save failed: hand the text to the share sheet
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    }

    /** No Java crash file: ask Android why the process died last time (native crash, low memory, signal...). Android 11+. */
    private fun lastExitReason(): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            val prefs = getSharedPreferences("exitinfo", MODE_PRIVATE)
            val seen = prefs.getLong("seen", 0L)
            val e = am.getHistoricalProcessExitReasons(packageName, 0, 5)
                .firstOrNull { it.timestamp > seen && it.reason != android.app.ApplicationExitInfo.REASON_USER_REQUESTED &&
                    it.reason != android.app.ApplicationExitInfo.REASON_USER_STOPPED && it.reason != android.app.ApplicationExitInfo.REASON_EXIT_SELF &&
                    it.reason != android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED &&
                    !(it.reason == android.app.ApplicationExitInfo.REASON_OTHER && it.description?.contains("isolated not needed") == true) } ?: return null
            prefs.edit().putLong("seen", e.timestamp).apply()
            val names = mapOf(android.app.ApplicationExitInfo.REASON_CRASH to "CRASH", android.app.ApplicationExitInfo.REASON_CRASH_NATIVE to "CRASH_NATIVE",
                android.app.ApplicationExitInfo.REASON_SIGNALED to "SIGNALED", android.app.ApplicationExitInfo.REASON_LOW_MEMORY to "LOW_MEMORY",
                android.app.ApplicationExitInfo.REASON_ANR to "ANR", android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to "EXCESSIVE_RESOURCE_USAGE",
                android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to "INITIALIZATION_FAILURE", android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE to "PERMISSION_CHANGE",
                android.app.ApplicationExitInfo.REASON_OTHER to "OTHER")
            "Process exit info (Android)\nreason=${names[e.reason] ?: e.reason}\nstatus=${e.status}\ndescription=${e.description}\n" +
                "importance=${e.importance}\npssKb=${e.pss}\nrssKb=${e.rss}\ntime=${java.util.Date(e.timestamp)}\n" +
                "webview=${WebViewCompat.getCurrentWebViewPackage(this)?.let { it.packageName + " " + it.versionName }}" + tombstoneHints(e)
        } catch (_: Throwable) { null }
    }

    /** Native crashes carry a tombstone: pull its readable strings (library paths, thread names, symbols) to see which library crashed. */
    private fun tombstoneHints(e: android.app.ApplicationExitInfo): String {
        if (e.reason != android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) return ""
        return try {
            val bytes = e.traceInputStream?.use { it.readBytes() } ?: return "\ntombstone: not available"
            val out = LinkedHashSet<String>(); val sb = StringBuilder()
            for (x in bytes) {
                val c = x.toInt() and 0xFF
                if (c in 32..126) sb.append(c.toChar()) else { if (sb.length >= 5) out.add(sb.toString()); sb.setLength(0) }
            }
            if (sb.length >= 5) out.add(sb.toString())
            val summary = try { tombstoneSummary(bytes) } catch (_: Throwable) { "(could not decode)" }
            "\ntombstone summary:\n$summary\ntombstone (${bytes.size} bytes) strings:\n" + out.take(80).joinToString("\n")
        } catch (_: Throwable) { "\ntombstone: unreadable" }
    }

    /** Minimal protobuf walk: calls f(fieldNumber, wireType, varintValue, start, end) for each field in b[start, end). */
    private fun pbWalk(b: ByteArray, start: Int, end: Int, f: (Int, Int, Long, Int, Int) -> Unit) {
        var p = start
        fun varint(): Long { var v = 0L; var sh = 0; while (true) { val x = b[p++].toInt() and 0xFF; v = v or ((x and 0x7F).toLong() shl sh); if (x < 0x80) return v; sh += 7 } }
        while (p < end) {
            val tag = varint(); val num = (tag shr 3).toInt()
            when ((tag and 7).toInt()) {
                0 -> f(num, 0, varint(), 0, 0)
                1 -> { f(num, 1, 0, p, p + 8); p += 8 }
                2 -> { val l = varint().toInt(); f(num, 2, 0, p, p + l); p += l }
                5 -> { f(num, 5, 0, p, p + 4); p += 4 }
                else -> return
            }
        }
    }

    /** Decodes the parts of an Android tombstone (tombstone.proto) that matter: signal, abort message, and the CRASHING thread's backtrace. */
    private fun tombstoneSummary(b: ByteArray): String {
        var tid = -1L; var abortMsg = ""; var sig = ""
        val causes = ArrayList<String>()
        val threads = HashMap<Long, IntArray>()
        pbWalk(b, 0, b.size) { n, w, v, s, e ->
            if (n == 6 && w == 0) tid = v
            else if (n == 14 && w == 2) abortMsg = String(b, s, e - s)
            else if (n == 10 && w == 2) {
                var nm = ""; var cn = ""
                pbWalk(b, s, e) { n2, w2, _, s2, e2 -> if (n2 == 2 && w2 == 2) nm = String(b, s2, e2 - s2) else if (n2 == 4 && w2 == 2) cn = String(b, s2, e2 - s2) }
                sig = "$nm $cn"
            } else if (n == 15 && w == 2) {
                pbWalk(b, s, e) { n2, w2, _, s2, e2 -> if (n2 == 1 && w2 == 2) causes.add(String(b, s2, e2 - s2)) }
            } else if (n == 16 && w == 2) {
                var key = -1L; var vs = 0; var ve = 0
                pbWalk(b, s, e) { n2, w2, v2, s2, e2 -> if (n2 == 1 && w2 == 0) key = v2 else if (n2 == 2 && w2 == 2) { vs = s2; ve = e2 } }
                threads[key] = intArrayOf(vs, ve)
            }
        }
        val sb = StringBuilder("crashing tid=$tid signal=$sig\n")
        if (abortMsg.isNotEmpty()) sb.append("abort message: $abortMsg\n")
        causes.forEach { sb.append("cause: $it\n") }
        val r = threads[tid]
        if (r == null) sb.append("(crashing thread not found among ${threads.size} threads)\n")
        else {
            var name = ""; val frames = ArrayList<String>()
            pbWalk(b, r[0], r[1]) { n, w, _, s, e ->
                if (n == 2 && w == 2) name = String(b, s, e - s)
                else if (n == 4 && w == 2) {
                    var fn = ""; var file = ""; var off = 0L; var pc = 0L
                    pbWalk(b, s, e) { n3, w3, v3, s3, e3 ->
                        if (n3 == 1 && w3 == 0) pc = v3 else if (n3 == 4 && w3 == 2) fn = String(b, s3, e3 - s3)
                        else if (n3 == 5 && w3 == 0) off = v3 else if (n3 == 6 && w3 == 2) file = String(b, s3, e3 - s3)
                    }
                    frames.add("#${frames.size} $file ${fn.ifEmpty { "?" }}+$off (rel_pc=0x${pc.toString(16)})")
                }
            }
            sb.append("crashing thread: $name\n")
            frames.take(40).forEach { sb.append(it).append('\n') }
        }
        return sb.toString()
    }

    private fun sweepProfiles() {
        if (!isolatedSupported()) return
        try {
            val ps = ProfileStore.getInstance()
            val live = tabs.mapNotNull { it.profile }.toSet()
            val keep = Store.profiles(this).filter { (it.window == 2) == SecondWindow.active }.map { Store.webProfileName(it.id) }.toSet() // deleted user profiles leave their WebView data behind
            for (n in ps.getAllProfileNames()) {
                val stale = (n.startsWith(TMP_PREFIX) && n !in live) || (n.startsWith(Store.WEB_PREFIX) && n !in keep)
                if (stale) try { ps.deleteProfile(n) } catch (e: Throwable) { }
            }
        } catch (e: Throwable) { }
    }

    /** Black "mask" look of the bars while an isolated tab is showing; back to the theme colors otherwise. */
    private fun applyIsoChrome() {
        val iso = cur?.profile != null
        val n = night()
        isoBadge.visibility = if (iso) View.VISIBLE else View.GONE
        window.statusBarColor = if (iso) ISO_BG else pal.surface
        window.navigationBarColor = if (iso) ISO_BAR else pal.surfaceContainer
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !n && !iso; isAppearanceLightNavigationBars = !n && !iso
        }
        mainCol.setBackgroundColor(if (iso) ISO_BG else pal.surface)
        rootFrame.setBackgroundColor(if (iso) ISO_BG else pal.surface)
        topBar.setBackgroundColor(if (iso) ISO_BG else pal.surface)
        urlPill.background = shape(if (iso) ISO_PILL else pal.surfaceContainerHigh, 24)
        urlBar.setTextColor(if (iso) ISO_TEXT else pal.onSurface); urlBar.setHintTextColor(if (iso) ISO_SUB else pal.onSurfaceVariant)
        bottomBar.setBackgroundColor(if (iso) ISO_BAR else pal.surfaceContainer)
        if (webApp && appColor != 0) applyAppColor(appColor)
        val tint = ColorStateList.valueOf(if (iso) ISO_SUB else pal.onSurfaceVariant)
        icons.forEach { it.imageTintList = tint }
        container.setBackgroundColor(if (iso) ISO_BG else pal.surface)
        setStatus(statusKind) // the lock icon keeps its own state color
    }

    private fun updateTabBtn() {
        val iso = cur?.profile != null
        val c = if (iso) pal.primary else pal.onSurfaceVariant
        tabBtn.setTextColor(c)
        tabBtn.background = GradientDrawable().apply {
            setColor(if (iso) pal.primaryContainer else Color.TRANSPARENT); setStroke(dp(2), c); cornerRadius = dp(6).toFloat()
        }
    }

    private fun applyWeb(w: WebView) {
        val d = store.desktop
        w.settings.userAgentString = if (d) DESKTOP_UA else mobileUa
        w.settings.useWideViewPort = d
        w.settings.loadWithOverviewMode = d
        w.settings.mediaPlaybackRequiresUserGesture = !store.bgPlay // Play from the notification has no user gesture
        w.settings.textZoom = store.textZoom
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(w.settings, night())
        }
    }

    private fun showSiteInfo() {
        val t = cur ?: return
        if (!t.url.startsWith("http")) { showEngineInfo(); return }
        SiteInfoSheet(Ui(this, pal), store, t.url, statusKind, t.web, t.cookies ?: CookieManager.getInstance(), t.storage ?: WebStorage.getInstance(), { showEngineInfo() }, { t.web.reload() }).show()
    }

    private fun installRtc(t: Tab) {
        t.rtc?.remove(); t.rtc = null
        if (!store.webrtcGuard || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        t.rtc = WebViewCompat.addDocumentStartJavaScript(t.web, WebRtcGuard.script(exitIp), setOf("*"))
    }

    /** uBlock Origin cosmetic filters + scriptlets for this tab's pages (the script asks the app what applies to each site). */
    private fun installUbo(t: Tab) {
        t.ubo?.remove(); t.ubo = null
        val js = AdBlock.contentScript
        if (js.isEmpty() || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        t.ubo = WebViewCompat.addDocumentStartJavaScript(t.web, js, setOf("*"))
    }

    /** Background playback (see BgPlay): pages always look visible and report when media plays. */
    private fun installBgPlay(t: Tab) {
        t.bgp?.remove(); t.bgp = null
        if (!store.bgPlay || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        t.bgp = WebViewCompat.addDocumentStartJavaScript(t.web, BgPlay.script, setOf("*"))
    }

    private fun installUserScripts(t: Tab, scripts: List<String>) {
        t.userScripts.forEach { it.remove() }; t.userScripts = emptyList()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        t.userScripts = scripts.map { WebViewCompat.addDocumentStartJavaScript(t.web, it, setOf("*")) }
    }

    private fun userScriptsChanged() {
        val scripts = UserScriptRepo(this).injections()
        instances.toList().forEach { a -> if (a.live) a.tabs.forEach { a.installUserScripts(it, scripts) } }
        cur?.web?.reload()
    }

    private fun showUserScripts() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) toast(getString(R.string.us_unsupported))
        showPage {
            val site = cur?.url?.takeIf { it.startsWith("http") }?.let { hostName(it).removePrefix("www.") }
            UserScriptsPage(Ui(this, pal), UserScriptRepo(this), pageHost, site, SecondWindow.active,
                { scriptLauncher.launch(arrayOf("*/*")) }, { userScriptsChanged() })
        }
    }

    /** Several .js files can be picked at once. */
    private val scriptLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        val repo = UserScriptRepo(this)
        var added = 0
        var failed = 0
        val unsupported = mutableListOf<String>()
        for (uri in uris) {
            try {
                val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: uri.lastPathSegment ?: "script.js"
                if (!name.endsWith(".js", true)) { failed++; continue }
                val bytes = contentResolver.openInputStream(uri)!!.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        require(out.size() <= 2_000_000)
                    }
                    out.toByteArray()
                }
                val code = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
                val s = repo.add(code, name)
                added++
                val missing = UserScripts.parseMeta(code).unsupported
                if (missing.isNotEmpty()) unsupported += s.name + ": " + missing.joinToString(", ")
            } catch (e: Exception) { failed++ }
        }
        toast(getString(R.string.us_imported, added, failed))
        if (added > 0) userScriptsChanged()
        (page as? UserScriptsPage)?.refresh()
        if (unsupported.isNotEmpty()) MaterialAlertDialogBuilder(this).setTitle(R.string.us_unsupported_api)
            .setMessage(unsupported.joinToString("\n")).setPositiveButton(R.string.ok, null).show()
    }

    private var bgTab: Tab? = null

    /** Artwork for the media notification, fetched through the engine like the page itself; scaled down for the notification. */
    private fun loadArtwork(u: String): Bitmap? {
        if (!u.startsWith("http")) return null
        val conn = URL(u).openConnection(javaProxy()) as HttpURLConnection
        conn.connectTimeout = 8000; conn.readTimeout = 8000
        return try {
            val bytes = conn.inputStream.use { it.readBytes() }
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            var ss = 1; while (o.outWidth / ss > 512 || o.outHeight / ss > 512) ss *= 2
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = ss })
        } finally { conn.disconnect() }
    }

    /** "Install / Add to Home screen": asks for the name, then pins a launcher shortcut with the site's icon. */
    private fun installShortcut() {
        val t = cur ?: return
        val url = t.url
        if (!url.startsWith("http")) { toast(getString(R.string.install_not_web)); return }
        if (!WebShortcut.supported(this)) { toast(getString(R.string.install_unsupported)); return }
        val host = Uri.parse(url).host ?: ""
        val input = EditText(this).apply { setText(t.title.ifEmpty { host }); setSelectAllOnFocus(true); isSingleLine = true }
        val asApp = CheckBox(this).apply { text = getString(R.string.install_as_app); isChecked = true }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0)
            addView(input); addView(asApp)
            addView(TextView(this@MainActivity).apply { text = getString(R.string.install_as_app_sub); textSize = 12f; setTextColor(pal.onSurfaceVariant) })
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.menu_install).setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.install_add) { _, _ ->
                val name = input.text.toString().trim().ifEmpty { host }
                t.web.evaluateJavascript(WebShortcut.ICON_JS) { r ->
                    val iconUrl = r?.trim('"')?.replace("\\/", "/") ?: ""
                    val small = if (t.profile == null) Fav.get(this, host) else null
                    Executors.newSingleThreadExecutor().execute {
                        val big = if (iconUrl.startsWith("http")) try { loadArtwork(iconUrl) } catch (_: Throwable) { null } else null
                        val bmp = WebShortcut.icon(big ?: small ?: t.web.favicon, name, host)
                        runOnUiThread { if (!WebShortcut.pin(this, url, name, bmp, asApp.isChecked)) toast(getString(R.string.install_unsupported)) }
                    }
                }
            }.show()
    }

    /** Web app: status/navigation bars take the site's <meta name="theme-color">, like an installed PWA. */
    private fun readThemeColor(v: WebView) {
        v.evaluateJavascript("(function(){var m=document.querySelector('meta[name=\"theme-color\"]');return m?m.content:''})()") { r ->
            val c = try { Color.parseColor(r?.trim('"')?.trim() ?: "") } catch (_: Exception) { 0 }
            if (c != 0 && c != appColor) { appColor = c; applyAppColor(c) }
            appTaskDescription(v.title)
        }
    }

    private fun applyAppColor(c: Int) {
        val light = androidx.core.graphics.ColorUtils.calculateLuminance(c) > 0.5
        window.statusBarColor = c; window.navigationBarColor = c
        rootFrame.setBackgroundColor(c); mainCol.setBackgroundColor(c)
        WindowInsetsControllerCompat(window, window.decorView).apply { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
    }

    /** Name and icon of the web app in Recents (its own task, apart from the browser). */
    private fun appTaskDescription(title: String?) {
        val name = intent?.getStringExtra(WebShortcut.EXTRA_NAME) ?: title ?: return
        val host = intent?.data?.host ?: ""
        val icon = WebShortcut.icon(Fav.get(this, host), name, host)
        @Suppress("DEPRECATION")
        setTaskDescription(android.app.ActivityManager.TaskDescription(name, icon, if (appColor != 0) appColor else pal.surface))
    }

    private var notifAsked = false
    /** Android 13+: the media notification needs the permission (playback works either way). Asked once per run. */
    private fun askNotifications() {
        if (notifAsked || Build.VERSION.SDK_INT < 33) return
        notifAsked = true
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permCb = null; permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    private fun installCth(t: Tab) {
        t.cth?.remove(); t.cth = null
        // Isolated tabs always get their own fresh fingerprint (own seed), even if spoofing is off for normal tabs
        if (!(store.cthulhu || t.profile != null) || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val js = Cthulhu.script(this, if (t.seed != 0) t.seed else store.cthulhuSeed, store.desktop, store.cthulhuSafe, store.cthulhuOff) ?: return
        t.cth = WebViewCompat.addDocumentStartJavaScript(t.web, js, setOf("*"))
    }

    /** Asks an IP echo service through the engine, so the answer is the address websites see (the Worker's), not the phone's. */
    private fun fetchExitIp() {
        Executors.newSingleThreadExecutor().execute {
            for (u in listOf("https://api.ipify.org", "https://ifconfig.me/ip", "https://icanhazip.com")) {
                try {
                    val conn = URL(u).openConnection(javaProxy()) as HttpURLConnection
                    if (conn is HttpsURLConnection && caCert != null) conn.sslSocketFactory = trustOurCa()
                    conn.connectTimeout = 10000; conn.readTimeout = 10000
                    val ip = conn.inputStream.bufferedReader().use { it.readText() }.trim()
                    if (Regex("[0-9a-fA-F:.]{3,45}").matches(ip)) {
                        exitIp = ip
                        runOnUiThread { tabs.forEach { installRtc(it) } }
                        return@execute
                    }
                } catch (e: Exception) { /* try the next service */ }
            }
        }
    }

    private fun capture(t: Tab) {
        val w = t.web
        if (w.width <= 0 || w.height <= 0) return
        try {
            val k = 0.33f
            val b = Bitmap.createBitmap((w.width * k).toInt().coerceAtLeast(1), (w.height * k).toInt().coerceAtLeast(1), Bitmap.Config.RGB_565)
            val c = Canvas(b); c.scale(k, k); w.draw(c)
            t.thumb = b
        } catch (e: Exception) { }
    }

    private fun showBars() {
        scrollAccum = 0
        if (webApp) return
        if (barsHidden) {
            barsLockUntil = SystemClock.uptimeMillis() + 600
            topBar.visibility = View.VISIBLE; bottomBar.visibility = View.VISIBLE; barsHidden = false
        }
    }

    private fun hideBars() {
        scrollAccum = 0
        if (!barsHidden && findBar.visibility != View.VISIBLE && !urlBar.hasFocus()) {
            barsLockUntil = SystemClock.uptimeMillis() + 600
            topBar.visibility = View.GONE; bottomBar.visibility = View.GONE; barsHidden = true
        }
    }

    private fun exitFullscreen() {
        customView?.let { fullHolder.removeView(it) }
        customView = null
        fullHolder.visibility = View.GONE; mainCol.visibility = View.VISIBLE
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        customCb?.onCustomViewHidden(); customCb = null
    }

    // ============================== Tab grid (with thumbnails) ==============================
    private fun showTabs() {
        cur?.let { capture(it) }
        val grid = GridLayout(this).apply { columnCount = 2; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        val dlg = MaterialAlertDialogBuilder(this).setTitle("Tab")
            .setView(ScrollView(this).apply { addView(grid) })
            .setPositiveButton(getString(R.string.new_tab_plus)) { _, _ -> newTab(null) }
            .setNeutralButton(getString(R.string.menu_isolated_tab)) { _, _ -> newIsolatedTab() }
            .setNegativeButton(getString(R.string.close), null).create()
        var fill: () -> Unit = {}
        fill = {
            grid.removeAllViews()
            for (t in tabs.toList()) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = GradientDrawable().apply {
                        setColor(if (t === cur) pal.secondaryContainer else pal.surfaceContainerHigh); cornerRadius = dp(20).toFloat()
                        if (t === cur) setStroke(dp(2), pal.primary)
                    }
                }
                val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                if (t.profile != null) head.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_mask); imageTintList = ColorStateList.valueOf(pal.primary)
                    contentDescription = getString(R.string.isolated_label)
                }, LinearLayout.LayoutParams(dp(18), dp(18)))
                head.addView(TextView(this).apply {
                    text = t.title.ifBlank { getString(R.string.new_tab) }; setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END; textSize = 12f
                    setTextColor(if (t === cur) pal.onSecondaryContainer else pal.onSurface); setPadding(dp(4), 0, 0, 0)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                head.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_close); setPadding(dp(6), dp(6), dp(6), dp(6))
                    imageTintList = ColorStateList.valueOf(pal.onSurfaceVariant); background = ripple()
                    contentDescription = getString(R.string.close_tab); setOnClickListener { closeTab(t); fill() }
                }, LinearLayout.LayoutParams(dp(28), dp(28)))
                card.addView(head)
                card.addView(ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(if (t.profile != null) ISO_BG else pal.surfaceContainerHighest)
                    t.thumb?.let { setImageBitmap(it) }
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(12).toFloat()) }
                    }
                    clipToOutline = true
                }, LinearLayout.LayoutParams(-1, dp(150)).apply { topMargin = dp(6) })
                card.setOnClickListener { dlg.dismiss(); select(t) }
                grid.addView(card, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED, 1f), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                    width = 0; setMargins(dp(4), dp(4), dp(4), dp(4))
                })
            }
        }
        fill()
        dlg.show()
    }

    // ============================== Navigation + suggestions ==============================
    private fun setUrlText(s: String) { settingUrl = true; urlBar.setText(s); settingUrl = false; refreshLock() }

    private fun normalize(t: String): String {
        val s = t.trim()
        return when {
            s.startsWith("http://") || s.startsWith("https://") -> s
            isLanInput(s) -> "http://$s"
            s.contains(".") && !s.contains(" ") -> "https://$s"
            else -> Store.SEARCH_ACTIONS[store.searchEngine.coerceIn(0, 2)] + "?q=" + java.net.URLEncoder.encode(s, "UTF-8")
        }
    }

    /** "192.168.1.1", "nas.lan:8080/x", "localhost:3000": typed without a scheme, LAN devices mostly speak plain HTTP. */
    private fun isLanInput(s: String): Boolean {
        if (s.contains(" ")) return false
        val host = android.net.Uri.parse("http://$s").host ?: return false
        // a bare word ("router") stays a search unless it has a port or a path
        return Engine.isLocalHost(host) && (host == "localhost" || host.contains(".") || s.contains(":") || s.contains("/"))
    }

    /** HTTP / SOCKS5 modes have no engine in between: tell WebView itself to skip the proxy for the LAN. */
    private fun addLanBypass(b: ProxyConfig.Builder) {
        b.bypassSimpleHostnames()
        listOf("localhost", "*.localhost", "*.local", "*.lan", "*.home.arpa", "*.internal", "*.home",
            "*.localdomain", "*.intranet", "*.corp", "127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12",
            "192.168.0.0/16", "169.254.0.0/16", "100.64.0.0/10", "[::1]", "fc00::/7", "fe80::/10"
        ).forEach { b.addBypassRule(it) }
    }

    private fun go(input: String) {
        if (!ready || input.isBlank()) return
        hideSuggestions()
        urlBar.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(urlBar.windowToken, 0)
        val u = normalize(input)
        (cur ?: newTab(null, load = false)).web.loadUrl(u)
    }

    private fun updateSuggestions(q: String) {
        val s = q.trim()
        if (s.isEmpty()) { hideSuggestions(); return }
        val low = s.lowercase()
        fun hit(e: Entry) = e.title.lowercase().contains(low) || e.url.lowercase().contains(low)
        val seen = HashSet<String>()
        val items = mutableListOf(Sug(R.drawable.ic_search, s, null, s))
        store.bookmarks().filter(::hit).take(3).forEach { if (seen.add(it.url)) items += Sug(R.drawable.ic_star, it.title, it.url, it.url) }
        store.history().filter(::hit).take(6).forEach { if (seen.add(it.url)) items += Sug(R.drawable.ic_history, it.title, it.url, it.url) }
        suggestTargets = items.map { it.target }
        suggestList.adapter = SugAdapter(items)
        suggestList.visibility = View.VISIBLE
        webArea.visibility = View.GONE
    }

    private inner class SugAdapter(val items: List<Sug>) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(i: Int) = items[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup?): View {
            val it = items[i]
            val ctx = this@MainActivity
            val row = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(10)) }
            row.addView(ImageView(ctx).apply {
                setImageResource(it.icon); imageTintList = ColorStateList.valueOf(pal.onSurfaceVariant)
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, 0, 0) }
            col.addView(TextView(ctx).apply {
                text = it.title; textSize = 16f; setTextColor(pal.onSurface); setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END
            })
            it.sub?.let { sub -> col.addView(TextView(ctx).apply {
                text = sub; textSize = 12f; setTextColor(pal.onSurfaceVariant); setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END
            }) }
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            return row
        }
    }

    private fun hideSuggestions() {
        if (suggestList.visibility == View.VISIBLE) { suggestList.visibility = View.GONE; webArea.visibility = View.VISIBLE }
    }

    // ============================== Bookmarks / history / downloads ==============================
    private fun updateStar() {
        val on = cur?.url?.let { it.isNotBlank() && store.isBookmarked(it) } == true
        starBtn.setImageResource(if (on) R.drawable.ic_star else R.drawable.ic_star_border)
        starBtn.imageTintList = ColorStateList.valueOf(if (on) pal.primary else pal.onSurfaceVariant)
    }

    private fun toggleBookmark() {
        val t = cur ?: return
        if (!t.url.startsWith("http")) return
        val added = store.toggleBookmark(t.title, t.url)
        toast(if (added) getString(R.string.bookmark_added) else getString(R.string.bookmark_removed))
        updateStar()
    }

    private val pageHost = object : PageHost {
        override fun open(url: String) { closePage(); go(url) }
        override fun openInNewTab(url: String) { closePage(); newTab(url) }
        override fun requestClearData(after: () -> Unit) = clearData(after)
        override fun close() = closePage()
        override fun openFile(e: Entry) = openDownload(e)
        override fun shareFile(e: Entry) = shareDownload(e)
        override fun deleteFile(e: Entry) {
            try {
                val u = Uri.parse(e.url)
                if (u.scheme == "file") File(u.path!!).delete() else contentResolver.delete(u, null, null)
            } catch (ex: Exception) { /* already gone or not ours: still drop it from the list */ }
            store.removeDownload(e.url)
        }
        override fun running(): List<Dl> = this@MainActivity.running.toList()
        override fun cancel(d: Dl) { d.cancelled = true; this@MainActivity.running.remove(d) }
        override fun bookmarksChanged() = updateStar()
        override fun toast(m: String) = this@MainActivity.toast(m)
    }

    /** Shows a full-screen page (History / Bookmarks / Downloads) above the browser. */
    private fun showPage(maker: () -> Page) {
        hideSuggestions(); urlBar.clearFocus()
        page?.let { rootFrame.removeView(it.view); it.dispose() }
        pageMaker = maker
        val p = maker()
        page = p
        rootFrame.addView(p.view, FrameLayout.LayoutParams(-1, -1))
    }

    private fun closePage() {
        page?.let { rootFrame.removeView(it.view); it.dispose() }
        page = null; pageMaker = null
        updateStar()
    }

    private fun showBookmarks() = showPage { BookmarksPage(Ui(this, pal), store, pageHost) }
    private fun showHistory() = showPage { HistoryPage(Ui(this, pal), store, pageHost) }
    private fun showDownloads() = showPage { DownloadsPage(Ui(this, pal), store, pageHost) }
    private fun showAdblockDashboard() = showPage {
        val site = cur?.url?.takeIf { it.startsWith("http") }?.let { hostName(it).removePrefix("www.") }
        AdBlockPage(Ui(this, pal), store, pageHost, site, { cur?.web?.reload() }, adblockRoute(), { manual, force -> updateAdblock(manual, force) })
    }

    /** Menu -> Console: log of the current tab + a prompt to run JavaScript in it. */
    private fun showConsole() {
        val tab = cur ?: return
        val name = tab.url.takeIf { it.startsWith("http") }?.let { hostName(it) } ?: getString(R.string.new_tab)
        showPage { ConsolePage(Ui(this, pal), tab.console, name, pageHost) { code -> consoleEval(tab, code) } }
    }

    /** Runs [code] in the page's global scope (like the DevTools console) and writes the result to the tab's console. */
    private fun consoleEval(tab: Tab, code: String) {
        val log = tab.console
        log.remember(code)
        log.add(ConLevel.INPUT, code)
        if (tab !in tabs) { log.add(ConLevel.RESULT_ERR, getString(R.string.console_no_tab)); return }
        val js = ConsoleLog.EVAL_JS.replace("__CODE__", org.json.JSONObject.quote(code))
        tab.web.evaluateJavascript(js) { raw ->
            val out = try { org.json.JSONTokener(raw ?: "null").nextValue() as? String } catch (_: Exception) { null } ?: (raw ?: "null")
            when {
                !out.startsWith("\u0000ERR") -> log.add(ConLevel.RESULT, out)
                // The page's CSP forbids eval(): run the code directly instead. This path is not subject to the page CSP,
                // but only gives the JSON-encoded value of the last expression.
                out.contains("unsafe-eval") || out.contains("Content Security Policy") ->
                    tab.web.evaluateJavascript(code) { r -> log.add(ConLevel.RESULT, r ?: "undefined") }
                else -> log.add(ConLevel.RESULT_ERR, out.removePrefix("\u0000ERR"))
            }
        }
    }

    private fun openDownload(e: Entry) {
        try {
            val uri = Uri.parse(e.url)
            if (uri.scheme == "file") { toast(getString(R.string.saved_at, uri.path)); return }
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri) ?: "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (ex: Exception) { toast(getString(R.string.no_app_open)) }
    }

    private fun shareDownload(e: Entry) {
        try {
            val uri = Uri.parse(e.url)
            if (uri.scheme == "file") { toast(getString(R.string.saved_at, uri.path)); return }
            val send = Intent(Intent.ACTION_SEND).setType(contentResolver.getType(uri) ?: "*/*")
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, getString(R.string.menu_share)))
        } catch (ex: Exception) { toast(getString(R.string.no_app_open)) }
    }

    // ============================== Menu / settings ==============================
    private fun showMenu(@Suppress("UNUSED_PARAMETER") anchor: View) {
        MenuSheet(Ui(this, pal), store, MenuActions(
            newTab = { newTab(null) },
            newIsolatedTab = { newIsolatedTab() },
            bookmarks = { showBookmarks() },
            history = { showHistory() },
            downloads = { showDownloads() },
            share = {
                cur?.url?.takeIf { u -> u.startsWith("http") }?.let { u ->
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, u), getString(R.string.menu_share)))
                }
            },
            install = { installShortcut() },
            find = { findBar.visibility = View.VISIBLE; findInput.requestFocus() },
            home = { go(store.home) },
            settings = { showSettings() },
            setDesktop = { on -> store.desktop = on; tabs.forEach { t -> applyWeb(t.web); installCth(t) }; cur?.web?.reload() },
            setWebRtc = { on ->
                store.webrtcGuard = on; tabs.forEach { t -> installRtc(t) }; cur?.web?.reload()
                toast(getString(if (on) R.string.webrtc_on else R.string.webrtc_off))
            },
            setBgPlay = { on ->
                store.bgPlay = on; BgPlay.enabled = on; tabs.forEach { t -> applyWeb(t.web); installBgPlay(t) }; if (!on) BgPlay.stop(this); cur?.web?.reload()
                toast(getString(if (on) R.string.bgplay_on else R.string.bgplay_off))
            },
            toggleVpn = { toggleVpn() },
            cthulhuToggle = { on ->
                if (on && !Cthulhu.available(this)) toast(getString(R.string.cthulhu_missing))
                else {
                    store.cthulhu = on
                    tabs.forEach { t -> installCth(t) }; cur?.web?.reload()
                    toast(getString(if (on) R.string.cthulhu_on else R.string.cthulhu_off))
                }
            },
            cthulhuConfig = { showCthulhu() },
            clearData = { clearData() },
            trafficLog = { showTrafficLog() },
            crashLogs = { showCrashLogs() },
            console = { showConsole() },
            userScripts = { showUserScripts() },
            connTest = { showConnTest() },
            engineInfo = { showEngineInfo() },
            defaultBrowser = { setDefaultBrowser() },
            adblockToggle = { on ->
                store.adblock = on; cur?.web?.reload()
                if (on && AdBlock.updateDue()) updateAdblock(false)
            },
            adblockUpdate = { updateAdblock(true) },
            adblockDashboard = { showAdblockDashboard() },
            adblockSub = when (AdBlock.state) {
                1 -> getString(R.string.adblock_loading)
                2, 3 -> getString(R.string.adblock_sub, AdBlock.blocked.get(), AdBlock.filters, AdBlock.cosmeticFilters, AdBlock.scriptletFilters)
                4 -> getString(R.string.adblock_failed)
                else -> getString(R.string.adblock_no_lists)
            },
            profiles = { showProfiles() },
            profileName = profileName(store.profileId),
            vpnActive = { Engine.vpnActive() },
        )).show()
    }

    private fun closeFind() {
        if (findBar.visibility == View.VISIBLE) {
            cur?.web?.clearMatches(); findInput.setText(""); findBar.visibility = View.GONE
        }
    }

    private fun clearData(after: (() -> Unit)? = null) {
        MaterialAlertDialogBuilder(this).setTitle(getString(R.string.clear_data_title))
            .setMessage(getString(R.string.clear_data_msg))
            .setPositiveButton(getString(R.string.delete)) { _, _ ->
                tabs.forEach { it.web.clearCache(true); it.web.clearHistory() }
                val prof = store.webProfile?.let { n -> try { ProfileStore.getInstance().getOrCreateProfile(n) } catch (e: Exception) { null } }
                if (store.isMain || prof != null) {
                    (prof?.cookieManager ?: CookieManager.getInstance()).removeAllCookies(null)
                    (prof?.webStorage ?: WebStorage.getInstance()).deleteAllData()
                }
                store.clearHistory(); toast(getString(R.string.cleared)); after?.invoke()
            }.setNegativeButton(getString(R.string.cancel), null).show()
    }

    /** Popup for the bundled CthulhuJs engine: master switch, safe mode, per-module switches, new fingerprint. */
    private fun showCthulhu() {
        if (!Cthulhu.available(this)) { toast(getString(R.string.cthulhu_missing)); return }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        fun note(t: String) = TextView(this).apply {
            text = t; textSize = 12f; setTextColor(pal.onSurfaceVariant); setPadding(0, dp(2), 0, dp(6))
        }.also { box.addView(it) }
        fun label(t: String) = TextView(this).apply {
            text = t; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.primary); setPadding(0, dp(16), 0, dp(4))
        }.also { box.addView(it) }
        fun sw(t: String, on: Boolean) = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = t; isChecked = on; textSize = 15f; setTextColor(pal.onSurface)
        }.also { box.addView(it, LinearLayout.LayoutParams(-1, -2)) }

        val master = sw(getString(R.string.cthulhu_enable), store.cthulhu)
        note(getString(R.string.cthulhu_info))
        val safe = sw(getString(R.string.cthulhu_safe), store.cthulhuSafe)
        note(getString(R.string.cthulhu_safe_info))
        label(getString(R.string.cthulhu_modules))
        val off = store.cthulhuOff
        val mods = Cthulhu.MODULES.filter { !it.experimental }.map { it to sw(it.label, !off.containsAll(it.keys)) }
        label(getString(R.string.cthulhu_experimental))
        val exp = Cthulhu.MODULES.filter { it.experimental }.map { it to sw(it.label, !off.containsAll(it.keys)) }
        val fresh = MaterialButton(this, null, MR.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.cthulhu_new_fp)
        }.also { box.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) }) }
        var reseed = false
        fresh.setOnClickListener { reseed = true; toast(getString(R.string.cthulhu_new_fp_done)) }

        MaterialAlertDialogBuilder(this).setTitle(getString(R.string.menu_cthulhu))
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(getString(R.string.save)) { _, _ ->
                store.cthulhu = master.isChecked
                store.cthulhuSafe = safe.isChecked
                store.cthulhuOff = (mods + exp).filter { !it.second.isChecked }.flatMap { it.first.keys }.toSet()
                if (reseed) store.newCthulhuSeed()
                tabs.forEach { t -> installCth(t) }
                cur?.web?.reload()
                toast(getString(if (store.cthulhu) R.string.cthulhu_on else R.string.cthulhu_off))
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    // ============================== uBlock Origin (AdBlock) ==============================
    /**
     * WebView doesn't tell shouldInterceptRequest what kind of resource it is loading, so guess it the way uBO names
     * the types: Sec-Fetch-Dest when present, else Accept header and file extension. Unknown ones are "other".
     */
    private val reImg = Regex("\\.(png|jpe?g|gif|webp|avif|svg|ico|bmp)$")
    private val reFont = Regex("\\.(woff2?|ttf|otf|eot)$")
    private val reMedia = Regex("\\.(mp4|webm|m4v|mp3|ogg|m3u8|m4s|aac)$")
    private fun requestType(r: WebResourceRequest): String {
        val h = r.requestHeaders
        when (h["Sec-Fetch-Dest"]?.lowercase()) {
            "script", "worker", "sharedworker", "serviceworker" -> return "script"
            "style" -> return "stylesheet"
            "image" -> return "image"
            "font" -> return "font"
            "iframe", "frame" -> return "sub_frame"
            "audio", "video", "track" -> return "media"
            "object", "embed" -> return "object"
        }
        val accept = h["Accept"] ?: ""
        val path = r.url.path?.lowercase() ?: ""
        return when {
            accept.contains("text/html") -> "sub_frame"
            accept.startsWith("text/css") || path.endsWith(".css") -> "stylesheet"
            path.endsWith(".js") || path.endsWith(".mjs") -> "script"
            reImg.containsMatchIn(path) || accept.startsWith("image/") -> "image"
            reFont.containsMatchIn(path) -> "font"
            reMedia.containsMatchIn(path) -> "media"
            else -> "other"
        }
    }

    /** Opens a connection for downloading filter lists through the same proxy/engine the pages use. */
    private fun adblockConn(u: String): HttpURLConnection {
        val conn = URL(u).openConnection(javaProxy()) as HttpURLConnection
        if (conn is HttpsURLConnection && caCert != null) conn.sslSocketFactory = trustOurCa()
        conn.connectTimeout = 15000; conn.readTimeout = 30000
        return conn
    }

    /** Where list downloads go, for the dashboard. They always follow the profile's connection. */
    private fun adblockRoute() = when (store.mode) {
        Store.MODE_DIRECT -> getString(R.string.ubo_route_direct)
        Store.MODE_HTTP, Store.MODE_SOCKS -> getString(R.string.ubo_route_proxy, Store.MODE_NAMES[store.mode], "${store.proxyHost}:${store.proxyPort}")
        else -> getString(R.string.ubo_route_engine, store.workerHost)
    }

    private fun updateAdblock(manual: Boolean, force: Boolean = false) {
        if (SecondWindow.active) { if (manual) toast(getString(R.string.w2_main_only)); return } // one writer for the list files
        // fail closed: never fetch before the proxy or engine is up
        if (!ready) { if (manual) toast(getString(R.string.ubo_not_ready)); return }
        if (manual) toast(getString(R.string.adblock_updating))
        AdBlock.update({ u -> adblockConn(u) }, force) { ok, got, total ->
            if (manual) runOnUiThread {
                toast(if (ok) getString(R.string.ubo_downloaded, got, total, AdBlock.filters) else getString(R.string.adblock_update_failed))
            }
        }
    }

    // ============================== User profiles ==============================
    private fun profileName(id: String) =
        if (id == Store.MAIN) getString(R.string.profile_main) else Store.profiles(this).firstOrNull { it.id == id }?.name ?: getString(R.string.profile_main)

    private var pickerOpen = false
    private val pickerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        pickerOpen = false
        val id = r.data?.getStringExtra(ProfilePickerActivity.EXTRA_ID)
        if (r.resultCode == RESULT_OK && id != null) profileChosen(id) else openLink()
    }

    private fun locked() = !ProfileLock.isOpen(this, store.profileId)

    private fun showProfiles() {
        if (SecondWindow.active) {
            // profiles are managed by the first window
            if (locked()) askUnlock()
            else startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_SHOW_PROFILES, true))
            return
        }
        if (pickerOpen) return
        pickerOpen = true
        pickerLauncher.launch(Intent(this, ProfilePickerActivity::class.java))
    }

    /** Choosing another profile restarts the Activity: tabs, proxy/engine and settings all come back up for it. */
    private fun profileChosen(id: String) {
        if (Store.windowOf(this, id) == 2) { SecondWindow.open(this, id, ProfileLock.hasPassword(this, id)); return }
        if (id != store.profileId) {
            if (Engine.vpnActive()) stopVpn(true) // VPN Mode belongs to the engine of the profile that started it
            Store.setActive(this, id)
            // a link that is still waiting goes along to the new profile
            val link = linkUrl
            setIntent(if (link == null) Intent(this, MainActivity::class.java)
                else Intent(Intent.ACTION_VIEW, Uri.parse(link), this, MainActivity::class.java))
            recreate()
            return
        }
        profileChosenHere()
    }

    /** The second window's own lock screen. */
    private fun askUnlock() {
        if (pickerOpen) return
        pickerOpen = true
        val input = EditText(this).apply {
            hint = getString(R.string.picker_password); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val holder = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }
        val d = MaterialAlertDialogBuilder(this).setTitle(profileName(store.profileId)).setView(holder).setCancelable(false)
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.cancel) { _, _ -> pickerOpen = false; moveTaskToBack(true) }.show()
        d.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (ProfileLock.check(this, store.profileId, input.text.toString())) {
                d.dismiss(); pickerOpen = false
                ProfileLock.opened(store.profileId); profileChosenHere()
            } else {
                val wait = ProfileLock.waitSeconds(this, store.profileId)
                input.text.clear()
                input.error = if (wait > 0) getString(R.string.picker_wait, wait) else getString(R.string.picker_wrong)
            }
        }
    }

    /** The current profile has just been unlocked. */
    private fun profileChosenHere() {
        rootFrame.visibility = View.VISIBLE
        secureWindow()
        if (ready) restoreSession()
        openLink()
    }

    // ---- session: the tabs of a profile come back when it is opened again ----
    private var sessionRestored = false

    private fun restoreSession() {
        if (sessionRestored || locked() || webApp) return // a web app never touches the browser's tabs
        val (urls, at) = store.session
        if (urls.isNotEmpty()) {
            val blank = tabs.singleOrNull()?.takeIf { it.ntp }
            val restored = urls.map { newTab(it.ifEmpty { null }) }
            blank?.let { closeTab(it) }
            select(restored[at.coerceIn(0, restored.lastIndex)])
        }
        sessionRestored = true
    }

    /** Isolated tabs are never saved. Nothing is written before the old session has been restored. */
    private fun saveSession() {
        if (!sessionRestored || (!store.isMain && Store.profiles(this).none { it.id == store.profileId })) return
        val normal = tabs.filter { it.profile == null }
        store.session = normal.map { if (it.url.startsWith("http")) it.url else "" } to normal.indexOf(cur).coerceAtLeast(0)
    }

    /** No screenshots or recents preview of a password protected profile. */
    private fun secureWindow() {
        if (ProfileLock.hasPassword(this, store.profileId)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun onResume() {
        super.onResume()
        BgPlay.onCommand = { c, arg -> runOnUiThread { (bgTab ?: cur)?.web?.evaluateJavascript("window.__mbBgPlayCmd&&__mbBgPlayCmd('$c',$arg)", null) } }
        BgPlay.loadArt = { u -> loadArtwork(u) }
        ProfileLock.back()
        secureWindow()
        rootFrame.visibility = if (locked()) View.INVISIBLE else View.VISIBLE
        val atStartup = !SecondWindow.active && !webApp && !ProfileLock.picked && ProfileLock.showOnStartup(this) && Store.profiles(this).isNotEmpty()
        val asked = intent?.getBooleanExtra(EXTRA_SHOW_PROFILES, false) == true
        intent?.removeExtra(EXTRA_SHOW_PROFILES)
        if (locked() || atStartup || asked) showProfiles() else openLink()
    }

    override fun onStop() {
        saveSession()
        if (!pickerOpen && !isChangingConfigurations) ProfileLock.left()
        super.onStop()
    }

    private fun showSettings() {
        var dlg: androidx.appcompat.app.AlertDialog? = null
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        if (!store.isMain) {
            box.addView(TextView(this).apply {
                text = getString(R.string.profile_settings_note, profileName(store.profileId), store.overrideCount())
                textSize = 12f; setTextColor(pal.onSurfaceVariant); setPadding(0, dp(4), 0, dp(4))
            })
            box.addView(MaterialButton(this, null, MR.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.profile_follow_main)
                setOnClickListener {
                    store.resetToMain(); dlg?.dismiss()
                    applyNightMode(); recolor()
                    tabs.forEach { t -> applyWeb(t.web); installRtc(t); installCth(t) }
                    startEngine(); toast(getString(R.string.profile_follow_done))
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        fun label(t: String) = TextView(this).apply {
            text = t; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.primary); setPadding(0, dp(16), 0, dp(6))
        }.also { box.addView(it) }
        fun field(h: String, v: String): TextInputEditText {
            val til = TextInputLayout(this, null, MR.attr.textInputOutlinedStyle).apply { hint = h }
            val et = TextInputEditText(til.context).apply { setText(v); setSingleLine() }
            til.addView(et)
            box.addView(til, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            return et
        }
        fun segmented(items: List<String>, sel: Int): MaterialButtonToggleGroup {
            val g = MaterialButtonToggleGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
            val ids = items.map { View.generateViewId() }
            items.forEachIndexed { i, t ->
                g.addView(MaterialButton(this, null, MR.attr.materialButtonOutlinedStyle).apply {
                    id = ids[i]; text = t; setSingleLine()
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            g.check(ids[sel.coerceIn(0, items.lastIndex)])
            box.addView(g, LinearLayout.LayoutParams(-1, -2))
            return g
        }
        fun MaterialButtonToggleGroup.index() = (0 until childCount).indexOfFirst { getChildAt(it).id == checkedButtonId }.coerceAtLeast(0)

        label(getString(R.string.label_search_engine))
        val engineSp = segmented(Store.SEARCH_NAMES, store.searchEngine)
        label(getString(R.string.label_appearance))
        val darkSp = segmented(listOf(getString(R.string.theme_system), getString(R.string.theme_light), getString(R.string.theme_dark)), store.darkMode)
        val zoomLabel = label(getString(R.string.font_size, store.textZoom))
        val zoom = Slider(this).apply {
            valueFrom = 80f; valueTo = 150f; stepSize = 5f
            value = (((store.textZoom.coerceIn(80, 150) - 80) / 5) * 5 + 80).toFloat()
            addOnChangeListener { _, v, _ -> zoomLabel.text = getString(R.string.font_size, v.toInt()) }
        }.also { box.addView(it) }
        label(getString(R.string.home))
        val home = field(getString(R.string.home), store.home)
        label(getString(R.string.label_connection))
        var selMode = store.mode.coerceIn(0, 4)
        val modeBtn = MaterialButton(this, null, MR.attr.materialButtonOutlinedStyle).apply { text = Store.MODE_NAMES[selMode] }
        box.addView(modeBtn, LinearLayout.LayoutParams(-1, -2))
        val modeInfo = TextView(this).apply { textSize = 12f; setTextColor(pal.onSurfaceVariant); setPadding(0, dp(6), 0, dp(6)) }
            .also { box.addView(it) }
        fun View.til(): View = generateSequence(this) { it.parent as? View }.first { it is TextInputLayout }
        val worker = field("Worker hostname", store.workerHost)
        val ip = field(getString(R.string.field_forced_ip), store.forcedIp)
        val secret = field(getString(R.string.field_secret), store.workerSecret)
        val h3Sw = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.field_http3); isChecked = store.http3; textSize = 15f; setTextColor(pal.onSurface)
        }.also { box.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        val pxHost = field(getString(R.string.field_proxy_host), store.proxyHost)
        val pxPort = field(getString(R.string.field_proxy_port), if (store.proxyPort > 0) store.proxyPort.toString() else "")
            .apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        val pxUser = field(getString(R.string.field_proxy_user), store.proxyUser)
        val pxPass = field(getString(R.string.field_proxy_pass), store.proxyPass)
            .apply { inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val vpnLabel = label(getString(R.string.label_vpn))
        val vpnInfo = TextView(this).apply { textSize = 12f; setTextColor(pal.onSurfaceVariant); setPadding(0, dp(6), 0, dp(6)); setText(R.string.vpn_info) }.also { box.addView(it) }
        fun showModeInfo() {
            modeBtn.text = Store.MODE_NAMES[selMode]
            modeInfo.setText(when (selMode) {
                0 -> R.string.mode_compat_info; 1 -> R.string.mode_blind_info
                Store.MODE_DIRECT -> R.string.mode_direct_info; Store.MODE_HTTP -> R.string.mode_http_info; else -> R.string.mode_socks_info
            })
            val eng = selMode <= 1; val prox = selMode == Store.MODE_HTTP || selMode == Store.MODE_SOCKS
            listOf(worker, ip, secret).forEach { it.til().visibility = if (eng) View.VISIBLE else View.GONE }
            listOf(pxHost, pxPort).forEach { it.til().visibility = if (prox) View.VISIBLE else View.GONE }
            listOf(pxUser, pxPass).forEach { it.til().visibility = if (selMode == Store.MODE_HTTP) View.VISIBLE else View.GONE }
            h3Sw.visibility = if (selMode == 0) View.VISIBLE else View.GONE
            vpnLabel.visibility = if (eng) View.VISIBLE else View.GONE; vpnInfo.visibility = vpnLabel.visibility
        }
        showModeInfo()
        // User profile: inherit the whole connection from the main profile (fields shown read-only) or keep its own
        val mainSt = if (store.isMain) store else Store(this, Store.MAIN)
        val connFields = listOf(worker, ip, secret, pxHost, pxPort, pxUser, pxPass)
        var inherit = !store.isMain && !store.ownConnection
        var ownSnap: Pair<List<String>, Int>? = null
        var ownH3 = h3Sw.isChecked
        fun lockConn() { connFields.forEach { it.isEnabled = !inherit }; modeBtn.isEnabled = !inherit; h3Sw.isEnabled = !inherit }
        fun fillConn(src: Store) {
            selMode = src.mode.coerceIn(0, 4)
            h3Sw.isChecked = src.http3
            listOf(src.workerHost, src.forcedIp, src.workerSecret, src.proxyHost, if (src.proxyPort > 0) src.proxyPort.toString() else "", src.proxyUser, src.proxyPass)
                .forEachIndexed { i, t -> connFields[i].setText(t) }
            showModeInfo()
        }
        if (!store.isMain) {
            val sw = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
                text = getString(R.string.profile_conn_inherit); isChecked = inherit; textSize = 15f; setTextColor(pal.onSurface)
                setOnCheckedChangeListener { _, c ->
                    if (c) { ownSnap = connFields.map { it.text.toString() } to selMode; ownH3 = h3Sw.isChecked; fillConn(mainSt) }
                    else ownSnap?.let { (t, m) -> t.forEachIndexed { i, x -> connFields[i].setText(x) }; selMode = m; h3Sw.isChecked = ownH3; showModeInfo() }
                    inherit = c; lockConn()
                }
            }
            box.addView(sw, box.indexOfChild(modeBtn), LinearLayout.LayoutParams(-1, -2))
            lockConn()
        }
        modeBtn.setOnClickListener {
            val m = androidx.appcompat.widget.PopupMenu(this, modeBtn)
            Store.MODE_NAMES.forEachIndexed { i, n -> m.menu.add(0, i, i, n) }
            m.setOnMenuItemClickListener { selMode = it.itemId; showModeInfo(); true }
            m.show()
        }

        dlg = MaterialAlertDialogBuilder(this)
            .setTitle(if (store.isMain) getString(R.string.settings) else getString(R.string.settings) + " · " + profileName(store.profileId))
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(getString(R.string.save)) { _, _ ->
                val port = pxPort.text.toString().trim().toIntOrNull() ?: 0
                fun connSig() = listOf(store.workerHost, store.forcedIp, store.mode, store.proxyHost, store.proxyPort, store.proxyUser, store.proxyPass, store.workerSecret, store.http3)
                val before = connSig()
                // Only settings that actually changed are written: in a user profile an untouched setting keeps following the main profile
                if (!store.isMain && inherit) store.useOwnConnection(false)
                else {
                    if (!store.isMain) store.useOwnConnection(true) // own connection: starts as a copy, then takes the fields below
                    store.proxyHost = pxHost.text.toString().trim(); store.proxyPort = port
                    store.proxyUser = pxUser.text.toString(); store.proxyPass = pxPass.text.toString()
                    store.workerHost = worker.text.toString().trim()
                    store.forcedIp = ip.text.toString().trim()
                    store.mode = selMode
                    store.workerSecret = secret.text.toString().trim()
                    store.http3 = h3Sw.isChecked
                }
                val changed = connSig() != before
                val newHome = normalize(home.text.toString().ifBlank { Store.HOME_DEFAULT })
                if (newHome != store.home) store.home = newHome
                if (engineSp.index() != store.searchEngine) store.searchEngine = engineSp.index()
                if (zoom.value.toInt() != store.textZoom) store.textZoom = zoom.value.toInt()
                val dark = darkSp.index()
                val darkChanged = dark != store.darkMode
                if (darkChanged) store.darkMode = dark
                if (darkChanged) applyNightMode()
                recolor()
                if (changed) startEngine()  // also ends VPN Mode: the SOCKS5 inbound belongs to the engine
            }.setNegativeButton(getString(R.string.cancel), null).show()
    }

    /** Monospace, selectable, scrolled-to-bottom text view for logs and reports. */
    private fun monoScroll(text: String): ScrollView {
        val tv = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 11f; setTextIsSelectable(true)
            setPadding(dp(16), dp(8), dp(16), dp(8)); this.text = text
        }
        return ScrollView(this).apply { addView(tv); post { fullScroll(View.FOCUS_DOWN) } }
    }

    /** What the engine did for each connection (host, result, bytes, timings). Kept in memory only. */
    private fun showTrafficLog() {
        if (store.mode >= Store.MODE_DIRECT) { toast(getString(R.string.engine_modes_only)); return }
        MaterialAlertDialogBuilder(this).setTitle(getString(R.string.log_title))
            .setView(monoScroll(Engine.logs().ifBlank { getString(R.string.log_empty) }))
            .setPositiveButton(getString(R.string.refresh)) { _, _ -> showTrafficLog() }
            .setNeutralButton(getString(R.string.clear_all)) { _, _ -> Engine.clearLogs(); toast(getString(R.string.log_cleared)) }
            .setNegativeButton(getString(R.string.close), null).show()
    }

    /** Walks ECH -> Worker -> /_health -> tunnel -> TLS step by step; the first ✗ is where it breaks. */
    private fun showConnTest() {
        if (store.mode >= Store.MODE_DIRECT) { toast(getString(R.string.engine_modes_only)); return }
        toast(getString(R.string.conn_test_running))
        Executors.newSingleThreadExecutor().execute {
            val report = try { Engine.diagnose() } catch (e: Exception) { e.message ?: getString(R.string.err_generic) }
            runOnUiThread {
                MaterialAlertDialogBuilder(this).setTitle(getString(R.string.conn_test_title))
                    .setView(monoScroll(report)).setPositiveButton("OK", null).show()
            }
        }
    }

    private fun showEngineInfo() {
        val pkg = WebViewCompat.getCurrentWebViewPackage(this)
        val cr = Regex("Chrome/([\\d.]+)").find(WebSettings.getDefaultUserAgent(this))?.groupValues?.get(1)
        val msg = "Engine: " + (if (cr != null) "Chromium $cr" else getString(R.string.engine_unknown)) +
            "\nWebView provider: ${pkg?.packageName} ${pkg?.versionName}" +
            (if (store.mode >= Store.MODE_DIRECT)
                "\nMode: ${Store.MODE_NAMES[store.mode.coerceIn(0, 4)]}\n" + (if (store.mode == Store.MODE_DIRECT) "No proxy (direct connection)" else "Proxy: ${store.proxyHost}:${store.proxyPort}") + "\n\n"
            else "\nMode: ${Store.MODE_NAMES[store.mode.coerceIn(0, 1)]}\nProxy: $proxyHost:$proxyPort (Magic engine)\nWorker: ${store.workerHost} → ${store.outboundHost} (ECH)\n\n") +
            getString(R.string.engine_info_hint)
        MaterialAlertDialogBuilder(this).setTitle("Magic Browser").setMessage(msg).setPositiveButton("OK", null).show()
    }

    // ============================== Permissions (camera/mic/location) ==============================
    private fun askPermission(msg: String, perms: List<String>, anyOf: Boolean, cb: (Boolean) -> Unit) {
        fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        MaterialAlertDialogBuilder(this).setMessage(msg).setCancelable(false)
            .setPositiveButton(getString(R.string.allow)) { _, _ ->
                val missing = perms.filter { !granted(it) }
                if (missing.isEmpty() || (anyOf && perms.any { granted(it) })) cb(true)
                else {
                    permCb = { r -> cb(if (anyOf) r.values.any { it } else r.values.all { it }) }
                    permLauncher.launch(missing.toTypedArray())
                }
            }
            .setNegativeButton(getString(R.string.deny)) { _, _ -> cb(false) }.show()
    }

    // ============================== VPN Mode (Magic V2Ray) ==============================
    /** Menu -> VPN Mode: opens the SOCKS5 inbound (Blind mode) and asks Magic V2Ray to route the whole device through it. */
    private fun toggleVpn() {
        if (SecondWindow.active) { toast(getString(R.string.w2_no_vpn)); return }
        if (Engine.vpnActive()) { stopVpn(true); toast(getString(R.string.vpn_off)); return }
        if (store.mode != 1) { toast(getString(R.string.vpn_needs_blind)); return }  // Compat, Direct, HTTP and SOCKS5 can't
        if (!ready) { toast(getString(R.string.vpn_engine_not_ready)); return }
        if (!MagicV2Ray.installed(this)) { toast(getString(R.string.vpn_needs_mv2r)); return }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permCb = null; permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) // only for the notification; VPN Mode goes on either way
        }
        Executors.newSingleThreadExecutor().execute {
            try {
                val uri = Engine.startVPN()
                runOnUiThread {
                    startForegroundService(Intent(this, VpnModeService::class.java))
                    if (!MagicV2Ray.connect(this, uri, getString(R.string.app_name), MagicV2Ray.VPN_OVERRIDES)) {
                        stopVpn(false); toast(getString(R.string.vpn_needs_mv2r)); return@runOnUiThread
                    }
                    toast(getString(R.string.vpn_confirm))
                }
            } catch (e: Exception) { runOnUiThread { toast(e.message ?: getString(R.string.err_generic)) } }
        }
    }

    /** Ends VPN Mode on our side; [disconnect] also ends the Magic V2Ray session (not needed when it ended it itself). */
    private fun stopVpn(disconnect: Boolean) {
        try { Engine.stopVPN() } catch (_: Throwable) {}
        stopService(Intent(this, VpnModeService::class.java))
        if (disconnect) MagicV2Ray.disconnect(this)
    }

    // ============================== Engine ==============================
    /** Proxy object for our own HTTP requests (downloads, exit-IP lookup), matching the selected mode. */
    private fun javaProxy(): Proxy = when (store.mode) {
        Store.MODE_DIRECT -> Proxy.NO_PROXY
        Store.MODE_SOCKS -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyHost, proxyPort))
        else -> Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort))
    }

    /** Direct / HTTP / SOCKS5: no Worker and no local engine, the WebView talks to the network or to your proxy itself. */
    private fun startNoEngine() {
        try { Engine.stop() } catch (_: Throwable) {}
        caCert = null
        val m = store.mode
        val host = store.proxyHost.trim(); val port = store.proxyPort
        if (m != Store.MODE_DIRECT && (host.isEmpty() || port !in 1..65535)) { setStatus(2); showError(getString(R.string.err_proxy_cfg)); return }
        if (m != Store.MODE_DIRECT) { proxyHost = host; proxyPort = port }
        if (m == Store.MODE_HTTP && store.proxyUser.isNotEmpty()) {
            val u = store.proxyUser; val pw = store.proxyPass
            java.net.Authenticator.setDefault(object : java.net.Authenticator() {
                override fun getPasswordAuthentication() =
                    if (requestorType == RequestorType.PROXY) java.net.PasswordAuthentication(u, pw.toCharArray()) else null
            })
        } else java.net.Authenticator.setDefault(null)
        val finish = {
            setStatus(4); ready = true
            fetchExitIp()
            onProxyReady()
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (m == Store.MODE_DIRECT) { finish(); return }
            setStatus(2); showError(getString(R.string.err_proxy_override)); return
        }
        val b = ProxyConfig.Builder()
        when (m) {
            Store.MODE_DIRECT -> b.addDirect()
            Store.MODE_HTTP -> b.addProxyRule("http://$host:$port")
            else -> b.addProxyRule("socks5://$host:$port") // no DIRECT fallback: fail-closed
        }
        if (m != Store.MODE_DIRECT) addLanBypass(b)
        ProxyController.getInstance().setProxyOverride(b.build(), androidx.core.content.ContextCompat.getMainExecutor(this)) { finish() }
    }

    /** Called once the proxy override is in place (fail-closed): only now may a tab touch the network. */
    private fun onProxyReady() {
        if (store.adblock && AdBlock.updateDue()) updateAdblock(false)
        restoreSession()
        when {
            tabs.isEmpty() -> newTab(null)
            cur?.ntp != true -> cur?.web?.reload()
        }
        openLink()
    }

    private fun startEngine(reuse: Boolean = false) {
        if (!reuse && Engine.vpnActive()) stopVpn(true) // restarting the engine closes the SOCKS5 inbound
        ready = false
        setStatus(0)
        if (store.mode >= Store.MODE_DIRECT) { startNoEngine(); return }
        val worker = store.workerHost; val ip = store.outboundHost
        val mode = store.mode; val secret = store.workerSecret
        Executors.newSingleThreadExecutor().execute {
            try {
                // VPN Mode keeps the engine running while the Activity is gone: attach to it instead of restarting it
                val existing = if (reuse) Engine.proxyPort().toInt() else 0
                Engine.setHTTP3(store.http3)
                val port = if (existing != 0) existing else Engine.start((if (SecondWindow.active) java.io.File(filesDir, SecondWindow.SUFFIX).apply { mkdirs() } else filesDir).absolutePath, worker, ip, 0, mode.toLong(), secret).toInt()
                // Blind mode: normal sites are validated by the WebView itself; the local CA only covers Cloudflare-hosted sites
                caCert = parseCa(Engine.caCertPEM()) // Blind mode also needs it for Cloudflare-hosted sites (served directly)
                proxyPort = port
                proxyHost = Engine.proxyHost()
                val err = Engine.probe()
                runOnUiThread {
                    if (err.isNotEmpty()) { setStatus(2); showError(err); return@runOnUiThread }
                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                        setStatus(2); showError(getString(R.string.err_proxy_override)); return@runOnUiThread
                    }
                    val cfg = ProxyConfig.Builder().addProxyRule("$proxyHost:$port").build() // no DIRECT rule: fail-closed
                    ProxyController.getInstance().setProxyOverride(cfg, androidx.core.content.ContextCompat.getMainExecutor(this)) {
                        setStatus(1); ready = true
                        fetchExitIp()
                        onProxyReady()
                    }
                }
            } catch (e: Exception) { runOnUiThread { setStatus(2); showError(e.message ?: getString(R.string.err_generic)) } }
        }
    }

    private fun showError(m: String) {
        connect.failed(m) // over the web area, with Retry and the connection settings (fail-closed: no page loads)
    }

    /** One line for the connecting screen: what the browser connects through. */
    private fun connectHow(): String = when (store.mode) {
        Store.MODE_DIRECT -> getString(R.string.connect_via_direct)
        Store.MODE_HTTP, Store.MODE_SOCKS -> getString(R.string.connect_via_proxy, store.proxyHost.trim() + ":" + store.proxyPort)
        else -> getString(R.string.connect_via_worker, store.workerHost)
    }

    // ============================== Trust local CA ==============================
    private fun parseCa(pem: String): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(pem.toByteArray())) as X509Certificate

    private fun x509(c: SslCertificate): X509Certificate? = try {
        if (Build.VERSION.SDK_INT >= 29) c.x509Certificate
        else SslCertificate.saveState(c).getByteArray("x509-certificate")?.let {
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(it)) as X509Certificate
        }
    } catch (e: Exception) { null }

    private fun signedByOurCa(c: SslCertificate): Boolean = try {
        val leaf = x509(c)!!
        leaf.checkValidity()
        leaf.verify(caCert!!.publicKey)
        true
    } catch (e: Exception) { false }

    // ============================== File download (goes through the engine, does not bypass the proxy) ==============================
    private fun download(u: String, ua: String?, cd: String?, mime: String?, tab: Tab? = null) {
        if (!u.startsWith("http")) { toast(getString(R.string.dl_unsupported)); return }
        val name = URLUtil.guessFileName(u, cd, mime)
        val d = Dl(name); running.add(d)
        toast(getString(R.string.dl_started, name))
        Executors.newSingleThreadExecutor().execute {
            try {
                val conn = URL(u).openConnection(javaProxy()) as HttpURLConnection
                if (conn is HttpsURLConnection && caCert != null) conn.sslSocketFactory = trustOurCa()
                ua?.let { conn.setRequestProperty("User-Agent", it) }
                (tab?.cookies ?: CookieManager.getInstance()).getCookie(u)?.let { conn.setRequestProperty("Cookie", it) }
                conn.connectTimeout = 20000
                if (conn.responseCode !in 200..299) throw Exception("HTTP ${conn.responseCode}")
                d.total = conn.contentLengthLong
                val out: java.io.OutputStream; val saved: String
                if (Build.VERSION.SDK_INT >= 29) {
                    val v = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime ?: "application/octet-stream")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
                    out = contentResolver.openOutputStream(uri)!!; saved = uri.toString()
                } else {
                    val f = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), name)
                    out = f.outputStream(); saved = Uri.fromFile(f).toString()
                }
                val buf = ByteArray(32 * 1024)
                conn.inputStream.use { ins -> out.use { o ->
                    while (true) {
                        if (d.cancelled) throw java.io.IOException("cancelled")
                        val n = ins.read(buf); if (n < 0) break; o.write(buf, 0, n); d.done += n
                    }
                } }
                d.state = 1
                store.addDownload(name, saved, d.done, hostName(u))
                runOnUiThread { running.remove(d); toast(getString(R.string.dl_done, name)) }
            } catch (e: Exception) {
                d.state = 2
                if (!d.cancelled) runOnUiThread { toast(getString(R.string.dl_failed, e.message)) }
            }
        }
    }

    /**
     * Accepts the system's CAs and our local one. Both are needed: Compat mode (and Cloudflare sites in Blind mode)
     * present certificates of the local CA, other sites in Blind mode present their real certificate end to end.
     */
    private fun trustOurCa(): javax.net.ssl.SSLSocketFactory {
        fun managerFor(ks: KeyStore?) = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(ks) }.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
        val system = managerFor(null)
        val ours = managerFor(KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("vnpt", caCert) })
        val both = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                try { system.checkServerTrusted(chain, authType) }
                catch (e: java.security.cert.CertificateException) { ours.checkServerTrusted(chain, authType) }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + ours.acceptedIssuers
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf<javax.net.ssl.TrustManager>(both), null) }.socketFactory
    }

    // ============================== Lifecycle ==============================
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (SecondWindow.active) { SecondWindow.accept(intent); return }
        if (intent.getBooleanExtra(EXTRA_SHOW_PROFILES, false)) { setIntent(intent); return }
        if (intent.action == ACTION_STOP_VPN) { stopVpn(true); return }
        if (webApp) return // the shortcut was tapped again: just come back to where the app was
        takeLink(intent) // opened by onResume, after the profile lock has been checked
    }

    private fun handleBack(cb: OnBackPressedCallback) {
        val w = cur?.web
        when {
            page != null -> { if (page?.onBack() != true) closePage() }
            customView != null -> exitFullscreen()
            suggestList.visibility == View.VISIBLE -> { hideSuggestions(); urlBar.clearFocus() }
            findBar.visibility == View.VISIBLE -> closeFind()
            w != null && w.canGoBack() -> w.goBack()
            tabs.size > 1 -> cur?.let { closeTab(it) }
            else -> { cb.isEnabled = false; onBackPressedDispatcher.onBackPressed(); cb.isEnabled = true }
        }
    }

    override fun onDestroy() {
        live = false; instances.remove(this)
        if (!alive) { BgPlay.onCommand = null; BgPlay.loadArt = null; BgPlay.stop(this); AdBlock.onContentScript = null }
        tabs.forEach { it.web.destroy() }
        tabs.mapNotNull { it.profile }.toSet().forEach { n -> try { ProfileStore.getInstance().deleteProfile(n) } catch (e: Exception) { } } // anything left is swept at next start
        tabs.clear()
        if (!Engine.vpnActive() && !alive) Engine.stop() // other windows still use it; VPN Mode: the engine must outlive the Activity (VpnModeService keeps the process)
        super.onDestroy()
    }
}
