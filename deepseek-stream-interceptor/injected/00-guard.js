// injected/00-guard.js
// Guard + shared namespace + константы + emit-хелперы + patch console.
// Загружается ПЕРВЫМ в MAIN world.
(function () {
  "use strict";

  // Не патчим повторно, если инжект уже стоял.
  if (window.__dsStreamPatched__) return;

  // Проверяем, что мы на chat.deepseek.com.
  // (на всякий случай — обычно manifest и так ограничивает matches)
  let isDeepSeek = false;
  try {
    isDeepSeek =
        location.protocol === "https:" &&
        location.hostname === "chat.deepseek.com";
  } catch (_) { /* ignore */ }

  if (!isDeepSeek) return;

  // Отмечаем, что патч установлен — остальные модули проверяют это.
  window.__dsStreamPatched__ = true;

  // ----- shared namespace -----
  const NS = window.__DS_INJ__ = window.__DS_INJ__ || {};
  NS.enabled = true;

  // ----- константы -----
  NS.TARGET_PATH = "/api/v0/chat/completion";

  NS.CHANNEL     = "__ds_stream_chunk__";
  NS.EVT_EXEC    = "__ds_execute_cmd__";
  NS.EVT_CONSOLE = "__ds_console__";
  NS.EVT_RESULT  = "__ds_eval_result__";
  NS.EVT_READY   = "__ds_injected_ready__";

  NS.TAG = "[DS-INTERCEPT]";

  // ----- stream-id -----
  let __streamSeq = 0;
  NS.nextStreamId = function () {
    return "s" + Date.now() + "-" + (++__streamSeq) + "-" +
        Math.random().toString(36).slice(2, 8);
  };

  // ----- emit-хелперы -----
  NS.emit = function (chunk, phase, streamId) {
    try {
      window.dispatchEvent(new CustomEvent(NS.CHANNEL, {
        detail: {
          chunk: chunk,
          phase: phase || "chunk",
          streamId: streamId || ""
        }
      }));
    } catch (_) {}
  };

  NS.emitConsole = function (level, text) {
    try {
      window.dispatchEvent(new CustomEvent(NS.EVT_CONSOLE, {
        detail: { level: level, text: text }
      }));
    } catch (_) {}
  };

  NS.emitResult = function (ok, text) {
    try {
      window.dispatchEvent(new CustomEvent(NS.EVT_RESULT, {
        detail: { ok: ok, text: text }
      }));
    } catch (_) {}
  };

  // ----- safeStringify + stringifyArg (для patch console) -----
  NS.safeStringify = function (v) {
    try {
      if (v === undefined) return "undefined";
      if (v === null) return "null";
      if (typeof v === "function") return "[Function " + (v.name || "anonymous") + "]";
      if (typeof v === "object") return JSON.stringify(v);
      return String(v);
    } catch (_) { return String(v); }
  };

  function stringifyArg(a) {
    if (typeof a === "string") return a;
    if (a instanceof Error) return a.stack || a.message;
    try { return JSON.stringify(a); } catch (_) { return String(a); }
  }

  // ----- patch console (для отправки в bridge как console-error/log) -----
  const SKIP_PREFIXES = ["[DS-INTERCEPT]", "[DS] ", "[Captcha] ", "[DS-MARKER]"];
  ["log", "info", "warn", "error", "debug"].forEach(function (level) {
    const orig = console[level].bind(console);
    console[level] = function () {
      const args = Array.prototype.slice.call(arguments);
      let text = "";
      try { text = args.map(stringifyArg).join(" "); } catch (_) { text = ""; }
      if (text && text.trim() !== "") {
        const skip = SKIP_PREFIXES.some(function (p) { return text.startsWith(p); });
        if (!skip) {
          try { NS.emitConsole(level, text); } catch (_) {}
        }
      }
      return orig.apply(null, args);
    };
  });

  // ----- общие утилиты (используются другими модулями) -----
  NS.sleep = function (ms) {
    return new Promise(function (r) { setTimeout(r, ms); });
  };

  NS.waitForElement = async function (selector, timeout) {
    timeout = timeout || 10000;
    const start = Date.now();
    while (Date.now() - start < timeout) {
      const el = document.querySelector(selector);
      if (el) return el;
      await NS.sleep(100);
    }
    return null;
  };

  NS.isVisible = function (el) {
    if (!el) return false;
    if (el.offsetParent === null && el.getClientRects().length === 0) return false;
    const r = el.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) return false;
    try {
      const cs = getComputedStyle(el);
      if (cs.visibility === "hidden" || cs.display === "none") return false;
      if (parseFloat(cs.opacity) === 0) return false;
    } catch (_) {}
    if (el.getAttribute && el.getAttribute("aria-hidden") === "true") return false;
    return true;
  };

  NS.clickWithMouse = function (el) {
    if (!el) throw new Error("element is null");
    el.scrollIntoView({ block: "center", inline: "center" });
    const rect = el.getBoundingClientRect();
    const opts = {
      bubbles: true, cancelable: true, view: window,
      clientX: rect.left + rect.width / 2,
      clientY: rect.top + rect.height / 2,
      button: 0, buttons: 1
    };
    el.dispatchEvent(new MouseEvent("mousedown", opts));
    el.dispatchEvent(new MouseEvent("mouseup", opts));
    el.dispatchEvent(new MouseEvent("click", opts));
  };

  console.info(NS.TAG + " guard ready (namespace=window.__DS_INJ__)");
})();