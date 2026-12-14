(function () {
  if (window.__dpadInstalled) return;
  window.__dpadInstalled = true;

  let selected = null;      // élément actuellement surligné
  let cosmeticDone = false;
  let lastSeq = -1;

  // --- Canal vers le background (port persistant, reconnecté si coupé) ---
  let port = null;
  let reconnectDelay = 1000;
  function connect() {
    try {
      port = browser.runtime.connect({ name: "dpad-content" });
      port.onMessage.addListener(handle);
      port.onDisconnect.addListener(() => {
        port = null;
        setTimeout(connect, reconnectDelay);
        reconnectDelay = Math.min(reconnectDelay * 2, 30000);
      });
    } catch (e) {
      port = null;
      setTimeout(connect, reconnectDelay);
      reconnectDelay = Math.min(reconnectDelay * 2, 30000);
    }
  }
  connect();
  function report(type) {
    if (port) { try { port.postMessage({ type: type }); } catch (e) {} }
  }

  // --- Surbrillance : cadre superposé impossible à rater sur petit écran ---
  // Un div fixe dessiné par-dessus la page : aucun style du site ne peut
  // l'effacer, contrairement à un outline inline sur le lien.
  let overlay = null;
  function ensureOverlay() {
    if (overlay && overlay.isConnected) return overlay;
    overlay = document.createElement("div");
    overlay.id = "__midori_dpad_highlight";
    overlay.setAttribute("style",
      "position:fixed!important;z-index:2147483647!important;" +
      "pointer-events:none!important;display:none;" +
      "border:4px solid #1db954!important;border-radius:6px!important;" +
      "background:rgba(29,185,84,0.35)!important;" +
      "box-shadow:0 0 0 2px #ffffff,0 0 14px 4px rgba(29,185,84,0.9)!important;" +
      "box-sizing:border-box!important;margin:0!important;padding:0!important;");
    (document.documentElement || document.body).appendChild(overlay);
    return overlay;
  }
  function placeOverlay() {
    if (!selected || !selected.isConnected) {
      if (overlay) overlay.style.display = "none";
      return;
    }
    const r = selected.getBoundingClientRect();
    const o = ensureOverlay();
    const rootEl = document.documentElement;
    if (rootEl && o.parentNode === rootEl && rootEl.lastChild !== o) {
      rootEl.appendChild(o);
    }
    const pad = 4;
    o.style.display = "block";
    o.style.left = (r.left - pad) + "px";
    o.style.top = (r.top - pad) + "px";
    o.style.width = (r.width + pad * 2) + "px";
    o.style.height = (r.height + pad * 2) + "px";
  }
  // Le cadre suit l'élément pendant le défilement.
  let rafPending = false;
  function schedulePlace() {
    if (rafPending || !selected) return;
    rafPending = true;
    requestAnimationFrame(() => { rafPending = false; placeOverlay(); });
  }
  window.addEventListener("scroll", schedulePlace, true);
  window.addEventListener("resize", schedulePlace, true);

  // --- Collecte des éléments actionnables, fraîche à chaque touche ---
  // (le cache 2 s de la 2.0.3 gardait des éléments périmés après
  // navigation ou défilement : fiabilité d'abord, le scan reste léger)
  function collect() {
    const nodes = document.querySelectorAll(
      'a[href],button,input,select,textarea,[onclick],[role="button"],[tabindex]');
    const out = [];
    // Borné : sur une page énorme, getComputedStyle sur des milliers
    // d'éléments à chaque touche sature le petit CPU du Keitai.
    for (let i = 0; i < nodes.length && out.length < 1500; i++) {
      const e = nodes[i];
      if (e.disabled) continue;
      if (e.tagName === "INPUT" && e.type === "hidden") continue;
      if (e.getAttribute && e.getAttribute("tabindex") === "-1" &&
          e.tagName !== "A" && e.tagName !== "BUTTON") continue;
      const r = e.getBoundingClientRect();
      if (r.width < 3 || r.height < 3) continue;
      const cs = window.getComputedStyle(e);
      if (cs.display === "none" || cs.visibility === "hidden" ||
          parseFloat(cs.opacity) === 0) continue;
      out.push(e);
    }
    return out;
  }
  function inViewport(e) {
    const r = e.getBoundingClientRect();
    return r.bottom > 0 && r.top < window.innerHeight &&
           r.right > 0 && r.left < window.innerWidth;
  }

  function select(e) {
    selected = e;
    const editable = e.tagName === "INPUT" || e.tagName === "TEXTAREA" ||
      e.tagName === "SELECT" || e.isContentEditable;
    if (!editable) {
      try { e.focus({ preventScroll: true }); } catch (err) {}
    }
    try { e.scrollIntoView({ block: "center", inline: "nearest" }); } catch (err) {}
    placeOverlay();
    // Repositionner après le défilement effectif.
    requestAnimationFrame(placeOverlay);
    setTimeout(placeOverlay, 60);
    setTimeout(placeOverlay, 200);
  }

  function move(dir) {
    const els = collect();
    if (!els.length) { selected = null; placeOverlay(); report("noLinks"); return; }
    let idx = selected ? els.indexOf(selected) : -1;
    if (idx < 0) {
      // Premier appui : premier (ou dernier) lien visible à l'écran,
      // pas un lien hors écran en début de document.
      const visible = els.filter(inViewport);
      const pool = visible.length ? visible : els;
      select(dir > 0 ? pool[0] : pool[pool.length - 1]);
      return;
    }
    idx = (idx + dir + els.length) % els.length;
    select(els[idx]);
  }

  function click() {
    if (!selected || !selected.isConnected) { report("noSelection"); return; }
    const e = selected;
    // Flash jaune bref pour montrer ce qui va être cliqué.
    const o = ensureOverlay();
    placeOverlay();
    o.style.borderColor = "#ffcc00";
    o.style.background = "rgba(255,204,0,0.55)";
    setTimeout(() => {
      if (selected !== e || !e.isConnected) { placeOverlay(); return; }
      o.style.borderColor = "#1db954";
      o.style.background = "rgba(29,185,84,0.35)";
      if (e.tagName === "INPUT" || e.tagName === "TEXTAREA" ||
          e.tagName === "SELECT") {
        try { e.focus(); } catch (err) {}
      }
      e.click();
    }, 180);
  }

  function cosmetic() {
    if (cosmeticDone) return;
    cosmeticDone = true;
    const s = document.createElement("style");
    s.textContent = '[class*="ad-banner"],[id*="ad-banner"],[class*="adsbygoogle"],' +
      'ins.adsbygoogle,[class*="taboola"],[id*="taboola"],[class*="outbrain"],' +
      '[class*="cookie-consent"],[id*="cookie-consent"],[class*="cookie-banner"],' +
      '[id*="cookie-banner"],iframe[src*="doubleclick"],iframe[src*="googlesyndication"]' +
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
    if (msg.action === "move") move(msg.dir < 0 ? -1 : 1);
    else if (msg.action === "click") click();
    else if (msg.action === "cosmetic") cosmetic();
  }
  // Repli si un message arrive par tabs.sendMessage.
  try { browser.runtime.onMessage.addListener(handle); } catch (e) {}
})();
