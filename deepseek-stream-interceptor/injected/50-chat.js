// injected/50-chat.js
// Высокоуровневые команды чата:
//   sendToDeepSeek / sendWithAttached / newChat
//   stopGeneration / resumeGeneration
//   watcher кнопки «Продолжить»
// Загружается ПОСЛЕ 40-input.js.
(function () {
  "use strict";

  const NS = window.__DS_INJ__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;
  const sleep = NS.sleep;
  const clickWithMouse = NS.clickWithMouse;

  // ============================================================
  //  продолжение генерации: watcher кнопки «Continue / Продолжить»
  // ============================================================
  const STOP_PATH_MARKER = "M2 4.88C2 3.68009";
  const CONTINUE_TEXT = /^(Continue|Продолжить|Продолжить генерацию)$/i;

  let stopRequested = false;
  let continueClickTimer = null;
  let lastContinueClickAt = 0;
  let lastContinueEl = null;

  function findContinueButton() {
    const spans = document.querySelectorAll("span.ds-button__content");
    for (let i = 0; i < spans.length; i++) {
      const span = spans[i];
      const text = (span.textContent || "").trim();
      if (!CONTINUE_TEXT.test(text)) continue;
      const btn = span.closest('[role="button"]') || span.closest("button")
          || span.closest(".ds-button") || span.parentElement;
      if (!btn) continue;
      if (btn.disabled || btn.getAttribute("aria-disabled") === "true") continue;
      const rect = btn.getBoundingClientRect();
      if (rect.width === 0 && rect.height === 0) continue;
      return btn;
    }
    return null;
  }

  function clickContinueIfPresent() {
    if (stopRequested) return false;
    const btn = findContinueButton();
    if (!btn) return false;
    const now = Date.now();
    if (btn === lastContinueEl && now - lastContinueClickAt < 700) return false;
    lastContinueEl = btn;
    lastContinueClickAt = now;
    try { clickWithMouse(btn); } catch (_) {}
    return true;
  }

  function scheduleContinueCheck() {
    if (continueClickTimer) return;
    continueClickTimer = setTimeout(function () {
      continueClickTimer = null;
      clickContinueIfPresent();
    }, 50);
  }

  function setupContinueWatcher() {
    scheduleContinueCheck();
    const root = document.documentElement || document;
    if (!root) return;
    try {
      const observer = new MutationObserver(function () { scheduleContinueCheck(); });
      observer.observe(root, { childList: true, subtree: true, characterData: true });
    } catch (_) {}
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", scheduleContinueCheck, { once: true });
    }
    setInterval(scheduleContinueCheck, 2000);
  }

  // ============================================================
  //  стоп / продолжение
  // ============================================================
  function findStopButton() {
    const paths = document.querySelectorAll("svg path");
    for (let i = 0; i < paths.length; i++) {
      const p = paths[i];
      const d = p.getAttribute("d") || "";
      if (d.indexOf(STOP_PATH_MARKER) >= 0) {
        return p.closest('[role="button"]') || p.closest("button") || p.parentElement;
      }
    }
    return null;
  }

  async function stopGeneration() {
    const btn = findStopButton();
    if (!btn) throw new Error("[DS] Кнопка 'Стоп' не найдена");
    stopRequested = true;
    clickWithMouse(btn);
    return true;
  }

  async function resumeGeneration() {
    stopRequested = false;
    const btn = findContinueButton();
    if (!btn) {
      const start = Date.now();
      while (Date.now() - start < 3000) {
        await sleep(100);
        const b = findContinueButton();
        if (b) {
          lastContinueEl = b;
          lastContinueClickAt = Date.now();
          clickWithMouse(b);
          return true;
        }
      }
      throw new Error("[DS] Кнопка 'Продолжить' не найдена");
    }
    lastContinueEl = btn;
    lastContinueClickAt = Date.now();
    clickWithMouse(btn);
    return true;
  }

  // ============================================================
  //  отправка: sendToDeepSeek / sendWithAttached
  // ============================================================
  async function sendToDeepSeek(text, files, opts) {
    stopRequested = false;
    opts = opts || {};

    // Разбираем маркеры <!--DSFILE:...--> и склеиваем с files[]
    const parsed = NS.extractFileMarkers(text || "");
    const cleanText = parsed.cleanText;
    const markerFiles = parsed.files;
    const allFiles = [];
    if (Array.isArray(files)) {
      for (let i = 0; i < files.length; i++) allFiles.push(files[i]);
    }
    if (markerFiles.length) {
      for (let i = 0; i < markerFiles.length; i++) allFiles.push(markerFiles[i]);
    }

    const useClipboard = !!opts.clipboard;
    const skipAttach   = !!opts.skipAttach;
    const strict       = !!opts.strict;

    if (cleanText) {
      const textOk = skipAttach ? await NS.appendText(cleanText) : await NS.setText(cleanText);
      if (!textOk) throw new Error("[DS] Не удалось вставить текст в поле ввода");
    }

    if (allFiles.length > 0 && !skipAttach) {
      let attachOk = true;
      if (useClipboard) {
        attachOk = await NS.clipboardAttach(allFiles);
      } else {
        attachOk = await NS.attachFiles(allFiles);
      }

      if (!attachOk) {
        await NS.detachFiles().catch(function () {});
        if (cleanText) await NS.setText(cleanText);
        if (strict) throw new Error("[DS] Файлы не прикрепились (" + allFiles.length + " шт) — отправка отменена");
      }
    }

    const sent = await NS.clickSend();
    if (!sent) {
      await NS.detachFiles().catch(function () {});
      throw new Error("[DS] Не удалось нажать кнопку отправки");
    }
    return true;
  }

  async function sendWithAttached(text) {
    stopRequested = false;
    const parsed = NS.extractFileMarkers(text || "");
    if (parsed.cleanText) await NS.appendText(parsed.cleanText);
    const sent = await NS.clickSend();
    if (!sent) throw new Error("[DS] Не удалось нажать кнопку отправки");
    return true;
  }

  // ============================================================
  //  новый чат
  // ============================================================
  async function newChat() {
    let plusBtn = null;
    const plusStart = Date.now();
    while (Date.now() - plusStart < 10000) {
      const paths = document.querySelectorAll("svg path");
      for (let i = 0; i < paths.length; i++) {
        const d = paths[i].getAttribute("d") || "";
        if (d.indexOf("M9.67272 0.522841") >= 0) {
          plusBtn = paths[i].closest('[role="button"]') || paths[i].closest("button");
          if (plusBtn) break;
        }
      }
      if (plusBtn) break;
      await sleep(100);
    }
    if (!plusBtn) throw new Error("[DS] Кнопка '+' не найдена");
    clickWithMouse(plusBtn);
    await sleep(1000);

    let newChatBtn = null;
    const chatStart = Date.now();
    while (Date.now() - chatStart < 3000) {
      const candidates = document.querySelectorAll('div[tabindex="0"], [role="button"]');
      for (let i = 0; i < candidates.length; i++) {
        const el = candidates[i];
        const spans = el.querySelectorAll("span");
        for (let j = 0; j < spans.length; j++) {
          const t = (spans[j].textContent || "").trim();
          if (t === "Новый чат" || t === "New chat" || /^New chat$/i.test(t)) {
            newChatBtn = el; break;
          }
        }
        if (newChatBtn) break;
      }
      if (!newChatBtn) {
        const paths = document.querySelectorAll("svg path");
        for (let i = 0; i < paths.length; i++) {
          const d = paths[i].getAttribute("d") || "";
          if (d.indexOf("M8 0.599609") === 0) {
            newChatBtn = paths[i].closest('[tabindex="0"]') || paths[i].closest('[role="button"]');
            if (newChatBtn) break;
          }
        }
      }
      if (newChatBtn) break;
      await sleep(100);
    }
    if (!newChatBtn) throw new Error("[DS] Пункт 'Новый чат' не найден");
    clickWithMouse(newChatBtn);
    await sleep(2000);
    // Сбрасываем флаг token-limit — новый чат = новый лимит
    try { if (NS.resetTokenLimitFlag) NS.resetTokenLimitFlag(); } catch (_) {}
    return true;
  }

  // ============================================================
  //  экспорт в namespace
  // ============================================================
  NS.sendToDeepSeek = sendToDeepSeek;
  NS.sendWithAttached = sendWithAttached;
  NS.newChat = newChat;
  NS.stopGeneration = stopGeneration;
  NS.resumeGeneration = resumeGeneration;

  // watcher «Продолжить» включаем сразу — он не мешает и работает в фоне
  setupContinueWatcher();

  console.info(TAG + " chat module loaded");
})();