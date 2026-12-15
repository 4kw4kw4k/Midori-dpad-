package fr.brice.midoridpad

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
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
    }

    private lateinit var geckoView: GeckoView
    private lateinit var session: GeckoSession
    private lateinit var runtime: GeckoRuntime
    private lateinit var progress: ProgressBar
    private val prefs by lazy { getSharedPreferences("midori_dpad", Context.MODE_PRIVATE) }
    private var blockedCount = 0
    private var currentTitle = ""
    private var currentUrl = ""
    private var canGoBack = false
    private var canGoForward = false
    private var dpadPort: WebExtension.Port? = null
    private var sessionDead = false
    private var wasStopped = false
    private var needsSurfaceRestore = false
    private var errorPageShown = false
    private var testRunning = false
    // Autorise le prochain chargement data: interne (accueil / page d'erreur)
    private var pendingInternalLoad = false

    private val adblockOn get() = prefs.getBoolean("adblock", true)
    private val desktopOn get() = prefs.getBoolean("desktop", false)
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
        bottom.addView(softLabel("Retour") { handleBack() }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(bottom, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)

        // Activité exportée : un intent explicite d'une autre app peut
        // porter n'importe quel schéma (file:, javascript:, data:…),
        // malgré le filtre http/https du manifeste. On valide ici.
        val startUrl = intent?.dataString
        val lastUrl = prefs.getString("lastUrl", "") ?: ""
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
        title.replace(Regex("[\\r\\n|]+"), " ").trim().take(80)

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
            .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS)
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
        session = createSession()
        geckoView.setSession(session)
        installDpadExtension()
    }

    // Préférences Gecko bornées pour 1 Go de RAM / Qualcomm 215.
    // Écrites dans filesDir et lues par GeckoView via configFilePath.
    private fun writeGeckoConfig(): String? {
        return try {
            val f = java.io.File(filesDir, "geckoview-config.yaml")
            f.writeText(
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
            )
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

    private fun createSession(): GeckoSession {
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
        attachDelegates(s)
        s.open(runtime)
        sessionDead = false
        return s
    }

    private fun attachDelegates(session: GeckoSession) {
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
                if (newUrl != currentUrl) {
                    currentTitle = ""
                    blockedCount = 0
                    errorPageShown = false
                    storageUrl(newUrl)?.let {
                        prefs.edit().putString("lastUrl", it).apply()
                    }
                }
                currentUrl = newUrl
            }
            override fun onCanGoBack(s: GeckoSession, value: Boolean) { canGoBack = value }
            override fun onCanGoForward(s: GeckoSession, value: Boolean) { canGoForward = value }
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
                        request.triggerUri.isNullOrEmpty() || pendingInternalLoad) {
                        pendingInternalLoad = false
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
                errorPageShown = true
                pendingInternalLoad = true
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
                progress.progress = value
                progress.visibility = if (value in 1..99) View.VISIBLE else View.GONE
                if (value >= 100) lastBucket = -1
            }
            override fun onPageStop(s: GeckoSession, success: Boolean) {
                progress.visibility = View.GONE
                pendingInternalLoad = false
                if (success && !errorPageShown && isWebUrl(currentUrl)) {
                    addHistory(currentTitle.ifEmpty { currentUrl }, currentUrl)
                }
                // silent : pas de toast "chargement…" si aucun content script
                // (accueil data:, page interne…) ne peut recevoir le message.
                if (adblockOn) sendDpad(JSONObject().put("action", "cosmetic")
                    .put("silent", true))
            }
        }
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(s: GeckoSession, title: String?) {
                currentTitle = sanitizeTitle(title ?: "")
            }
            override fun onCrash(s: GeckoSession) {
                sessionDead = true
                toast("Moteur Gecko planté. Menu > Recharger.")
            }
            override fun onKill(s: GeckoSession) {
                sessionDead = true
                toast("Moteur Gecko arrêté (mémoire). Menu > Recharger.")
            }
        }
        session.contentBlockingDelegate = object : ContentBlocking.Delegate {
            override fun onContentBlocked(s: GeckoSession, event: ContentBlocking.BlockEvent) {
                blockedCount++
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
        ::session.isInitialized && !sessionDead && session.isOpen

    // Recrée une session propre (ancienne fermée, surface détachée) : une seule à la fois.
    private fun recreateSession() {
        try { geckoView.releaseSession() } catch (_: Exception) {}
        if (::session.isInitialized) try { session.close() } catch (_: Exception) {}
        canGoBack = false; canGoForward = false
        session = createSession()
        geckoView.setSession(session)
        session.setActive(true)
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

    private fun installDpadExtension() {
        try {
            runtime.webExtensionController
                .ensureBuiltIn("resource://android/assets/dpad/", "dpad@midori-dpad")
                .accept({ ext: WebExtension? ->
                    ext?.setMessageDelegate(object : WebExtension.MessageDelegate {
                        override fun onConnect(port: WebExtension.Port) {
                            // Seule notre extension, depuis son contexte
                            // background, peut ouvrir le canal natif.
                            val sender = port.sender
                            if (sender.webExtension.id != "dpad@midori-dpad" ||
                                sender.environmentType !=
                                    WebExtension.MessageSender.ENV_TYPE_EXTENSION) {
                                try { port.disconnect() } catch (_: Exception) {}
                                return
                            }
                            val activity = current?.get()
                            if (activity == null || activity.isDestroyed) {
                                try { port.disconnect() } catch (_: Exception) {}
                                return
                            }
                            activity.dpadPort = port
                            val ref = WeakReference(activity)
                            port.setDelegate(object : WebExtension.PortDelegate {
                                override fun onDisconnect(p: WebExtension.Port) {
                                    val a = ref.get()
                                    if (a != null && a.dpadPort === p) a.dpadPort = null
                                }
                                override fun onPortMessage(
                                    message: Any, p: WebExtension.Port
                                ) {
                                    // Liste blanche : seuls ces 3 retours
                                    // peuvent produire un effet côté app.
                                    val type = (message as? JSONObject)
                                        ?.optString("type") ?: return
                                    val text = when (type) {
                                        "noLinks" -> "Aucun lien sur cette page"
                                        "noContent" ->
                                            "Liens D-pad : page en cours de chargement…"
                                        "noSelection" ->
                                            "Choisis d'abord un lien avec ← ou →"
                                        else -> return
                                    }
                                    val a = ref.get() ?: return
                                    a.runOnUiThread {
                                        if (!a.isFinishing && !a.isDestroyed) a.toast(text)
                                    }
                                }
                            })
                        }
                    }, "browser")
                }, { _: Throwable? ->
                    if (!isFinishing && !isDestroyed) toast("Extension D-pad indisponible")
                })
        } catch (e: Exception) {
            if (!isFinishing && !isDestroyed) toast("Extension D-pad indisponible")
        }
    }

    private var dpadSeq = 0
    private fun sendDpad(msg: JSONObject): Boolean {
        val port = dpadPort ?: return false
        return try {
            msg.put("seq", ++dpadSeq)
            port.postMessage(msg); true
        } catch (_: Exception) {
            dpadPort = null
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
            <p>Moteur Gecko (Firefox). Flèches gauche/droite : choisir un lien, OK : ouvrir.<br>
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
        session.load(
            GeckoSession.Loader().data(html, "text/html")
                .flags(GeckoSession.LOAD_FLAGS_FORCE_ALLOW_DATA_URI)
        )
        currentTitle = "Accueil"
        currentUrl = ""
        errorPageShown = false
        blockedCount = 0
    }

    // ---------- Clavier ----------
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
            return super.dispatchKeyEvent(event)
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
                geckoView.panZoomController.scrollBy(
                    ScreenLength.zero(), ScreenLength.fromVisualViewportHeight(-0.8)
                ); true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                geckoView.panZoomController.scrollBy(
                    ScreenLength.zero(), ScreenLength.fromVisualViewportHeight(0.8)
                ); true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (!sendDpad(JSONObject().put("action", "move").put("dir", -1))) {
                    toast("Liens D-pad en préparation…")
                }; true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!sendDpad(JSONObject().put("action", "move").put("dir", 1))) {
                    toast("Liens D-pad en préparation…")
                }; true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (!sendDpad(JSONObject().put("action", "click"))) centerTap()
                true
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
            "Tester la connexion",
            "Page d'accueil",
            "À propos"
        )
        val host = if (isWebUrl(currentUrl)) Uri.parse(currentUrl).host else null
        AlertDialog.Builder(this)
            .setTitle(if (host.isNullOrEmpty()) "Menu" else "Menu — $host")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showAddressDialog()
                    1 -> reloadCurrent()
                    2 -> if (sessionAlive() && canGoBack) session.goBack()
                    3 -> if (sessionAlive() && canGoForward) session.goForward()
                    4 -> addFavorite()
                    5 -> showList("Favoris", "favorites")
                    6 -> showList("Historique", "history")
                    7 -> {
                        prefs.edit().putBoolean("adblock", !adblockOn).apply()
                        if (sessionAlive())
                            session.settings.setUseTrackingProtection(adblockOn)
                        toast("Bloqueur : ${if (adblockOn) "ON" else "OFF"} (redémarrage pour effet complet)")
                        reloadCurrent()
                    }
                    8 -> setZoom(textZoom + 10)
                    9 -> setZoom(textZoom - 10)
                    10 -> {
                        prefs.edit().putBoolean("desktop", !desktopOn).apply()
                        if (sessionAlive()) {
                        session.settings.setUserAgentMode(
                            if (desktopOn) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                            else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                        )
                        session.settings.setViewportMode(
                            if (desktopOn) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                            else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
                        )
                        session.settings.setUserAgentOverride(
                            if (desktopOn) desktopUserAgent() else mobileUserAgent()
                        )
                        }
                        toast(if (desktopOn) "Mode bureau" else "Mode mobile")
                        reloadCurrent()
                    }
                    11 -> testConnection()
                    12 -> showHome()
                    13 -> showAbout()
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
                "Midori D-pad 2.0.8\nNavigateur Gecko (Firefox) navigable au clavier, " +
                    "pour Keitai sans écran tactile.\n\n" +
                    "Flèches haut/bas : défiler\n←/→ : lien précédent/suivant\n" +
                    "OK : ouvrir le lien surligné\nMenu/F1 : options\nRetour : page précédente\n\n" +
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
        val list = readList("history")
        list.removeAll { it.second == stored }
        list.add(0, sanitizeTitle(title) to stored)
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
        storageUrl(currentUrl)?.let {
            prefs.edit().putString("lastUrl", it).apply()
        }
        if (::session.isInitialized) session.setActive(false)
    }

    override fun onStop() {
        super.onStop()
        wasStopped = true
        needsSurfaceRestore = true
        if (::session.isInitialized) session.setActive(false)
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
        if (!::session.isInitialized) return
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
        if (!::session.isInitialized) return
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
        try { dpadPort?.disconnect() } catch (_: Exception) {}
        dpadPort = null
        if (::geckoView.isInitialized) {
            try { geckoView.releaseSession() } catch (_: Exception) {}
        }
        if (::session.isInitialized) try { session.close() } catch (_: Exception) {}
        super.onDestroy()
    }
}
