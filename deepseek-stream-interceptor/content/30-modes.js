// content/30-modes.js
// Чтение режимов (thinking / smartSearch) прямо из DOM на странице
// и отправка их в bridge как level="mode-state".
// Работает параллельно с тем, что injected.js сам эмитит EVT_MODE_STATE —
// этот модуль нужен как fallback для случая, когда переключатели
// меняются пользователем вручную.
// Загружается ПОСЛЕ 20-stream.js.
(function () {
  "use strict";

  const NS = window.__DS_CONTENT__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;

  // ============================================================
  //  поиск переключателей в DOM
  // ============================================================
  function findThinkingToggleInDom() {
    // 1) по тексту / title / aria-label
    let all = document.querySelectorAll("[aria-pressed]");
    for (let i = 0; i < all.length; i++) {
      const el = all[i];
      const text = (el.textContent || "").trim();
      if (/Глубокое мышление/i.test(text)
          || /Deep\s*Think/i.test(text)
          || /^R1$/i.test(text)) return el;
      const title = el.getAttribute("title") || el.getAttribute("aria-label") || "";
      if (/Глубокое мышление/i.test(title) || /Deep\s*Think/i.test(title)) return el;
    }
    // 2) fallback по SVG-path
    all = document.querySelectorAll("[aria-pressed]");
    for (let i = 0; i < all.length; i++) {
      const paths = all[i].querySelectorAll("svg path");
      for (let j = 0; j < paths.length; j++) {
        const d = paths[j].getAttribute("d") || "";
        if (d.indexOf("M8.00192 6.64454") === 0) return all[i];
      }
    }
    return null;
  }

  function findSmartSearchToggleInDom() {
    // 1) по тексту в span / title / aria-label
    let all = document.querySelectorAll("[aria-pressed]");
    for (let i = 0; i < all.length; i++) {
      const el = all[i];
      const spans = el.querySelectorAll("span");
      for (let j = 0; j < spans.length; j++) {
        if (/^(Search|Умный поиск)$/i.test((spans[j].textContent || "").trim())) return el;
      }
      const title = el.getAttribute("title") || el.getAttribute("aria-label") || "";
      if (/^(Search|Умный поиск)$/i.test(title)) return el;
    }
    // 2) fallback по SVG-path
    all = document.querySelectorAll("[aria-pressed]");
    for (let i = 0; i < all.length; i++) {
      let hasSearchHandle = false;
      let isThinking = false;
      const paths = all[i].querySelectorAll("svg path");
      for (let j = 0; j < paths.length; j++) {
        const d = paths[j].getAttribute("d") || "";
        if (d.indexOf("M1.6399999856948853,8 C1.6399999856948853,8 14.359999656677246,8 14.359999656677246,8") >= 0) {
          hasSearchHandle = true;
        }
        if (d.indexOf("M8.00192 6.64454") === 0) isThinking = true;
      }
      if (hasSearchHandle && !isThinking) return all[i];
    }
    return null;
  }

  function readModesFromDom() {
    const thinkEl  = findThinkingToggleInDom();
    const searchEl = findSmartSearchToggleInDom();
    return {
      thinking:    !!(thinkEl  && thinkEl.getAttribute("aria-pressed") === "true"),
      smartSearch: !!(searchEl && searchEl.getAttribute("aria-pressed") === "true")
    };
  }

  // ============================================================
  //  reportModes — с дедупликацией
  // ============================================================
  let __lastModeState = { thinking: null, smartSearch: null };

  NS.reportModes = function (force) {
    let m;
    try { m = readModesFromDom(); } catch (_) { return; }
    if (!force
        && m.thinking === __lastModeState.thinking
        && m.smartSearch === __lastModeState.smartSearch) {
      return;
    }
    __lastModeState = m;
    NS.postLog("mode-state", JSON.stringify(m));
  };

  // ============================================================
  //  реакция на изменения DOM
  // ============================================================
  try {
    const obs = new MutationObserver(function () { NS.reportModes(false); });
    obs.observe(document.documentElement || document, {
      childList: true, subtree: true, attributes: true,
      attributeFilter: ["aria-pressed", "class"]
    });
  } catch (_) {}

  setTimeout(function () { NS.reportModes(true); }, 1500);
  setInterval(function () { NS.reportModes(false); }, 2000);

  console.info(TAG + " modes (DOM watcher) module loaded");
})();