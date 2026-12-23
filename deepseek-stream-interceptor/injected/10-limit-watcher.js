// injected/10-limit-watcher.js
// Детектор окончания лимита токенов (баннер «Сервер занят») И блокировки аккаунта.
// Слушает DOM (MutationObserver), при обнаружении шлёт событие EVT_TOKEN_LIMIT.
// Загружается ПОСЛЕ 00-guard.js.
(function () {
  "use strict";

  const NS = window.__DS_INJ__;
  if (!NS || !NS.enabled) return;

  const EVT_TOKEN_LIMIT = "__ds_token_limit__";
  NS.EVT_TOKEN_LIMIT = EVT_TOKEN_LIMIT;

  // ----- паттерны лимитов и блокировок -----
  const LIMIT_TEXT_PATTERNS = [
    // Лимиты токенов (суточные)
    /Достигнут\s+лимит\s+использования/i,
    /Лимит\s+будет\s+восстановлен/i,
    /Сервер\s+занят/i,
    /Usage\s+limit\s+reached/i,
    /Limit\s+will\s+be\s+restored/i,
    /Server\s+is\s+busy/i,

    // Блокировка аккаунта (бан)
    /violation\s+of\s+user\s+policies/i,
    /account\s+has\s+been\s+suspended/i,
    /нарушение\s+пользовательских\s+соглашений/i,
    /аккаунт\s+заблокирован/i
  ];

  // Извлечение даты разблокировки для бана
  // "suspended until December 2, 2026 12:30" или "заблокирован до 02.12.2026 12:30"
  const SUSPENDED_UNTIL_RE =
      /(?:suspended until|заблокирован до)\s+([A-Za-z]+\s+\d{1,2},\s+\d{4}\s+\d{2}:\d{2}|\d{1,2}[./]\d{1,2}[./]\d{4}(?:\s+\d{1,2}:\d{2})?)/i;

  // Извлечение даты для обычного лимита
  const RESET_AT_RE =
      /(?:восстановлен|restored)\s+(?:on\s+)?([A-Za-z]{3}\s+\d{1,2},\s+\d{4}\s+at\s+\d{2}:\d{2}|\d{1,2}[./]\d{1,2}[./]\d{4}(?:\s+в\s+\d{1,2}:\d{2})?)/i;

  let tokenLimitSent = false;

  function isInChatHistory(node) {
    try {
      return !!(node && node.closest &&
          node.closest('[class*="chat-message"], [class*="message-item"]') &&
          !node.closest('[class*="modal"]'));
    } catch (_) { return false; }
  }

  function detectTokenLimitInNode(node) {
    if (!node || tokenLimitSent) return;

    let text = "";
    if (node.nodeType === 3)      text = node.nodeValue || "";
    else if (node.nodeType === 1) text = node.textContent || "";
    if (!text || text.length < 10) return;

    // Проверка на совпадение с паттернами
    const hasMarker = LIMIT_TEXT_PATTERNS.some(function (re) { return re.test(text); });
    if (!hasMarker) return;

    const el = node.nodeType === 1 ? node : node.parentElement;
    let isBannerOrModal = false;
    try {
      isBannerOrModal = !!(el && el.closest(
          '.ds-modal-content, .ds-modal-content__main, [class*="ds-modal"], ' +
          '[role="status"], [role="alert"], [class*="banner"], [class*="notice"], [class*="tip"], .ds-alert'));
    } catch (_) {}

    if (!isBannerOrModal && text.indexOf("Server is busy") >= 0) {
      isBannerOrModal = true;
    }
    if (!isBannerOrModal && text.indexOf("suspended") >= 0) {
      isBannerOrModal = true;
    }

    if (!isBannerOrModal) return;
    if (isInChatHistory(el)) return;

    tokenLimitSent = true;
    let resetOn = "";

    // 1. Пытаемся найти дату бана
    let m = text.match(SUSPENDED_UNTIL_RE);
    if (m) {
      resetOn = m[1];
      console.warn(NS.TAG + " ❌ АККАУНТ ЗАБЛОКИРОВАН (suspended detected):",
          text.trim().slice(0, 100), "| until =", resetOn || "?");
    } else {
      // 2. Пытаемся найти дату лимита
      m = text.match(RESET_AT_RE);
      if (m) resetOn = m[1];
      console.warn(NS.TAG + " ❌ ЛИМИТ ИСЧЕРПАН (token-limit detected):",
          text.trim().slice(0, 100), "| resetOn =", resetOn || "?");
    }

    try {
      window.dispatchEvent(new CustomEvent(EVT_TOKEN_LIMIT, {
        detail: { resetOn: resetOn, text: text.trim() }
      }));
    } catch (_) {}
  }

  function installTokenLimitWatcher() {
    try {
      const obs = new MutationObserver(function (mutations) {
        for (let i = 0; i < mutations.length; i++) {
          const m = mutations[i];
          if (m.type === "characterData" && m.target) {
            detectTokenLimitInNode(m.target);
          } else if (m.addedNodes) {
            for (let j = 0; j < m.addedNodes.length; j++) {
              detectTokenLimitInNode(m.addedNodes[j]);
            }
          }
        }
      });
      obs.observe(document.documentElement || document, {
        childList: true, subtree: true, characterData: true
      });
      setTimeout(function () {
        try { detectTokenLimitInNode(document.body); } catch (_) {}
      }, 1500);
    } catch (e) {
      console.warn(NS.TAG + " token-limit watcher failed:", e);
    }
  }

  installTokenLimitWatcher();

  NS.resetTokenLimitFlag = function () { tokenLimitSent = false; };

  console.info(NS.TAG + " limit-watcher installed");
})();