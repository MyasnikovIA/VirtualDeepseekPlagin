// content/20-stream.js
// Приём чанков из MAIN world (CHANNEL = __ds_stream_chunk__), буферизация,
// парсинг SSE-фрагментов, отправка в bridge как level="stream" / "stream-done".
// Загружается ПОСЛЕ 10-plugin.js.
(function () {
  "use strict";

  const NS = window.__DS_CONTENT__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;

  // ============================================================
  //  буферы стримов: streamId → state
  // ============================================================
  const streams = new Map();

  function getStream(streamId) {
    let s = streams.get(streamId);
    if (!s) {
      s = {
        lastFragmentId: 0,
        currentFragmentType: null,
        buffer: "",
        bufferType: null,
        flushTimer: null
      };
      streams.set(streamId, s);
    }
    return s;
  }

  function flushStream(streamId) {
    const s = streams.get(streamId);
    if (!s || !s.buffer) return;
    const t = s.buffer;
    const type = s.bufferType || "RESPONSE";
    s.buffer = "";
    s.bufferType = null;
    NS.postLog("stream", t, streamId, type);
  }

  function scheduleFlush(streamId) {
    const s = streams.get(streamId);
    if (!s || s.flushTimer) return;
    s.flushTimer = setTimeout(function () {
      if (!s.flushTimer) return;
      s.flushTimer = null;
      flushStream(streamId);
    }, 100);
  }

  // ============================================================
  //  разбор ответа DeepSeek (фрагменты RESPONSE / THINK)
  // ============================================================
  function processFragmentBatch(frags, state) {
    const events = [];
    if (!Array.isArray(frags)) return events;
    for (let i = 0; i < frags.length; i++) {
      const frag = frags[i];
      if (!frag || typeof frag.id !== "number") continue;
      if (frag.id <= (state.lastFragmentId || 0)) continue;
      const type = frag.type || "RESPONSE";
      const content = typeof frag.content === "string" ? frag.content : "";
      if (content) events.push({ type: type, text: content });
      state.lastFragmentId = frag.id;
      state.currentFragmentType = type;
    }
    return events;
  }

  function extractEvents(obj, state) {
    const events = [];
    if (!obj) return events;

    if (obj.p === "response/status" || obj.p === "response/error") return events;
    if (obj.p === "response" && obj.o === "BATCH") return events;
    if (obj.p && (obj.p.endsWith("/elapsed_secs") || obj.p.endsWith("/references"))) return events;

    if (obj.v && typeof obj.v === "object" && !Array.isArray(obj.v) && obj.v.response) {
      return processFragmentBatch(obj.v.response.fragments, state);
    }

    if (obj.p === "response/fragments" && Array.isArray(obj.v)) {
      return processFragmentBatch(obj.v, state);
    }

    if (typeof obj.v === "string") {
      if (obj.p && !obj.p.endsWith("/content")) return events;
      if (!state.currentFragmentType) return events;
      events.push({ type: state.currentFragmentType, text: obj.v });
    }

    return events;
  }

  // ============================================================
  //  приём чанков из MAIN world
  // ============================================================
  window.addEventListener(NS.CHANNEL, function (evt) {
    const d = evt.detail || {};
    const chunk    = d.chunk    || "";
    const phase    = d.phase    || "chunk";
    const streamId = d.streamId || "";

    // ----- done -----
    if (phase === "done") {
      const s = streams.get(streamId);
      if (s) {
        if (s.flushTimer) { clearTimeout(s.flushTimer); s.flushTimer = null; }
        if (s.buffer && s.bufferType) {
          NS.postLog("stream", s.buffer, streamId, s.bufferType);
          s.buffer = "";
          s.bufferType = null;
        }
        streams.delete(streamId);
      }
      NS.postLog("stream-done", "", streamId);
      console.info(TAG + " stream finished: " + streamId);
      return;
    }

    // ----- chunk -----
    const s = getStream(streamId);
    try {
      const payload = chunk.replace(/^data:\s*/, "").trim();
      if (payload && payload !== "[DONE]") {
        const obj = JSON.parse(payload);
        const events = extractEvents(obj, s);
        for (let i = 0; i < events.length; i++) {
          const e = events[i];
          if (!e.text) continue;
          if (s.bufferType && s.bufferType !== e.type) {
            if (s.flushTimer) { clearTimeout(s.flushTimer); s.flushTimer = null; }
            flushStream(streamId);
          }
          s.bufferType = e.type;
          s.buffer += e.text;
          scheduleFlush(streamId);
        }
      }
    } catch (_) {}

    // ----- дублируем в background.js (для отладки / get_recent) -----
    try {
      chrome.runtime.sendMessage({
        type: "ds_chunk", chunk: chunk, phase: phase, streamId: streamId
      }).catch(function () {});
    } catch (_) {}
  });

  // ============================================================
  //  result / console / mode-state / token-limit из MAIN world
  // ============================================================
  window.addEventListener(NS.EVT_RESULT, function (evt) {
    const d = evt.detail || {};
    const ok   = d.ok !== undefined ? d.ok : true;
    const text = d.text || "";
    NS.postLog(ok ? "result" : "error", text);
    if (ok) setTimeout(function () {
      if (NS.reportModes) NS.reportModes(true);
    }, 200);
  });

  window.addEventListener(NS.EVT_CONSOLE, function (evt) {
    const d = evt.detail || {};
    const level = d.level || "log";
    const text  = d.text || "";
    if (!text || !text.trim()) return;
    NS.postLog(level === "error" ? "console-error" : level, text);
  });

  window.addEventListener(NS.EVT_MODE_STATE, function (evt) {
    const d = evt.detail || {};
    const thinking    = !!d.thinking;
    const smartSearch = !!d.smartSearch;
    NS.postLog("mode-state", JSON.stringify({
      thinking: thinking, smartSearch: smartSearch
    }));
  });

  window.addEventListener(NS.EVT_TOKEN_LIMIT, function (evt) {
    const d = evt.detail || {};
    const resetOn = d.resetOn || "";
    console.warn(TAG + " token limit detected, reset:", resetOn);
    NS.postLog("token-limit", resetOn);       // → 11434
    NS.pluginTokenLimit(resetOn);             // → 11435
  });

  console.info(TAG + " stream module loaded");
})();