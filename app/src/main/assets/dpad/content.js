(function () {
  if (window.__dpadInstalled) return;
  window.__dpadInstalled = true;

  let selected = null;      // élément actuellement surligné
  let cosmeticDone = false;
  let lastSeq = -1;
  let cookieHandled = false;   // priorité bandeau déjà proposée
  let cookieReported = false;  // toast bandeau déjà envoyé
  let cookiePriority = [];     // boutons cookies, Refuser d'abord
  const cookieSet = new WeakSet();

  // --- Canal direct content script -> app native (connectNative) ---
  // Pas de relais background : un maillon de moins. Requiert les
  // permissions geckoViewAddons + nativeMessagingFromContent, sans
  // lesquelles connectNative n'existe pas dans GeckoView (cause du
  // « Liens D-pad en préparation » permanent des versions <= 2.0.8).
  let port = null;
  let reconnectDelay = 1000;
  let reconnectTimer = null;
  let waitingVisible = false;
  // Reconnexion différée tant que la page est cachée (onglet en veille,
  // app en arrière-plan) : pas de réveil périodique du processus de
  // contenu pour un onglet que personne ne regarde. On reconnecte dès
  // le retour au premier plan, avant que les flèches servent.
  function scheduleReconnect() {
    if (reconnectTimer || waitingVisible) return;
    if (document.hidden) {
      waitingVisible = true;
      const onVis = () => {
        if (document.hidden) return;
        document.removeEventListener("visibilitychange", onVis);
        waitingVisible = false;
        connect();
      };
      document.addEventListener("visibilitychange", onVis);
      return;
    }
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      connect();
    }, reconnectDelay);
    reconnectDelay = Math.min(reconnectDelay * 2, 30000);
  }
  function connect() {
    try {
      port = browser.runtime.connectNative("browser");
      port.onMessage.addListener(handle);
      setTimeout(() => {
        const els = collect();
        report("ready", { count: els.length, cookies: cookiePriority.length });
        maybeReportCookie();
      }, 50);
      port.onDisconnect.addListener(() => {
        port = null;
        scheduleReconnect();
      });
    } catch (e) {
      port = null;
      scheduleReconnect();
    }
  }
  connect();
  function report(type, extra) {
    if (port) {
      try {
        const msg = { type: type };
        if (extra) for (const k in extra) msg[k] = extra[k];
        port.postMessage(msg);
      } catch (e) {}
    }
  }
  function labelOf(e) {
    const t = (e.getAttribute && (e.getAttribute("aria-label") ||
      e.getAttribute("title") || e.getAttribute("placeholder"))) ||
      e.innerText || e.value || e.alt || e.href || e.tagName || "";
    return String(t).trim().replace(/\s+/g, " ").slice(0, 60);
  }
  function kindOf(e) {
    if (cookieSet.has(e)) return "cookie";
    const tag = e.tagName;
    if (tag === "A") return "lien";
    if (tag === "BUTTON" || (e.getAttribute && e.getAttribute("role") === "button"))
      return "bouton";
    if (tag === "INPUT") {
      if (e.type === "checkbox") return "case";
      if (e.type === "radio") return "radio";
      if (e.type === "submit" || e.type === "button") return "bouton";
      return "champ";
    }
    if (tag === "SELECT") return "liste";
    if (tag === "TEXTAREA" || e.isContentEditable) return "champ";
    if (tag === "IFRAME") return "captcha";
    const role = e.getAttribute && e.getAttribute("role");
    if (role) return role;
    return "élément";
  }

  // --- Surbrillance : cadre superposé impossible à rater sur petit écran ---
  // Dernière position écrite : réécrire les mêmes styles relance
  // style + peinture du cadre (grosse ombre floue) pour rien, à
  // chaque timer/rAF/scroll qui ne déplace pas la sélection.
  let lastPlaced = null;
  let overlay = null;
  function ensureOverlay() {
    if (overlay && overlay.isConnected) return overlay;
    lastPlaced = null; // nouvel élément : forcer l'écriture des styles
    overlay = document.createElement("div");
    overlay.id = "__midori_dpad_highlight";
    overlay.setAttribute("style",
      "position:fixed!important;z-index:2147483647!important;" +
      "pointer-events:none!important;display:none;" +
      "border:6px solid #00c853!important;border-radius:6px!important;" +
      "background:rgba(0,200,83,0.45)!important;" +
      "box-shadow:0 0 0 3px #000000,0 0 0 6px #ffffff,0 0 18px 6px rgba(0,200,83,0.95)!important;" +
      "box-sizing:border-box!important;margin:0!important;padding:0!important;");
    (document.documentElement || document.body).appendChild(overlay);
    return overlay;
  }
  function placeOverlay() {
    if (!selected || !selected.isConnected) {
      if (overlay && lastPlaced !== null) overlay.style.display = "none";
      lastPlaced = null;
      return;
    }
    const r = selected.getBoundingClientRect();
    const o = ensureOverlay();
    const rootEl = document.documentElement;
    if (rootEl && o.parentNode === rootEl && rootEl.lastChild !== o) {
      rootEl.appendChild(o);
    }
    const pad = 4;
    const left = r.left - pad, top = r.top - pad;
    const width = r.width + pad * 2, height = r.height + pad * 2;
    if (lastPlaced && lastPlaced[0] === left && lastPlaced[1] === top &&
        lastPlaced[2] === width && lastPlaced[3] === height) return;
    lastPlaced = [left, top, width, height];
    o.style.display = "block";
    o.style.left = left + "px";
    o.style.top = top + "px";
    o.style.width = width + "px";
    o.style.height = height + "px";
  }
  let rafPending = false;
  function schedulePlace() {
    if (rafPending || !selected) return;
    rafPending = true;
    requestAnimationFrame(() => { rafPending = false; placeOverlay(); });
  }
  window.addEventListener("scroll", schedulePlace, true);
  window.addEventListener("resize", schedulePlace, true);

  // --- Bandeaux cookies : boutons détectés, jamais cliqués tout seuls ---
  // Le filtre cosmétique masquait les bandeaux (display:none) : le site
  // attendait un choix invisible, impossible à fermer. On ne les masque
  // plus, on rend leurs boutons sélectionnables en priorité, Refuser
  // d'abord pour éviter un OK accidentel sur Accepter.
  const COOKIE_BOX =
    '[id*="cookie" i],[class*="cookie" i],[id*="consent" i],' +
    '[class*="consent" i],[id*="gdpr" i],[class*="gdpr" i],' +
    '[class*="onetrust" i],[id*="onetrust" i],[class*="didomi" i],' +
    '[class*="tarteaucitron" i],[class*="usercentrics" i],' +
    '[class*="quantcast" i],[class*="sourcepoint" i],' +
    '[aria-label*="cookie" i],[aria-label*="consent" i]';
  const RE_REFUSE = /refuser|rejeter|reject|decline|refuse|sans accepter|continuer sans/i;
  const RE_CLOSE = /fermer|close|j'ai compris|got it|×|✕/i;
  const RE_ACCEPT = /accepter|accept|autoriser|allow|agree|j'accepte|^ok$/i;

  function visibleRect(e) {
    if (!e || e.disabled) return null;
    if (e.tagName === "INPUT" && e.type === "hidden") return null;
    if (e.getAttribute && e.getAttribute("aria-hidden") === "true") return null;
    const r = e.getBoundingClientRect();
    if (r.width < 3 || r.height < 3) return null;
    const cs = window.getComputedStyle(e);
    if (cs.display === "none" || cs.visibility === "hidden" ||
        parseFloat(cs.opacity) === 0) return null;
    return r;
  }
  function inViewportRect(r) {
    return r.bottom > 0 && r.top < window.innerHeight &&
           r.right > 0 && r.left < window.innerWidth;
  }

  // Texte d'un candidat cookie sans innerText quand c'est possible :
  // innerText force un calcul de mise en page et parcourt le sous-arbre,
  // pour chaque div/span du bandeau, à chaque scan. Une feuille donne
  // le même texte via textContent ; un bouton/lien avec enfants garde
  // innerText (espaces entre blocs, ex. « continuer sans accepter »).
  function cookieText(e) {
    const t = (e.getAttribute && (e.getAttribute("aria-label") ||
      e.getAttribute("title"))) ||
      (e.children && e.children.length > 0 && e.tagName !== "INPUT"
        ? e.innerText : e.textContent) ||
      e.value || "";
    return String(t).trim().replace(/\s+/g, " ").slice(0, 60);
  }
  // Scan cookies borné en fréquence : collect() l'appelait à chaque
  // flèche (sélecteurs d'attributs sur tout le DOM + styles calculés),
  // alors qu'un bandeau ne change pas entre deux appuis rapprochés.
  // L'observateur ci-dessous force un scan quand le DOM bouge ; un
  // bandeau tardif est repris au plus tard 1,5 s d'appuis plus tard.
  let lastCookieScan = 0;
  function findCookieButtons(force) {
    const now = Date.now();
    if (!force && now - lastCookieScan < 1500) return cookiePriority;
    lastCookieScan = now;
    const refuse = [], close = [], accept = [];
    const boxes = document.querySelectorAll(COOKIE_BOX);
    for (let i = 0; i < boxes.length && i < 40; i++) {
      const box = boxes[i];
      if (!visibleRect(box)) continue;
      const cand = box.querySelectorAll(
        'button,a[href],input,[role="button"],[tabindex],div,span');
      for (let j = 0; j < cand.length && j < 200; j++) {
        const e = cand[j];
        // Contrôles bon marché d'abord, style calculé en dernier :
        // seuls les candidats dont le texte matche paient visibleRect.
        // Un conteneur porte le texte de ses enfants : garder la feuille.
        if (e.children && e.children.length > 0 &&
            e.tagName !== "BUTTON" && e.tagName !== "A") continue;
        const text = cookieText(e);
        if (!text || text.length > 40) continue;
        let bucket = null;
        if (RE_REFUSE.test(text)) bucket = refuse;
        else if (RE_CLOSE.test(text)) bucket = close;
        else if (RE_ACCEPT.test(text)) bucket = accept;
        if (!bucket) continue;
        if (!visibleRect(e)) continue;
        bucket.push(e);
      }
    }
    cookiePriority = refuse.concat(close, accept);
    for (const e of cookiePriority) cookieSet.add(e);
    if (!cookiePriority.length) { cookieHandled = false; cookieReported = false; }
    return cookiePriority;
  }
  function maybeReportCookie() {
    if (cookieReported || !cookiePriority.length) return;
    const first = cookiePriority[0];
    const r = first.getBoundingClientRect();
    if (!inViewportRect(r)) return;
    cookieReported = true;
    report("cookie", { count: cookiePriority.length, label: labelOf(first) });
  }
  // Les bandeaux arrivent souvent après le chargement : observation
  // bornée dans le temps, débouncée, pour ne pas peser sur le CPU.
  // Un MutationObserver sur tout le sous-arbre met en file un
  // enregistrement par mutation du site : sur une page très animée,
  // on coupe dès le bandeau trouvé et signalé, on ignore nos propres
  // mutations (cadre de sélection, style cosmétique) et on ne scanne
  // pas page cachée (le scan borné de collect() reprendra au retour).
  let cookieTimer = null;
  const cookieObserver = new MutationObserver(records => {
    let own = true;
    for (const rec of records) {
      for (const n of rec.addedNodes)
        if (n !== overlay && n.id !== "__midori_dpad_cosmetic") own = false;
      for (const n of rec.removedNodes)
        if (n !== overlay && n.id !== "__midori_dpad_cosmetic") own = false;
    }
    if (own || cookieTimer) return;
    cookieTimer = setTimeout(() => {
      cookieTimer = null;
      if (document.hidden) return;
      findCookieButtons(true);
      maybeReportCookie();
      if (cookieReported) cookieObserver.disconnect();
    }, 1500);
  });
  try {
    cookieObserver.observe(document.documentElement,
      { childList: true, subtree: true });
    setTimeout(() => cookieObserver.disconnect(), 45000);
  } catch (e) {}

  // --- Collecte de tous les éléments actionnables, fraîche à chaque touche ---
  const ACTIONABLE =
    'a[href],button,input,select,textarea,summary,label[for],' +
    '[role="button"],[role="link"],[role="checkbox"],[role="radio"],' +
    '[role="switch"],[role="tab"],[role="menuitem"],[role="option"],' +
    '[tabindex],[onclick],[contenteditable="true"],[contenteditable=""],' +
    '[style*="cursor: pointer"],[style*="cursor:pointer"],' +
    'iframe[src*="recaptcha"],iframe[title*="reCAPTCHA" i]';
  // Rectangles réutilisés par move() : collect() les calcule déjà pour
  // le test de visibilité, les redemander ensuite allouait un DOMRect
  // par élément et par flèche (jusqu'à 1500) plus une Map complète.
  function collectWithRects() {
    findCookieButtons(false);
    const nodes = document.querySelectorAll(ACTIONABLE);
    const out = [];
    const rects = [];
    const seen = new Set();
    // Borné des deux côtés : éléments retenus (1500) et éléments
    // examinés (8000). Sans la seconde borne, une page avec des
    // dizaines de milliers d'éléments cachés payait un style calculé
    // par élément à chaque flèche, le plafond de sortie jamais atteint.
    for (let i = 0; i < nodes.length && i < 8000 && out.length < 1500; i++) {
      const e = nodes[i];
      if (seen.has(e) || e === overlay) continue;
      if (e.getAttribute && e.getAttribute("tabindex") === "-1" &&
          e.tagName !== "A" && e.tagName !== "BUTTON" &&
          !cookieSet.has(e)) continue;
      const r = visibleRect(e);
      if (!r) continue;
      seen.add(e);
      out.push(e);
      rects.push(r);
    }
    // Boutons cookies en div/span : ajoutés même hors sélecteur.
    for (const e of cookiePriority) {
      if (seen.has(e) || out.length >= 1500) continue;
      const r = visibleRect(e);
      if (!r) continue;
      seen.add(e);
      out.push(e);
      rects.push(r);
    }
    return { els: out, rects: rects };
  }
  function collect() {
    return collectWithRects().els;
  }

  function isEditable(e) {
    return !!e && (e.tagName === "TEXTAREA" || e.tagName === "SELECT" ||
      e.isContentEditable ||
      (e.tagName === "INPUT" && ["text","search","email","password","tel",
        "url","number"].indexOf(e.type) >= 0));
  }
  // Saisie dans un champ : l'app ne doit pas voler les touches 1..9.
  // État dédupliqué : select() donne le focus à chaque flèche, sans
  // dédup chaque appui envoyait un message focus en plus du selected.
  // Au retour au premier plan on resignale sans dédup : l'app a pu
  // réinitialiser son état en changeant d'onglet pendant ce temps.
  let lastEditable = false;
  function reportFocus(editable, force) {
    if (!force && editable === lastEditable) return;
    lastEditable = editable;
    report("focus", { editable: editable });
  }
  document.addEventListener("focusin", e => {
    reportFocus(isEditable(e.target), false);
  }, true);
  document.addEventListener("focusout", () => {
    reportFocus(false, false);
  }, true);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden)
      reportFocus(isEditable(document.activeElement), true);
  });
  function select(e) {
    selected = e;
    const editable = isEditable(e);
    if (!editable) {
      try { e.focus({ preventScroll: true }); } catch (err) {}
    }
    try { e.scrollIntoView({ block: "center", inline: "nearest" }); } catch (err) {}
    placeOverlay();
    report("selected", { label: labelOf(e), kind: kindOf(e), editable: editable });
    // Repositionnement après défilement : le listener scroll (rAF
    // dédupliqué) suit un scroll animé image par image, un seul timer
    // tardif suffit pour un décalage de mise en page sans scroll.
    schedulePlace();
    setTimeout(placeOverlay, 200);
  }

  // --- Navigation spatiale : élément le plus proche dans la direction ---
  function move(dir) {
    const collected = collectWithRects();
    const els = collected.els;
    const rects = collected.rects;
    report("links", { count: els.length, cookies: cookiePriority.length });
    if (!els.length) { selected = null; placeOverlay(); report("noLinks"); return; }

    // Première flèche sur un bandeau cookies visible : on propose
    // Refuser (ou Fermer, sinon Accepter), sans jamais cliquer.
    if (!cookieHandled && cookiePriority.length) {
      const target = cookiePriority.find(e => {
        const r = e.getBoundingClientRect();
        return inViewportRect(r);
      });
      if (target) {
        cookieHandled = true;
        select(target);
        return;
      }
    }

    const selIndex = selected ? els.indexOf(selected) : -1;
    if (selIndex < 0) {
      // Premier/dernier visible dans l'ordre du document, en un passage.
      let firstVisible = null, lastVisible = null;
      for (let i = 0; i < els.length; i++) {
        if (inViewportRect(rects[i])) {
          if (!firstVisible) firstVisible = els[i];
          lastVisible = els[i];
        }
      }
      if (dir === "left" || dir === "up")
        select(lastVisible || els[els.length - 1]);
      else
        select(firstVisible || els[0]);
      return;
    }

    const cur = rects[selIndex];
    const cx = cur.left + cur.width / 2, cy = cur.top + cur.height / 2;
    let best = null, bestScore = Infinity;
    for (let i = 0; i < els.length; i++) {
      const e = els[i];
      if (e === selected) continue;
      const r = rects[i];
      const ex = r.left + r.width / 2, ey = r.top + r.height / 2;
      const dx = ex - cx, dy = ey - cy;
      let primary, secondary;
      if (dir === "right") { primary = dx; secondary = Math.abs(dy); }
      else if (dir === "left") { primary = -dx; secondary = Math.abs(dy); }
      else if (dir === "down") { primary = dy; secondary = Math.abs(dx); }
      else { primary = -dy; secondary = Math.abs(dx); }
      if (primary <= 2) continue;
      // Distance dans la direction + fort malus d'écart latéral :
      // on reste dans la même colonne/rangée quand c'est possible.
      let score = primary + secondary * 3;
      // Bonus si les rectangles se recouvrent sur l'axe secondaire.
      const overlap = (dir === "left" || dir === "right")
        ? Math.min(cur.bottom, r.bottom) - Math.max(cur.top, r.top)
        : Math.min(cur.right, r.right) - Math.max(cur.left, r.left);
      if (overlap > 0) score -= Math.min(overlap, 60);
      if (score < bestScore) { bestScore = score; best = e; }
    }
    if (best) { select(best); return; }

    // Rien dans cette direction : haut/bas défilent la page (lecture),
    // gauche/droite bouclent dans l'ordre du document (ancien mode).
    if (dir === "up" || dir === "down") {
      report("edge", { dir: dir });
      return;
    }
    const idx = els.indexOf(selected);
    const step = dir === "right" ? 1 : -1;
    select(els[(idx + step + els.length) % els.length]);
  }

  function click() {
    if (!selected || !selected.isConnected) { report("noSelection"); return; }
    const e = selected;
    const o = ensureOverlay();
    placeOverlay();
    o.style.borderColor = "#ffcc00";
    o.style.background = "rgba(255,204,0,0.55)";
    setTimeout(() => {
      if (selected !== e || !e.isConnected) { placeOverlay(); return; }
      o.style.borderColor = "#00c853";
      o.style.background = "rgba(0,200,83,0.45)";
      // CAPTCHA Google : les tuiles vivent dans une iframe cross-origin,
      // inaccessible ici. On peut seulement donner le focus au cadre ;
      // aucun contournement ni résolution automatique.
      if (e.tagName === "IFRAME") {
        try { e.focus(); } catch (err) {}
        report("captcha");
        return;
      }
      const textInput = e.tagName === "TEXTAREA" || e.isContentEditable ||
        (e.tagName === "INPUT" && ["text","search","email","password",
          "tel","url","number"].indexOf(e.type) >= 0);
      if (textInput || e.tagName === "SELECT") {
        try { e.focus(); } catch (err) {}
        if (e.tagName === "SELECT") e.click();
        return;
      }
      // Lien, bouton, case, radio, tuile : clic réel.
      e.click();
    }, 180);
  }

  // OK tenu : menu du lien sélectionné (ou de son ancêtre lien).
  function context() {
    let e = selected;
    if (e && e.tagName !== "A" && e.closest) e = e.closest("a[href]");
    if (!e || !e.href || !/^https?:\/\//i.test(e.href)) {
      report("noContext");
      return;
    }
    report("context", { url: e.href.slice(0, 4096), label: labelOf(e) });
  }

  function cosmetic() {
    if (cosmeticDone) return;
    cosmeticDone = true;
    const s = document.createElement("style");
    s.id = "__midori_dpad_cosmetic";
    // Volontairement aucun sélecteur cookie/consent : masquer un bandeau
    // sans répondre bloque le site et empêche de le fermer proprement.
    s.textContent = '[class*="ad-banner"],[id*="ad-banner"],[class*="adsbygoogle"],' +
      'ins.adsbygoogle,[class*="taboola"],[id*="taboola"],[class*="outbrain"],' +
      'iframe[src*="doubleclick"],iframe[src*="googlesyndication"]' +
      '{display:none!important}';
    (document.head || document.documentElement).appendChild(s);
  }

  function handle(msg) {
    reconnectDelay = 1000;
    if (!msg || !msg.action) return;
    if (typeof msg.seq === "number") {
      if (msg.seq === lastSeq) return;
      lastSeq = msg.seq;
    }
    if (msg.action === "move") {
      // Compatibilité ancien protocole dir numérique.
      const dir = typeof msg.dir === "string" ? msg.dir
        : (msg.dir < 0 ? "left" : "right");
      move(dir);
    }
    else if (msg.action === "click") click();
    else if (msg.action === "context") context();
    else if (msg.action === "cosmetic") cosmetic();
  }
})();
