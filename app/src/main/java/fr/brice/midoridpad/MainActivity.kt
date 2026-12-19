package fr.brice.midoridpad

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.ScreenLength
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import java.lang.ref.WeakReference
import java.net.URLEncoder

class MainActivity : Activity() {

    companion object {
        // Un seul GeckoRuntime par processus : le recréer (activité recréée,
        // lien externe ouvert app déjà lancée) lève IllegalStateException.
        @Volatile private var cachedRuntime: GeckoRuntime? = null
        // Référence faible : le délégué de l'extension vit dans le runtime,
        // il ne doit pas retenir une activité détruite.
        @Volatile private var current: WeakReference<MainActivity>? = null
        private val TITLE_REGEX = Regex("[\\r\\n|]+")
    }

    private lateinit var geckoView: GeckoView
    // Onglets : une session Gecko par onglet, plafond 9 (touches 1..9).
    // Seul l'onglet actif est actif ; les autres sont en veille
    // (setActive(false), priorité basse, médias suspendus).
    private class Tab {
        lateinit var session: GeckoSession
        var title = ""
        var url = ""
        var canGoBack = false
        var canGoForward = false
        var blocked = 0
        var errorShown = false
        var dead = false
        var port: WebExtension.Port? = null
        var pendingInternal = false
        var lastLoadUrl = ""
        var lastLoadTime = 0L
    }
    private val tabs = mutableListOf<Tab>()
    private var activeIndex = 0
    private val activeTab: Tab get() = tabs[activeIndex]
    private val session: GeckoSession get() = activeTab.session
    private lateinit var tabsLabel: TextView
    private lateinit var runtime: GeckoRuntime
    private lateinit var progress: ProgressBar
    private val prefs by lazy { getSharedPreferences("midori_dpad", Context.MODE_PRIVATE) }
    private var blockedCount = 0
    private var currentTitle = ""
    private var currentUrl = ""
    private var canGoBack = false
    private var canGoForward = false
    private var dpadExtension: WebExtension? = null
    // Diagnostic navigation D-pad, visible via Menu > Diagnostic navigation
    private var diagExtState = "extension non installée"
    private var diagPortState = "port non connecté"
    private var diagLinks = -1
    private var diagCookies = -1
    private var diagKind = ""
    private var diagEditable = false
    private var diagSelected = ""
    private var diagLastKey = "aucune"
    private var diagFirstArrowDone = false
    private var sessionDead = false
    private var wasStopped = false
    private var needsSurfaceRestore = false
    private var errorPageShown = false
    private var testRunning = false
    private var lastUrlWritten = ""
    // Autorise le prochain chargement data: interne (accueil / page d'erreur)
    private var pendingInternalLoad = false

    private val adblockOn get() = prefs.getBoolean("adblock", true)
    private val desktopOn get() = prefs.getBoolean("desktop", false)
    // Cookies tiers acceptés par défaut : reCAPTCHA et les bandeaux de
    // consentement en ont besoin, sinon Google multiplie les défis
    // images. Le bloqueur anti-traçage strict reste actif ; réglable
    // dans le menu (effet complet au redémarrage de l'app).
    private val thirdPartyCookiesOn get() = prefs.getBoolean("cookies3p", true)
    private var textZoom
        get() = prefs.getInt("zoom", 100).coerceIn(50, 250)
        set(v) { prefs.edit().putInt("zoom", v).apply() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = WeakReference(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 20, 24))
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(4)))

        setupGecko()
        root.addView(geckoView, LinearLayout.LayoutParams(-1, 0, 1f))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(30, 38, 44))
        }
        bottom.addView(softLabel("Menu") { showMenu() }, LinearLayout.LayoutParams(0, -2, 1f))
        tabsLabel = softLabel("Onglets") { showTabs() }
        bottom.addView(tabsLabel, LinearLayout.LayoutParams(0, -2, 1f))
        bottom.addView(softLabel("Retour") { handleBack() }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(bottom, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        updateTabsLabel()

        // Activité exportée : un intent explicite d'une autre app peut
        // porter n'importe quel schéma (file:, javascript:, data:…),
        // malgré le filtre http/https du manifeste. On valide ici.
        val startUrl = intent?.dataString
        val lastUrl = prefs.getString("lastUrl", "") ?: ""
        lastUrlWritten = lastUrl
        when {
            startUrl != null && isWebUrl(startUrl) -> loadUrl(startUrl)
            startUrl != null -> { toast("Lien bloqué : schéma non autorisé"); showHome() }
            savedInstanceState != null && isWebUrl(lastUrl) -> loadUrl(lastUrl)
            else -> showHome()
        }
        geckoView.requestFocus()
    }

    private fun softLabel(text: String, action: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(Color.rgb(122, 199, 79)); textSize = 15f
        gravity = Gravity.CENTER
        setPadding(0, dp(8), 0, dp(8))
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // Seules les URL http/https avec un hôte sont chargeables par l'app.
    private fun isWebUrl(url: String): Boolean {
        if (url.length > 8192) return false
        val uri = try { Uri.parse(url) } catch (_: Exception) { return false }
        val scheme = uri.scheme?.lowercase()
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty()
    }

    // URL stockée (historique/favoris/dernière page) : sans identifiants
    // user:pass@, longueur bornée. Null si non stockable.
    private fun storageUrl(url: String): String? {
        if (!isWebUrl(url) || url.length > 4096) return null
        val uri = Uri.parse(url)
        if (uri.userInfo.isNullOrEmpty()) return url
        val host = uri.host ?: return null
        val authority = (if (host.contains(':')) "[$host]" else host) +
            if (uri.port >= 0) ":${uri.port}" else ""
        return uri.buildUpon().encodedAuthority(authority).build().toString()
    }

    // Titre de page : jamais de saut de ligne ni de '|' (format de stockage
    // historique/favoris), longueur bornée (titre géant = prefs géantes).
    private fun sanitizeTitle(title: String): String =
        title.replace(TITLE_REGEX, " ").trim().take(80)

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = intent?.dataString ?: return
        if (isWebUrl(url)) loadUrl(url)
        else toast("Lien bloqué : schéma non autorisé")
    }

    // ---------- GeckoView, réglé léger pour 1 Go de RAM ----------
    private fun setupGecko() {
        val cb = ContentBlocking.Settings.Builder()
            .antiTracking(
                if (adblockOn) ContentBlocking.AntiTracking.STRICT
                else ContentBlocking.AntiTracking.NONE
            )
            .cookieBehavior(
                if (thirdPartyCookiesOn) ContentBlocking.CookieBehavior.ACCEPT_ALL
                else ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS
            )
            .build()
        val settings = GeckoRuntimeSettings.Builder()
            .configFilePath(writeGeckoConfig())
            .contentBlocking(cb)
            .extensionsProcessEnabled(false)
            .fontSizeFactor(textZoom / 100f)
            .automaticFontSizeAdjustment(true)
            .webFontsEnabled(false)
            .doubleTapZoomingEnabled(false)
            .inputAutoZoomEnabled(false)
            .glMsaaLevel(0)
            .loginAutofillEnabled(false)
            .translationsOfferPopup(false)
            .globalPrivacyControlEnabled(true)
            .consoleOutput(false)
            .debugLogging(false)
            .remoteDebuggingEnabled(false)
            .aboutConfigEnabled(false)
            .useMaxScreenDepth(false)
            .build()
        runtime = cachedRuntime ?: GeckoRuntime.create(this, settings).also {
            cachedRuntime = it
            try { it.webExtensionController.disableExtensionProcessSpawning() } catch (_: Exception) {}
        }
        try { runtime.settings.setFontSizeFactor(textZoom / 100f) } catch (_: Exception) {}

        geckoView = GeckoView(this)
        val first = Tab()
        tabs.add(first)
        first.session = createSession(first)
        geckoView.setSession(first.session)
        first.session.setActive(true)
        try { first.session.setPriorityHint(GeckoSession.PRIORITY_HIGH) } catch (_: Exception) {}
        installDpadExtension()
    }

    // Préférences Gecko bornées pour 1 Go de RAM / Qualcomm 215.
    // Écrites dans filesDir et lues par GeckoView via configFilePath.
    private fun writeGeckoConfig(): String? {
        return try {
            val f = java.io.File(filesDir, "geckoview-config.yaml")
            val content =
                "prefs:\n" +
                // Un seul processus de contenu, pas d'isolation par site (Fission)
                "  dom.ipc.processCount: 1\n" +
                "  fission.autostart: false\n" +
                // Caches bornés : 16 Mo mémoire, 50 Mo disque
                "  browser.cache.memory.capacity: 16384\n" +
                "  browser.cache.disk.capacity: 51200\n" +
                "  browser.cache.disk.smart_size.enabled: false\n" +
                "  media.cache_size: 16384\n" +
                "  image.mem.max_decoded_image_kb: 8192\n" +
                // Pas de préchargement ni de préconnexion
                "  network.prefetch-next: false\n" +
                "  network.predictor.enabled: false\n" +
                "  network.dns.disablePrefetch: true\n" +
                "  network.http.speculative-parallel-limit: 0\n" +
                "  network.http.max-connections: 24\n" +
                "  network.http.max-persistent-connections-per-server: 4\n" +
                // Médias différés, animations réduites
                "  media.autoplay.default: 1\n" +
                "  media.block-autoplay-until-in-foreground: true\n" +
                "  image.animation_mode: once\n" +
                "  ui.prefersReducedMotion: 1\n" +
                // WebGPU coupé (WebGL conservé pour les cartes), télémétrie coupée
                "  dom.webgpu.enabled: false\n" +
                "  toolkit.telemetry.enabled: false\n" +
                "  datareporting.policy.dataSubmissionEnabled: false\n" +
                "  browser.sessionstore.resume_from_crash: false\n" +
                "  browser.tabs.animate: false\n" +
                // WebRTC coupé (pas de fuite d'IP locale, aucun appel possible
                // sans permission caméra/micro), géoloc/notifications coupées
                "  media.peerconnection.enabled: false\n" +
                "  geo.enabled: false\n" +
                "  dom.webnotifications.enabled: false\n"
            // Pas de réécriture flash à chaque démarrage si rien ne change.
            val existing = try { f.readText() } catch (_: Exception) { null }
            if (existing != content) f.writeText(content)
            f.absolutePath
        } catch (_: Exception) { null }
    }

    private fun ramUsedMb(): Long {
        val info = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(info)
        return info.totalPss / 1024L
    }

    // UA explicites : Google sert sa version bureau à l'UA Firefox mobile,
    // l'UA Chrome mobile obtient la vraie mise en page mobile.
    private fun mobileUserAgent() =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private fun desktopUserAgent() =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private fun createSession(tab: Tab): GeckoSession {
        val settings = GeckoSessionSettings.Builder()
            .useTrackingProtection(adblockOn)
            .displayMode(GeckoSessionSettings.DISPLAY_MODE_BROWSER)
            .userAgentMode(
                if (desktopOn) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            )
            .viewportMode(
                if (desktopOn) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            )
            .userAgentOverride(if (desktopOn) desktopUserAgent() else mobileUserAgent())
            .suspendMediaWhenInactive(true)
            .build()
        val s = GeckoSession(settings)
        attachDelegates(s, tab)
        s.open(runtime)
        tab.dead = false
        if (tabs.isNotEmpty() && tab === activeTab) sessionDead = false
        return s
    }

    private fun syncFromTab(tab: Tab) {
        if (tabs.isEmpty() || tab !== activeTab) return
        currentTitle = tab.title; currentUrl = tab.url
        canGoBack = tab.canGoBack; canGoForward = tab.canGoForward
        blockedCount = tab.blocked; errorPageShown = tab.errorShown
        sessionDead = tab.dead; pendingInternalLoad = tab.pendingInternal
        lastLoadUrl = tab.lastLoadUrl; lastLoadTime = tab.lastLoadTime
    }
    private fun syncToTab(tab: Tab) {
        tab.title = currentTitle; tab.url = currentUrl
        tab.canGoBack = canGoBack; tab.canGoForward = canGoForward
        tab.blocked = blockedCount; tab.errorShown = errorPageShown
        tab.dead = sessionDead; tab.pendingInternal = pendingInternalLoad
        tab.lastLoadUrl = lastLoadUrl; tab.lastLoadTime = lastLoadTime
    }
    private fun updateTabsLabel() {
        if (::tabsLabel.isInitialized)
            tabsLabel.text = "Onglets " + (activeIndex + 1) + "/" + tabs.size
    }

    private fun attachDelegates(session: GeckoSession, tab: Tab) {
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                s: GeckoSession, url: String?,
                perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                val newUrl = url ?: ""
                // Page d'erreur (data:) ou about:blank : garder l'URL réelle
                // pour que Recharger réessaie la page, pas la page d'erreur.
                if (!isWebUrl(newUrl)) return
                if (newUrl != tab.url) {
                    tab.title = ""
                    tab.blocked = 0
                    tab.errorShown = false
                    if (tab === activeTab) storageUrl(newUrl)?.let {
                        // apply() met une écriture disque en file : inutile
                        // si l'URL stockée n'a pas changé (SPA, rechargement).
                        if (it != lastUrlWritten) {
                            lastUrlWritten = it
                            prefs.edit().putString("lastUrl", it).apply()
                        }
                    }
                }
                tab.url = newUrl
                syncFromTab(tab)
            }
            override fun onCanGoBack(s: GeckoSession, value: Boolean) { tab.canGoBack = value; syncFromTab(tab) }
            override fun onCanGoForward(s: GeckoSession, value: Boolean) { tab.canGoForward = value; syncFromTab(tab) }
            override fun onLoadRequest(
                s: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<org.mozilla.geckoview.AllowOrDeny> {
                val url = request.uri
                val scheme = try { Uri.parse(url).scheme?.lowercase() } catch (_: Exception) { null }
                when (scheme) {
                    "http", "https", "blob" -> return GeckoResult.allow()
                    // data:/about: seulement en navigation directe de l'app
                    // (accueil, page d'erreur), jamais depuis un site :
                    // une page data: ou about: ouverte par un site est un
                    // vecteur classique de phishing/fuite d'infos internes.
                    "data" -> if (request.isDirectNavigation ||
                        request.triggerUri.isNullOrEmpty() || tab.pendingInternal) {
                        tab.pendingInternal = false; syncFromTab(tab)
                        return GeckoResult.allow()
                    }
                    "about" -> if (url == "about:blank" || request.isDirectNavigation)
                        return GeckoResult.allow()
                    // Applications externes : liste blanche, et seulement sur
                    // geste de l'utilisateur (pas de lancement automatique
                    // par un site). intent:/file:/content:/javascript: et
                    // tout le reste sont refusés : relayer intent: permettait
                    // à un site de lancer des composants arbitraires.
                    "tel", "mailto", "sms", "smsto", "geo", "market" -> {
                        if (request.hasUserGesture || request.isDirectNavigation) {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (_: Exception) {
                                toast("Aucune application pour ce lien")
                            }
                        }
                        return GeckoResult.deny()
                    }
                }
                if (request.hasUserGesture) toast("Lien bloqué : schéma non autorisé")
                return GeckoResult.deny()
            }
            override fun onLoadError(
                s: GeckoSession, uri: String?, error: WebRequestError
            ): GeckoResult<String> {
                tab.errorShown = true
                tab.pendingInternal = true
                syncFromTab(tab)
                val msg = "Page indisponible\n\n${(uri ?: "").take(300)}\n\nCode Gecko : ${error.code}" +
                    " (catégorie ${error.category})\n\nVérifie Wi-Fi/data, puis Menu > Recharger."
                val html = "<html><body style='background:#111;color:#eee;" +
                    "font-family:sans-serif;padding:16px'><pre style='white-space:pre-wrap'>" +
                    android.text.TextUtils.htmlEncode(msg) + "</pre></body></html>"
                return GeckoResult.fromValue(
                    "data:text/html;charset=utf-8," + URLEncoder.encode(html, "UTF-8")
                        .replace("+", "%20")
                )
            }
        }
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            private var lastBucket = -1
            override fun onProgressChange(s: GeckoSession, value: Int) {
                if (tab !== activeTab) return
                // Gecko peut signaler la progression très souvent :
                // redessiner la barre par paliers de 5 % suffit sur
                // petit écran et évite des invalidations en rafale.
                if (value in 1..99) {
                    val bucket = value / 5
                    if (bucket != lastBucket) {
                        lastBucket = bucket
                        progress.progress = value
                        if (progress.visibility != View.VISIBLE)
                            progress.visibility = View.VISIBLE
                    }
                } else {
                    lastBucket = -1
                    if (progress.visibility != View.GONE)
                        progress.visibility = View.GONE
                }
            }
            override fun onPageStop(s: GeckoSession, success: Boolean) {
                if (tab === activeTab) progress.visibility = View.GONE
                tab.pendingInternal = false; syncFromTab(tab)
                if (success && !tab.errorShown && isWebUrl(tab.url)) {
                    addHistory(tab.title.ifEmpty { tab.url }, tab.url)
                }
                if (tab !== activeTab) return
                // silent : pas de toast "chargement…" si aucun content script
                // (accueil data:, page interne…) ne peut recevoir le message.
                if (adblockOn) sendDpad(JSONObject().put("action", "cosmetic")
                    .put("silent", true))
            }
        }
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(s: GeckoSession, title: String?) {
                tab.title = sanitizeTitle(title ?: "")
                syncFromTab(tab)
            }
            override fun onCrash(s: GeckoSession) {
                tab.dead = true; syncFromTab(tab)
                if (tab === activeTab) toast("Moteur Gecko planté. Menu > Recharger.")
            }
            override fun onKill(s: GeckoSession) {
                tab.dead = true; syncFromTab(tab)
                if (tab === activeTab) toast("Moteur Gecko arrêté (mémoire). Menu > Recharger.")
            }
        }
        session.contentBlockingDelegate = object : ContentBlocking.Delegate {
            override fun onContentBlocked(s: GeckoSession, event: ContentBlocking.BlockEvent) {
                // Des centaines d'événements par page possible : ne
                // recopier que le compteur, pas tout l'état de l'onglet.
                tab.blocked++
                if (tab === activeTab) blockedCount = tab.blocked
            }
        }
        // Permissions web : refus explicite (géoloc, notifications, caméra,
        // micro, XR, accès stockage tiers…), sauf stockage persistant
        // première partie et autoplay muet, déjà le comportement utile.
        session.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                s: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission
            ): GeckoResult<Int> = GeckoResult.fromValue(
                if (perm.permission ==
                        GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE ||
                    perm.permission ==
                        GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE)
                    GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                else GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
            )
            override fun onAndroidPermissionsRequest(
                s: GeckoSession, permissions: Array<String>?,
                callback: GeckoSession.PermissionDelegate.Callback
            ) { callback.reject() }
            override fun onMediaPermissionRequest(
                s: GeckoSession, uri: String,
                video: Array<GeckoSession.PermissionDelegate.MediaSource>?,
                audio: Array<GeckoSession.PermissionDelegate.MediaSource>?,
                callback: GeckoSession.PermissionDelegate.MediaCallback
            ) { callback.reject() }
        }
    }

    private fun sessionAlive() =
        tabs.isNotEmpty() && !activeTab.dead && activeTab.session.isOpen
    private fun tabAlive(tab: Tab) =
        try { !tab.dead && tab.session.isOpen } catch (_: Exception) { false }

    // Recrée la session de l'onglet actif (crash / moteur tué en veille).
    private fun recreateSession() {
        val tab = activeTab
        syncToTab(tab)
        try { geckoView.releaseSession() } catch (_: Exception) {}
        try { tab.port?.disconnect() } catch (_: Exception) {}
        tab.port = null
        try { tab.session.close() } catch (_: Exception) {}
        tab.canGoBack = false; tab.canGoForward = false
        tab.session = createSession(tab)
        geckoView.setSession(tab.session)
        registerDpadDelegate(tab.session)
        tab.session.setActive(true)
        try { tab.session.setPriorityHint(GeckoSession.PRIORITY_HIGH) } catch (_: Exception) {}
        syncFromTab(tab)
    }

    // ---------- Onglets 1..9, veille des inactifs ----------
    private fun switchTab(index: Int, announce: Boolean = true) {
        if (index !in tabs.indices) {
            if (announce) toast("Pas d'onglet " + (index + 1) + " (" + tabs.size + " ouvert" +
                (if (tabs.size > 1) "s" else "") + ")")
            return
        }
        if (index == activeIndex) { updateTabsLabel(); return }
        syncToTab(activeTab)
        // Veille : session inactive, priorité basse, médias suspendus
        // (suspendMediaWhenInactive), pas de rendu hors GeckoView.
        try { activeTab.session.setActive(false) } catch (_: Exception) {}
        try { activeTab.session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT) } catch (_: Exception) {}
        activeIndex = index
        val tab = activeTab
        diagSelected = ""; diagKind = ""; diagEditable = false
        diagPortState = if (tab.port != null) "port connecté (page)" else "port non connecté"
        if (!tabAlive(tab)) {
            // Moteur tué en veille (1 Go) : recréer et recharger l'URL.
            val url = tab.url
            recreateSession()
            if (isWebUrl(url)) { tab.lastLoadUrl = ""; tab.lastLoadTime = 0L; loadUrl(url) }
            else showHome()
        } else {
            geckoView.setSession(tab.session)
            tab.session.setActive(true)
            try { tab.session.setPriorityHint(GeckoSession.PRIORITY_HIGH) } catch (_: Exception) {}
            geckoView.post { try { geckoView.requestNewSurface() } catch (_: Exception) {} }
            syncFromTab(tab)
        }
        updateTabsLabel()
        geckoView.requestFocus()
        if (announce) toast("Onglet " + (index + 1) + "/" + tabs.size + " : " +
            tab.title.ifEmpty { if (isWebUrl(tab.url)) Uri.parse(tab.url).host ?: tab.url else "Accueil" })
    }

    private fun newTab(url: String? = null) {
        if (tabs.size >= 9) { toast("Maximum 9 onglets (RAM)"); return }
        syncToTab(activeTab)
        try { activeTab.session.setActive(false) } catch (_: Exception) {}
        try { activeTab.session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT) } catch (_: Exception) {}
        val tab = Tab()
        tabs.add(tab)
        tab.session = createSession(tab)
        registerDpadDelegate(tab.session)
        activeIndex = tabs.lastIndex
        geckoView.setSession(tab.session)
        tab.session.setActive(true)
        try { tab.session.setPriorityHint(GeckoSession.PRIORITY_HIGH) } catch (_: Exception) {}
        diagSelected = ""; diagKind = ""; diagEditable = false
        syncFromTab(tab)
        updateTabsLabel()
        if (url != null && isWebUrl(url)) loadUrl(url) else showHome()
        toast("Nouvel onglet " + tabs.size + "/9")
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        if (tabs.size == 1) { toast("Dernier onglet : il reste ouvert"); showHome(); return }
        val tab = tabs[index]
        val wasActive = index == activeIndex
        try { tab.port?.disconnect() } catch (_: Exception) {}
        if (wasActive) try { geckoView.releaseSession() } catch (_: Exception) {}
        try { tab.session.setActive(false) } catch (_: Exception) {}
        try { tab.session.close() } catch (_: Exception) {}
        tabs.removeAt(index)
        activeIndex = when {
            wasActive -> index.coerceAtMost(tabs.lastIndex)
            index < activeIndex -> activeIndex - 1
            else -> activeIndex
        }
        val cur = activeTab
        geckoView.setSession(cur.session)
        cur.session.setActive(true)
        try { cur.session.setPriorityHint(GeckoSession.PRIORITY_HIGH) } catch (_: Exception) {}
        geckoView.post { try { geckoView.requestNewSurface() } catch (_: Exception) {} }
        syncFromTab(cur)
        updateTabsLabel()
        geckoView.requestFocus()
        toast("Onglet fermé, " + tabs.size + " restant" + (if (tabs.size > 1) "s" else ""))
    }

    private fun showTabs() {
        val labels = tabs.mapIndexed { i, tab ->
            val host = if (isWebUrl(tab.url)) Uri.parse(tab.url).host ?: "" else "Accueil"
            (i + 1).toString() + ". " + (if (i == activeIndex) "● " else "○ ") +
                tab.title.ifEmpty { host }.take(40) +
                (if (host.isNotEmpty() && tab.title.isNotEmpty()) " — " + host else "")
        } + "+ Nouvel onglet (" + tabs.size + "/9)"
        val dialog = AlertDialog.Builder(this)
            .setTitle("Onglets — touche 1..9, Suppr ferme")
            .setItems(labels.map { it as CharSequence }.toTypedArray()) { _, which ->
                if (which == tabs.size) newTab() else switchTab(which)
            }
            .setNeutralButton("Fermer actif") { _, _ -> closeTab(activeIndex) }
            .setNegativeButton("Annuler", null)
            .create()
        dialog.show()
        // Fermer l'onglet surligné au D-pad : Suppr, C ou 0.
        dialog.listView?.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode in intArrayOf(
                    KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_0)) {
                val pos = dialog.listView.selectedItemPosition
                if (pos in tabs.indices) { dialog.dismiss(); closeTab(pos); true }
                else false
            } else false
        }
        dialog.listView?.setSelection(activeIndex)
    }

    private fun showLinkContext(url: String, label: String) {
        if (!isWebUrl(url)) { toast("Lien bloqué : schéma non autorisé"); return }
        AlertDialog.Builder(this)
            .setTitle(label.ifEmpty { "Lien" }.take(60))
            .setItems(arrayOf("Ouvrir", "Ouvrir dans un nouvel onglet", "Copier le lien")) { _, which ->
                when (which) {
                    0 -> loadUrl(url)
                    1 -> newTab(url)
                    2 -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("lien", url))
                        toast("Lien copié")
                    }
                }
            }
            .show()
    }

    // Rechargement qui marche toujours, même après veille ou crash du moteur.
    private fun reloadCurrent() {
        // Page d'erreur affichée : réessayer l'URL réelle, pas le data:.
        if (errorPageShown && isWebUrl(currentUrl)) {
            errorPageShown = false
            lastLoadUrl = ""; lastLoadTime = 0L
            if (!sessionAlive()) recreateSession()
            loadUrl(currentUrl)
            return
        }
        if (!sessionAlive()) {
            recreateSession()
            lastLoadUrl = ""; lastLoadTime = 0L
            val url = when {
                isWebUrl(currentUrl) -> currentUrl
                isWebUrl(lastLoadUrl) -> lastLoadUrl
                else -> ""
            }
            if (url.isNotEmpty()) loadUrl(url) else showHome()
            return
        }
        session.setActive(true)
        try { geckoView.requestNewSurface() } catch (_: Exception) {}
        session.reload()
    }

    // Extension D-pad : connexion directe content script -> app native.
    // Deux causes du « Liens D-pad en préparation » permanent (<= 2.0.8) :
    // 1. permission geckoViewAddons absente du manifeste : sans elle,
    //    connectNative n'existe pas dans GeckoView, le port ne s'ouvrait
    //    jamais ;
    // 2. ensureBuiltIn n'installe que si absent : l'ancienne extension
    //    restait en place après chaque mise à jour de l'APK.
    // On installe donc à chaque démarrage (installBuiltIn) et le content
    // script se connecte directement (nativeMessagingFromContent), sans
    // relais background.
    private fun installDpadExtension() {
        try {
            runtime.webExtensionController
                .installBuiltIn("resource://android/assets/dpad/")
                .accept({ ext: WebExtension? ->
                    if (ext == null) {
                        diagExtState = "extension non installée (résultat vide)"
                        return@accept
                    }
                    dpadExtension = ext
                    diagExtState = "extension installée v" + (ext.metaData?.version ?: "?")
                    for (t in tabs) registerDpadDelegate(t.session)
                }, { e: Throwable? ->
                    diagExtState = "extension non installée : " +
                        (e?.javaClass?.simpleName ?: "erreur inconnue")
                    if (!isFinishing && !isDestroyed)
                        toast("Extension D-pad indisponible : " +
                            (e?.javaClass?.simpleName ?: "?"))
                })
        } catch (e: Exception) {
            diagExtState = "extension non installée : " + e.javaClass.simpleName
            if (!isFinishing && !isDestroyed)
                toast("Extension D-pad indisponible : " + e.javaClass.simpleName)
        }
    }

    private fun registerDpadDelegate(s: GeckoSession) {
        val ext = dpadExtension ?: return
        try {
            s.webExtensionController.setMessageDelegate(ext, dpadDelegate, "browser")
        } catch (e: Exception) {
            diagPortState = "port non connecté : " + e.javaClass.simpleName
        }
    }

    private val dpadDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            // Seul le content script de notre extension peut ouvrir le canal.
            val sender = port.sender
            if (sender.webExtension.id != "dpad@midori-dpad" ||
                sender.environmentType !=
                    WebExtension.MessageSender.ENV_TYPE_CONTENT_SCRIPT) {
                try { port.disconnect() } catch (_: Exception) {}
                return
            }
            val activity = current?.get()
            if (activity == null || activity.isDestroyed) {
                try { port.disconnect() } catch (_: Exception) {}
                return
            }
            val tab = activity.tabs.firstOrNull { it.session === sender.session }
            if (tab == null) {
                try { port.disconnect() } catch (_: Exception) {}
                return
            }
            tab.port = port
            if (tab === activity.activeTab)
                activity.diagPortState = "port connecté (page)"
            val ref = WeakReference(activity)
            port.setDelegate(object : WebExtension.PortDelegate {
                override fun onDisconnect(p: WebExtension.Port) {
                    val a = ref.get() ?: return
                    val t = a.tabs.firstOrNull { it.port === p } ?: return
                    t.port = null
                    if (t === a.activeTab) {
                        a.diagPortState = "port non connecté (page fermée)"
                        a.diagSelected = ""
                    }
                }
                override fun onPortMessage(message: Any, p: WebExtension.Port) {
                    val a = ref.get() ?: return
                    val obj = message as? JSONObject ?: return
                    a.runOnUiThread {
                        if (a.isFinishing || a.isDestroyed) return@runOnUiThread
                        // Messages d'un onglet en veille : ignorés, sauf
                        // prêts qui ne concernent que le diagnostic actif.
                        val fromTab = a.tabs.firstOrNull { it.port === p }
                        if (fromTab != null && fromTab !== a.activeTab) return@runOnUiThread
                        when (obj.optString("type")) {
                            "focus" -> a.diagEditable = obj.optBoolean("editable", false)
                            "context" -> a.showLinkContext(
                                obj.optString("url"), obj.optString("label"))
                            "noContext" -> a.toast("Appui long : aucun lien sélectionné")
                            "ready" -> {
                                a.diagPortState = "port connecté (page)"
                                a.diagLinks = obj.optInt("count", -1)
                                a.diagCookies = obj.optInt("cookies", -1)
                            }
                            "links" -> {
                                a.diagLinks = obj.optInt("count", -1)
                                a.diagCookies = obj.optInt("cookies", -1)
                            }
                            "selected" -> {
                                a.diagSelected = obj.optString("label").take(60)
                                a.diagKind = obj.optString("kind").take(20)
                                a.diagEditable = obj.optBoolean("editable", false)
                                if (!a.diagFirstArrowDone) {
                                    a.diagFirstArrowDone = true
                                    a.toast("Sélectionné : " + a.diagSelected)
                                }
                            }
                            "cookie" -> {
                                a.diagCookies = obj.optInt("count", -1)
                                a.toast("Bandeau cookies : flèche pour choisir, OK pour valider")
                            }
                            "edge" -> {
                                // Rien à sélectionner plus loin : défiler.
                                val up = obj.optString("dir") == "up"
                                a.geckoView.panZoomController.scrollBy(
                                    ScreenLength.zero(),
                                    ScreenLength.fromVisualViewportHeight(
                                        if (up) -0.8 else 0.8)
                                )
                            }
                            "captcha" ->
                                a.toast("CAPTCHA Google : tuiles inaccessibles au D-pad")
                            "noLinks" -> {
                                a.diagLinks = 0
                                a.toast("Aucun élément actionnable sur cette page")
                            }
                            "noSelection" ->
                                a.toast("Choisis d'abord un élément avec les flèches")
                        }
                    }
                }
            })
        }
    }

    private fun showDpadDiagnostic() {
        val msg = "Extension : $diagExtState\n" +
            "Port : $diagPortState\n" +
            "Éléments détectés : " + (if (diagLinks < 0) "inconnu" else diagLinks.toString()) + "\n" +
            "Boutons cookies : " + (if (diagCookies < 0) "inconnu" else diagCookies.toString()) + "\n" +
            "Sélection : " + diagSelected.ifEmpty { "aucune" } +
                (if (diagKind.isEmpty()) "" else " ($diagKind)") + "\n" +
            "Dernière touche : $diagLastKey\n" +
            "Cookies tiers : ${if (thirdPartyCookiesOn) "ON" else "OFF"}\n" +
            "Onglets : " + (activeIndex + 1) + "/" + tabs.size +
                " (inactifs en veille), RAM app " + ramUsedMb() + " Mo\n" +
            "Page : " + currentUrl.ifEmpty { "accueil (pas de navigation D-pad)" }.take(120)
        AlertDialog.Builder(this)
            .setTitle("Diagnostic navigation")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    private var dpadSeq = 0
    private fun sendDpad(msg: JSONObject): Boolean {
        if (tabs.isEmpty()) return false
        val port = activeTab.port ?: return false
        return try {
            msg.put("seq", ++dpadSeq)
            port.postMessage(msg); true
        } catch (_: Exception) {
            activeTab.port = null
            false
        }
    }

    // ---------- Navigation / chargement ----------
    private var lastLoadUrl = ""
    private var lastLoadTime = 0L
    private fun loadUrl(url: String) {
        if (!isWebUrl(url)) { toast("Lien bloqué : schéma non autorisé"); return }
        errorPageShown = false
        pendingInternalLoad = false
        val now = android.os.SystemClock.elapsedRealtime()
        if (url == lastLoadUrl && now - lastLoadTime < 1000) return
        lastLoadUrl = url; lastLoadTime = now
        if (!sessionAlive()) recreateSession()
        syncToTab(activeTab)
        session.setActive(true)
        session.loadUri(url)
        geckoView.requestFocus()
    }

    private fun showAddressDialog() {
        val input = EditText(this).apply {
            hint = "Adresse ou recherche…"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_GO
            setText(if (isWebUrl(currentUrl)) currentUrl else "")
            setSelection(text.length)
            selectAll()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Adresse / recherche")
            .setView(input)
            .setPositiveButton("Ouvrir") { _, _ -> loadFromInput(input.text.toString()) }
            .setNegativeButton("Annuler", null)
            .create()
        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                event?.keyCode == KeyEvent.KEYCODE_ENTER
            ) { loadFromInput(input.text.toString()); dialog.dismiss(); true } else false
        }
        input.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_ENTER ||
                    keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                    keyCode == KeyEvent.KEYCODE_DPAD_CENTER)
            ) { loadFromInput(input.text.toString()); dialog.dismiss(); true } else false
        }
        dialog.show()
        input.requestFocus()
        input.selectAll()
    }

    private fun loadFromInput(raw: String) {
        val input = raw.trim()
        if (input.isEmpty()) return
        val lower = input.lowercase()
        // Schémas dangereux tapés/collés : refusés, pas envoyés en recherche.
        if (listOf("javascript:", "data:", "file:", "intent:", "content:",
                "about:", "view-source:", "blob:").any { lower.startsWith(it) }) {
            toast("Lien bloqué : schéma non autorisé"); return
        }
        val url = when {
            lower.startsWith("http://") || lower.startsWith("https://") ->
                input.replace(" ", "%20")
            // Domaine (avec ou sans chemin/port), espaces du chemin encodés
            !input.contains(' ') && input.contains('.') -> "https://$input"
            input.substringBefore(' ').contains('.') &&
                input.substringBefore(' ').contains('/') ->
                "https://" + input.replace(" ", "%20")
            else -> "https://duckduckgo.com/?q=" + URLEncoder.encode(input, "UTF-8")
        }
        loadUrl(url)
    }

    private fun showHome() {
        val html = """
            <html><head><meta name="viewport" content="width=device-width, initial-scale=1">
            <style>body{background:#101418;color:#f2f5f0;font-family:sans-serif;padding:16px}
            h1{color:#7ac74f;font-size:22px}a{display:block;color:#fff;background:#1e262c;
            padding:12px;margin:8px 0;border-radius:8px;text-decoration:none;font-size:16px}
            p{color:#9aa7b1;font-size:13px}</style></head><body>
            <h1>Midori D-pad</h1>
            <p>Moteur Gecko (Firefox). Flèches : choisir, OK : ouvrir, OK tenu : nouvel onglet.<br>Touches 1 à 9 : onglets, bouton Onglets en bas.<br>
            Touche Menu : options. Bloqueur de pub ${if (adblockOn) "activé" else "désactivé"}.</p>
            <a href="https://duckduckgo.com/">DuckDuckGo</a>
            <a href="https://fr.wikipedia.org/">Wikipédia FR</a>
            <a href="https://www.lemonde.fr/">Le Monde</a>
            <a href="https://www.francetvinfo.fr/">Franceinfo</a>
            <a href="https://lite.duckduckgo.com/lite/">DuckDuckGo Lite (rapide)</a>
            <a href="https://news.ycombinator.com/">Hacker News</a>
            </body></html>""".trimIndent()
        if (!sessionAlive()) recreateSession()
        session.setActive(true)
        pendingInternalLoad = true
        syncToTab(activeTab)
        session.load(
            GeckoSession.Loader().data(html, "text/html")
                .flags(GeckoSession.LOAD_FLAGS_FORCE_ALLOW_DATA_URI)
        )
        currentTitle = "Accueil"
        currentUrl = ""
        errorPageShown = false
        blockedCount = 0
        syncToTab(activeTab)
        updateTabsLabel()
    }

    // ---------- Clavier ----------
    private val keyHandler = Handler(Looper.getMainLooper())
    private var okDownAt = 0L
    private var okLongFired = false
    private val okLongRunnable = Runnable {
        okLongFired = true
        diagLastKey = "OK tenu"
        if (!sendDpad(JSONObject().put("action", "context")))
            toast("Appui long : navigation D-pad indisponible")
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // OK tenu (>= 550 ms) : menu du lien sélectionné, sans cliquer.
        // Relâché avant : clic normal au relâchement.
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            event.keyCode == KeyEvent.KEYCODE_ENTER) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (!sessionAlive()) { reloadCurrent(); return true }
                okDownAt = android.os.SystemClock.uptimeMillis()
                okLongFired = false
                keyHandler.postDelayed(okLongRunnable, 550)
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                keyHandler.removeCallbacks(okLongRunnable)
                if (!okLongFired && okDownAt > 0) {
                    diagLastKey = "OK"
                    if (!sendDpad(JSONObject().put("action", "click"))) centerTap()
                }
                okDownAt = 0L; okLongFired = false
                return true
            }
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
            return super.dispatchKeyEvent(event)
        }
        // Touches 1..9 : bascule d'onglet, sauf saisie dans un champ web.
        if (event.keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 && !diagEditable) {
            diagLastKey = "onglet " + (event.keyCode - KeyEvent.KEYCODE_1 + 1)
            switchTab(event.keyCode - KeyEvent.KEYCODE_1)
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_F1, KeyEvent.KEYCODE_SOFT_LEFT -> {
                showMenu(); return true
            }
            KeyEvent.KEYCODE_SOFT_RIGHT, KeyEvent.KEYCODE_BACK -> {
                handleBack(); return true
            }
        }
        if (!sessionAlive() && event.keyCode in intArrayOf(
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER
            )
        ) { reloadCurrent(); return true }
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                diagLastKey = "haut"
                if (!sendDpad(JSONObject().put("action", "move").put("dir", "up"))) {
                    geckoView.panZoomController.scrollBy(
                        ScreenLength.zero(), ScreenLength.fromVisualViewportHeight(-0.8))
                }; true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                diagLastKey = "bas"
                if (!sendDpad(JSONObject().put("action", "move").put("dir", "down"))) {
                    geckoView.panZoomController.scrollBy(
                        ScreenLength.zero(), ScreenLength.fromVisualViewportHeight(0.8))
                }; true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                diagLastKey = "gauche"
                if (!sendDpad(JSONObject().put("action", "move").put("dir", "left"))) {
                    toast("Navigation D-pad : $diagPortState")
                }; true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                diagLastKey = "droite"
                if (!sendDpad(JSONObject().put("action", "move").put("dir", "right"))) {
                    toast("Navigation D-pad : $diagPortState")
                }; true
            }
            KeyEvent.KEYCODE_SEARCH -> { showAddressDialog(); true }
            else -> super.dispatchKeyEvent(event)
        }
    }

    private fun centerTap() {
        if (geckoView.width <= 0 || geckoView.height <= 0) return
        val x = geckoView.width / 2f; val y = geckoView.height / 2f
        val now = android.os.SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val ev = MotionEvent.obtain(now, now, action, x, y, 0)
            try { geckoView.dispatchTouchEvent(ev) } finally { ev.recycle() }
        }
    }

    private fun handleBack() {
        if (!sessionAlive()) { reloadCurrent(); return }
        if (canGoBack) session.goBack()
        else AlertDialog.Builder(this)
            .setTitle("Quitter Midori D-pad ?")
            .setPositiveButton("Oui") { _, _ -> finish() }
            .setNegativeButton("Non", null)
            .show()
    }

    // ---------- Menu ----------
    private fun showMenu() {
        val items = arrayOf(
            "Onglets (" + (activeIndex + 1) + "/" + tabs.size + ")",
            "Nouvel onglet",
            "Fermer l'onglet actif",
            "Adresse / recherche",
            "Recharger",
            "Précédent",
            "Suivant",
            "Ajouter aux favoris",
            "Favoris",
            "Historique",
            "Bloqueur de pub : ${if (adblockOn) "ON" else "OFF"} ($blockedCount bloquées)",
            "Zoom texte + (${textZoom}%)",
            "Zoom texte −",
            "Mode bureau : ${if (desktopOn) "ON" else "OFF"}",
            "Cookies tiers (CAPTCHA) : ${if (thirdPartyCookiesOn) "ON" else "OFF"}",
            "Tester la connexion",
            "Page d'accueil",
            "Diagnostic navigation",
            "À propos"
        )
        val host = if (isWebUrl(currentUrl)) Uri.parse(currentUrl).host else null
        AlertDialog.Builder(this)
            .setTitle(if (host.isNullOrEmpty()) "Menu" else "Menu — $host")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showTabs()
                    1 -> newTab()
                    2 -> closeTab(activeIndex)
                    3 -> showAddressDialog()
                    4 -> reloadCurrent()
                    5 -> if (sessionAlive() && canGoBack) session.goBack()
                    6 -> if (sessionAlive() && canGoForward) session.goForward()
                    7 -> addFavorite()
                    8 -> showList("Favoris", "favorites")
                    9 -> showList("Historique", "history")
                    10 -> {
                        prefs.edit().putBoolean("adblock", !adblockOn).apply()
                        for (t in tabs) try {
                            t.session.settings.setUseTrackingProtection(adblockOn)
                        } catch (_: Exception) {}
                        toast("Bloqueur : ${if (adblockOn) "ON" else "OFF"} (redémarrage pour effet complet)")
                        reloadCurrent()
                    }
                    11 -> setZoom(textZoom + 10)
                    12 -> setZoom(textZoom - 10)
                    13 -> {
                        prefs.edit().putBoolean("desktop", !desktopOn).apply()
                        for (t in tabs) try {
                        t.session.settings.setUserAgentMode(
                            if (desktopOn) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                            else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                        )
                        t.session.settings.setViewportMode(
                            if (desktopOn) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                            else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
                        )
                        t.session.settings.setUserAgentOverride(
                            if (desktopOn) desktopUserAgent() else mobileUserAgent()
                        )
                        } catch (_: Exception) {}
                        toast(if (desktopOn) "Mode bureau" else "Mode mobile")
                        reloadCurrent()
                    }
                    14 -> {
                        prefs.edit().putBoolean("cookies3p", !thirdPartyCookiesOn).apply()
                        toast("Cookies tiers : ${if (thirdPartyCookiesOn) "ON" else "OFF"} (redémarre l'app pour l'effet complet)")
                    }
                    15 -> testConnection()
                    16 -> showHome()
                    17 -> showDpadDiagnostic()
                    18 -> showAbout()
                }
            }
            .show()
    }

    private fun testConnection() {
        if (testRunning) { toast("Test déjà en cours…"); return }
        testRunning = true
        toast("Test de connexion…")
        Thread {
            var conn: java.net.HttpURLConnection? = null
            val result = try {
                conn = java.net.URL("https://example.com/").openConnection()
                    as java.net.HttpURLConnection
                conn.connectTimeout = 10000; conn.readTimeout = 10000
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = false
                "Connexion OK, code HTTP " + conn.responseCode
            } catch (e: Exception) {
                "Échec connexion : " + e.javaClass.simpleName
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            runOnUiThread {
                testRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this).setTitle("Test de connexion")
                    .setMessage(result + "\n\nMoteur : GeckoView 128 (Firefox)" +
                            "\nRAM utilisée par l'app : " + ramUsedMb() + " Mo")
                    .setPositiveButton("OK", null).show()
            }
        }.start()
    }

    private fun setZoom(z: Int) {
        textZoom = z.coerceIn(50, 250)
        try { runtime.settings.setFontSizeFactor(textZoom / 100f) } catch (_: Exception) {}
        toast("Zoom texte : $textZoom%")
    }

    private fun showAbout() {
        AlertDialog.Builder(this)
            .setTitle("À propos")
            .setMessage(
                "Midori D-pad 2.2.1\nNavigateur Gecko (Firefox) navigable au clavier, " +
                    "pour Keitai sans écran tactile.\n\n" +
                    "Flèches : élément le plus proche dans la direction " +
                    "(liens, boutons, cases, champs, bandeaux cookies)\n" +
                    "Haut/bas en bout de page : défiler\n" +
                    "OK : cliquer l'élément surligné\n" +
                    "OK tenu sur un lien : ouvrir / nouvel onglet / copier\n" +
                    "Touches 1 à 9 : basculer d'onglet (9 max, inactifs en veille)\n" +
                    "Bouton Onglets en bas : liste, Suppr ferme l'onglet surligné\n" +
                    "Menu/F1 : options\nRetour : page précédente\n\n" +
                    "CAPTCHA Google : la case peut se cocher au D-pad si le site " +
                    "l'expose, mais les tuiles images sont dans un cadre Google " +
                    "inaccessible, aucun contournement.\n\n" +
                    "Moteur GeckoView 128 (MPL 2.0), réglé léger pour 1 Go de RAM. " +
                    "Protection anti-traçage stricte intégrée.\n\nRAM utilisée par l'app : " +
                        ramUsedMb() + " Mo"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    // ---------- Favoris / historique ----------
    private fun readList(key: String): MutableList<Pair<String, String>> =
        (try { prefs.getString(key, "") } catch (_: Exception) { "" } ?: "").lines()
            .filter { it.contains('|') }
            .map { sanitizeTitle(it.substringBefore('|')) to it.substringAfter('|') }
            // Entrées héritées ou injectées via un titre de page : seules
            // les URL http/https bornées sont relues.
            .filter { isWebUrl(it.second) && it.second.length <= 4096 }
            .take(100)
            .toMutableList()

    private fun writeList(key: String, list: List<Pair<String, String>>) {
        prefs.edit().putString(key, list.joinToString("\n") { "${it.first}|${it.second}" })
            .apply()
    }

    private fun addFavorite() {
        val url = storageUrl(currentUrl) ?: run { toast("Rien à ajouter"); return }
        val list = readList("favorites")
        if (list.any { it.second == url }) { toast("Déjà en favoris"); return }
        list.add(0, sanitizeTitle(currentTitle.ifEmpty { url }) to url)
        writeList("favorites", list.take(100))
        toast("Ajouté aux favoris")
    }

    private fun addHistory(title: String, url: String) {
        val stored = storageUrl(url) ?: return
        val cleanTitle = sanitizeTitle(title)
        val list = readList("history")
        // Rechargement de la même page : entrée déjà en tête, aucune
        // réécriture des prefs (écriture disque) nécessaire.
        val head = list.firstOrNull()
        if (head != null && head.first == cleanTitle && head.second == stored) return
        list.removeAll { it.second == stored }
        list.add(0, cleanTitle to stored)
        writeList("history", list.take(50))
    }

    private fun showList(title: String, key: String) {
        val list = readList(key)
        if (list.isEmpty()) { toast("$title : vide"); return }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(list.map { it.first }.toTypedArray()) { _, which ->
                val entry = list.getOrNull(which) ?: return@setItems
                AlertDialog.Builder(this)
                    .setTitle(entry.first)
                    .setMessage(entry.second)
                    .setPositiveButton("Ouvrir") { _, _ -> loadUrl(entry.second) }
                    .setNeutralButton("Supprimer") { _, _ ->
                        if (which in list.indices) list.removeAt(which)
                        writeList(key, list)
                        toast("Supprimé")
                    }
                    .setNegativeButton("Annuler", null)
                    .show()
            }
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onPause() {
        super.onPause()
        // Un OK tenu ne doit pas déclencher son menu app en arrière-plan.
        keyHandler.removeCallbacks(okLongRunnable)
        okDownAt = 0L; okLongFired = false
        storageUrl(currentUrl)?.let {
            if (it != lastUrlWritten) {
                lastUrlWritten = it
                prefs.edit().putString("lastUrl", it).apply()
            }
        }
        for (t in tabs) try { t.session.setActive(false) } catch (_: Exception) {}
    }

    override fun onStop() {
        super.onStop()
        wasStopped = true
        needsSurfaceRestore = true
        for (t in tabs) try { t.session.setActive(false) } catch (_: Exception) {}
    }

    override fun onStart() {
        super.onStart()
        if (wasStopped) {
            wasStopped = false
            restoreAfterSleep()
        }
    }

    override fun onResume() {
        super.onResume()
        if (tabs.isEmpty()) return
        if (!sessionAlive()) {
            // Moteur tué pendant la veille (1 Go de RAM) : on repart proprement.
            reloadCurrent()
            needsSurfaceRestore = false
            return
        }
        session.setActive(true)
        if (needsSurfaceRestore) {
            needsSurfaceRestore = false
            // Surface détruite pendant la veille : en demander une nouvelle,
            // sinon GeckoView reste sur un écran noir.
            geckoView.post {
                try { geckoView.requestNewSurface() } catch (_: Exception) {}
            }
        }
    }

    private fun restoreAfterSleep() {
        if (tabs.isEmpty()) return
        if (!sessionAlive()) {
            reloadCurrent()
            needsSurfaceRestore = false
        }
        // Sinon, onResume (juste après onStart) réactive et restaure la surface.
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && needsSurfaceRestore && ::geckoView.isInitialized) {
            needsSurfaceRestore = false
            if (sessionAlive()) {
                session.setActive(true)
                geckoView.post {
                    try { geckoView.requestNewSurface() } catch (_: Exception) {}
                }
            }
        }
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        keyHandler.removeCallbacks(okLongRunnable)
        for (t in tabs) {
            try { t.port?.disconnect() } catch (_: Exception) {}
            t.port = null
        }
        if (::geckoView.isInitialized) {
            try { geckoView.releaseSession() } catch (_: Exception) {}
        }
        for (t in tabs) try { t.session.close() } catch (_: Exception) {}
        tabs.clear()
        super.onDestroy()
    }
}
