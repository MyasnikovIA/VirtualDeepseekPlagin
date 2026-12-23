// injected/60-modes.js
// Переключатели режимов DeepSeek:
//   - «Глубокое мышление» / «Deep Think» / R1
//   - «Умный поиск» / Search
// Загружается ПОСЛЕ 50-chat.js.
(function () {
  "use strict";

  const NS = window.__DS_INJ__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;
  const sleep = NS.sleep;
  const clickWithMouse = NS.clickWithMouse;

  // ============================================================
  //  «Глубокое мышление»
  // ============================================================
  function findThinkingToggle() {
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

  async function enableThinking() {
    const toggle = await NS.waitForElement("[aria-pressed]", 3000)
        .then(function () { return findThinkingToggle(); });
    if (!toggle) throw new Error("[DS] Переключатель 'Глубокое мышление' не найден");
    if (toggle.getAttribute("aria-pressed") === "true") return true;
    clickWithMouse(toggle);
    await sleep(500);
    if (toggle.getAttribute("aria-pressed") !== "true") {
      throw new Error("[DS] Не удалось включить режим размышления");
    }
    return true;
  }

  async function disableThinking() {
    const toggle = await NS.waitForElement("[aria-pressed]", 3000)
        .then(function () { return findThinkingToggle(); });
    if (!toggle) throw new Error("[DS] Переключатель 'Глубокое мышление' не найден");
    if (toggle.getAttribute("aria-pressed") !== "true") return true;
    clickWithMouse(toggle);
    await sleep(500);
    if (toggle.getAttribute("aria-pressed") === "true") {
      throw new Error("[DS] Не удалось выключить режим размышления");
    }
    return true;
  }

  // ============================================================
  //  «Умный поиск»
  // ============================================================
  function findSmartSearchToggle() {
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
      let hasSearchHandle = false, isThinking = false;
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

  async function waitForSmartSearchToggle(timeout) {
    timeout = timeout || 5000;
    const start = Date.now();
    while (Date.now() - start < timeout) {
      const t = findSmartSearchToggle();
      if (t) return t;
      await sleep(100);
    }
    return null;
  }

  async function enableSmartSearch() {
    const toggle = await waitForSmartSearchToggle();
    if (!toggle) throw new Error("[DS] Переключатель 'Умный поиск' не найден");
    if (toggle.getAttribute("aria-pressed") === "true") return true;
    clickWithMouse(toggle);
    await sleep(500);
    if (toggle.getAttribute("aria-pressed") !== "true") {
      throw new Error("[DS] Не удалось включить умный поиск");
    }
    return true;
  }

  async function disableSmartSearch() {
    const toggle = await waitForSmartSearchToggle();
    if (!toggle) throw new Error("[DS] Переключатель 'Умный поиск' не найден");
    if (toggle.getAttribute("aria-pressed") !== "true") return true;
    clickWithMouse(toggle);
    await sleep(500);
    if (toggle.getAttribute("aria-pressed") === "true") {
      throw new Error("[DS] Не удалось выключить умный поиск");
    }
    return true;
  }

  // ============================================================
  //  экспорт в namespace
  // ============================================================
  NS.findThinkingToggle = findThinkingToggle;
  NS.findSmartSearchToggle = findSmartSearchToggle;
  NS.enableThinking = enableThinking;
  NS.disableThinking = disableThinking;
  NS.enableSmartSearch = enableSmartSearch;
  NS.disableSmartSearch = disableSmartSearch;

  console.info(TAG + " modes module loaded");
})();