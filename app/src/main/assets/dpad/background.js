// Routage D-pad : natif (Kotlin) <-> content script de la page active.
// On ne passe plus par browser.tabs.query/sendMessage, dont les échecs
// étaient silencieux : chaque content script ouvre un port persistant,
// on garde le plus récent (page courante) et on lui relaie les touches.
let nativePort = null;
const contentPorts = new Set();
let lastContentPort = null;
let reconnectDelay = 1000; // backoff : pas de boucle 1 s si l'app est fermée
const ACTIONS = ["move", "click", "cosmetic"];
const REPORTS = ["noLinks", "noContent", "noSelection"];

function connectNative() {
  try {
    nativePort = browser.runtime.connectNative("browser");
  } catch (e) {
    nativePort = null;
    setTimeout(connectNative, reconnectDelay);
    reconnectDelay = Math.min(reconnectDelay * 2, 30000);
    return;
  }
  nativePort.onMessage.addListener((msg) => {
    reconnectDelay = 1000;
    if (!msg || ACTIONS.indexOf(msg.action) < 0) return;
    if (lastContentPort) {
      try { lastContentPort.postMessage(msg); return; } catch (e) {}
    }
    // Aucune page reliée (page interne, chargement en cours…) : prévenir
    // l'app, sauf message silencieux (cosmétique après chaque chargement,
    // qui produisait un toast parasite sur l'accueil et les pages internes).
    if (!msg.silent) {
      try { nativePort.postMessage({ type: "noContent" }); } catch (e) {}
    }
  });
  nativePort.onDisconnect.addListener(() => {
    nativePort = null;
    setTimeout(connectNative, reconnectDelay);
    reconnectDelay = Math.min(reconnectDelay * 2, 30000);
  });
}
connectNative();

browser.runtime.onConnect.addListener((port) => {
  if (port.name !== "dpad-content") return;
  // Origine : seul notre content script, sur une page http/https.
  const sender = port.sender || {};
  if (sender.id !== browser.runtime.id ||
      !/^https?:\/\//.test(sender.url || "")) {
    try { port.disconnect(); } catch (e) {}
    return;
  }
  contentPorts.add(port);
  lastContentPort = port;
  port.onMessage.addListener((msg) => {
    lastContentPort = port;
    // Retours du content script : liste blanche, rien d'autre ne remonte.
    if (nativePort && msg && REPORTS.indexOf(msg.type) >= 0) {
      try { nativePort.postMessage({ type: msg.type }); } catch (e) {}
    }
  });
  port.onDisconnect.addListener(() => {
    contentPorts.delete(port);
    if (lastContentPort === port) {
      lastContentPort = null;
      contentPorts.forEach((p) => { lastContentPort = p; });
    }
  });
});
