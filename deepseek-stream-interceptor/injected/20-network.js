// injected/20-network.js
// Патчи fetch и XMLHttpRequest для перехвата SSE-потока от /api/v0/chat/completion.
// Каждый чанк эмитится в CHANNEL (см. 00-guard.js), content.js подхватывает
// и пересылает в bridge как level="stream".
// Загружается ПОСЛЕ 00-guard.js.
(function () {
  "use strict";

  const NS = window.__DS_INJ__;
  if (!NS || !NS.enabled) return;

  const TARGET_PATH = NS.TARGET_PATH;
  const TAG = NS.TAG;

  // ----- URL-хелпер -----
  function isTargetUrl(url) {
    if (!url) return false;
    try {
      const u = new URL(url, location.href);
      return u.hostname === "chat.deepseek.com" && u.pathname === TARGET_PATH;
    } catch (_) { return false; }
  }

  // ============================================================
  //  fetch patch
  // ============================================================
  const origFetch = window.fetch;
  window.fetch = async function () {
    const args = arguments;
    const req = args[0];
    const url = typeof req === "string" ? req : (req && req.url) || "";

    const response = await origFetch.apply(this, args);
    if (!isTargetUrl(url)) return response;

    let cloned;
    try { cloned = response.clone(); }
    catch (e) {
      console.warn(TAG + " clone failed:", e);
      return response;
    }

    const streamId = NS.nextStreamId();

    (async function () {
      const reader = cloned.body && cloned.body.getReader();
      if (!reader) { NS.emit("", "done", streamId); return; }
      const decoder = new TextDecoder("utf-8");
      let buffer = "";
      try {
        while (true) {
          const res = await reader.read();
          const value = res.value;
          const done  = res.done;
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          let idx;
          while ((idx = buffer.indexOf("\n\n")) !== -1) {
            const event = buffer.slice(0, idx);
            buffer = buffer.slice(idx + 2);
            const lines = event.split("\n");
            for (let i = 0; i < lines.length; i++) {
              if (lines[i].startsWith("data:")) NS.emit(lines[i], "sse", streamId);
            }
          }
        }
        if (buffer.trim()) {
          const lines = buffer.split("\n");
          for (let i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("data:")) NS.emit(lines[i], "sse", streamId);
          }
        }
      } catch (err) {
        console.warn(TAG + " stream error:", err);
      } finally {
        NS.emit("", "done", streamId);
      }
    })();

    return response;
  };

  // ============================================================
  //  XMLHttpRequest patch
  // ============================================================
  const OrigXHR = window.XMLHttpRequest;
  function PatchedXHR() {
    const xhr = new OrigXHR();
    let target = false;
    let offset = 0;
    let streamId = null;
    const origOpen = xhr.open;

    xhr.open = function (method, url) {
      const rest = Array.prototype.slice.call(arguments, 2);
      try {
        const u = new URL(url, location.href);
        target = u.hostname === "chat.deepseek.com" && u.pathname === TARGET_PATH;
        if (target) streamId = NS.nextStreamId();
      } catch (_) { target = false; streamId = null; }
      return origOpen.apply(this, [method, url].concat(rest));
    };

    xhr.addEventListener("progress", function () {
      if (!target || !streamId) return;
      if (xhr.responseType && xhr.responseType !== "text") return;
      const text = xhr.responseText || "";
      if (text.length <= offset) return;
      const fresh = text.slice(offset);
      offset = text.length;
      const lines = fresh.split("\n");
      for (let i = 0; i < lines.length; i++) {
        if (lines[i].startsWith("data:")) NS.emit(lines[i], "sse", streamId);
      }
    });

    xhr.addEventListener("loadend", function () {
      if (target && streamId) {
        NS.emit("", "done", streamId);
        streamId = null;
        target = false;
      }
    });

    return xhr;
  }
  PatchedXHR.prototype = OrigXHR.prototype;
  window.XMLHttpRequest = PatchedXHR;

  console.info(TAG + " fetch/XHR patched → " + TARGET_PATH);
})();