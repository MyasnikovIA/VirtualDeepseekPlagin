// content/50-sse.js
// Инициализация всего content script:
//   • два SSE-соединения (main + plugin)
//   • буферизация команд из MAIN world до готовности injected.js
//   • регистрация в background.js (chrome.tabs)
//   • периодический register_tab в background
//   • переподключение при смене адреса (__ds_reconnect_all__)
//
// ─── ИЗМЕНЕНИЕ (v1.9.0) ─────────────────────────────────────────
//  1) Первое подключение SSE — ТОЛЬКО после NS.settingsReady
//     (не долбимся на дефолтный 11434, если в настройках другой адрес).
//
//  2) При __ds_reconnect_all__ (эмитится из 00-core.js при изменении
//     chrome.storage.local.mainServer / pluginServer):
//       • закрываем оба EventSource;
//       • сбрасываем таймеры переподключения;
//       • переподключаемся на актуальные NS.SERVER / NS.PLUGIN_SERVER.
// ────────────────────────────────────────────────────────────────
(function () {
  "use strict";

  const NS = window.__DS_CONTENT__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;
  const EVT_EXEC  = NS.EVT_EXEC;
  const EVT_READY = NS.EVT_READY;

  // ============================================================
  //  буфер команд: pending до EVT_READY из MAIN world
  // ============================================================
  let ready = false;
  const pendingCmds = [];

  function flushPending() {
    ready = true;
    while (pendingCmds.length) NS.dispatchToMain(pendingCmds.shift());
  }

  NS.dispatchToMain = function (data) {
    try {
      window.dispatchEvent(new CustomEvent(EVT_EXEC, { detail: data }));
    } catch (_) {}
  };

  NS.isContentReady = function () { return ready; };

  window.addEventListener(EVT_READY, flushPending);
  // Fallback: если MAIN world не прислал EVT_READY за 1 секунду — считаем готовым
  setTimeout(function () { if (!ready) flushPending(); }, 1000);

  // ============================================================
  //  регистрация в background.js (chrome.tabs) — не зависит от серверов
  // ============================================================
  function registerWithBackground() {
    if (NS.DS_HOST !== location.hostname) return;
    try {
      chrome.runtime.sendMessage(
          { type: "register_tab", tabId: NS.TAB_ID },
          function (_resp) { /* ignore */ }
      );
    } catch (_) {}
  }

  registerWithBackground();
  setInterval(registerWithBackground, 30000);

  // ============================================================
  //  MAIN SSE
  // ============================================================
  let es = null;
  let reconnectTimer = null;

  function scheduleReconnect() {
    if (reconnectTimer) return;
    reconnectTimer = setTimeout(function () {
      reconnectTimer = null;
      connectSSE();
    }, NS.RECONNECT_MS);
  }

  function cancelReconnectTimer() {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
  }

  function registerTabMain() {
    NS.postLog("hello", JSON.stringify({
      url: location.href,
      ua:  navigator.userAgent
    }));
    NS.dispatchToMain({ type: "getState" });
    setTimeout(function () {
      if (NS.reportModes) NS.reportModes(true);
    }, 500);
    // Регистрация на plugin-сервере. Если plugin SSE переподключается
    // из-за смены адреса — она тоже сработает в 10-plugin.js через
    // __ds_reconnect_all__. Дублирование безвредно (pluginRegister идемпотентна).
    if (NS.pluginRegister) NS.pluginRegister();
  }

  function connectSSE() {
    if (NS.DS_HOST !== location.hostname) return;

    // Закрываем предыдущее соединение, если было
    if (es) {
      try { es.close(); } catch (_) {}
      es = null;
    }
    cancelReconnectTimer();

    try {
      es = new EventSource(NS.SERVER + "/events?tabId=" + encodeURIComponent(NS.TAB_ID));
    } catch (_) {
      scheduleReconnect();
      return;
    }

    es.onopen = function () {
      console.info(TAG + " EventSource connected, tabId=" + NS.TAB_ID
          + ", server=" + NS.SERVER);
      registerTabMain();
    };

    es.onerror = function () {
      try { es.close(); } catch (_) {}
      es = null;
      scheduleReconnect();
    };

    es.onmessage = function (e) {
      let data = e.data;
      try { data = JSON.parse(data); } catch (_) {}

      // Команды управления вкладками обрабатываем локально
      if (data && typeof data === "object" && (
          data.type === "openTab" ||
          data.type === "closeTab" ||
          data.type === "closeAllTabs"
      )) {
        NS.handleTabCommand(data);
        return;
      }

      // Все остальные — в MAIN world (send / setText / eval / newChat / …)
      if (!ready) { pendingCmds.push(data); return; }
      NS.dispatchToMain(data);
    };
  }

  // ============================================================
  //  PLUGIN SSE
  // ============================================================
  let esPlugin = null;
  let pluginReconnectTimer = null;

  function schedulePluginReconnect() {
    if (pluginReconnectTimer) return;
    pluginReconnectTimer = setTimeout(function () {
      pluginReconnectTimer = null;
      connectPluginSSE();
    }, NS.RECONNECT_MS);
  }

  function cancelPluginReconnectTimer() {
    if (pluginReconnectTimer) {
      clearTimeout(pluginReconnectTimer);
      pluginReconnectTimer = null;
    }
  }

  function connectPluginSSE() {
    if (NS.DS_HOST !== location.hostname) return;

    if (esPlugin) {
      try { esPlugin.close(); } catch (_) {}
      esPlugin = null;
    }
    cancelPluginReconnectTimer();

    try {
      esPlugin = new EventSource(
          NS.PLUGIN_SERVER + "/api/plugin/events?tabId="
          + encodeURIComponent(NS.TAB_ID));
    } catch (_) {
      schedulePluginReconnect();
      return;
    }

    esPlugin.onopen = function () {
      console.info(TAG + " plugin SSE connected to " + NS.PLUGIN_SERVER);
      if (!NS.isRegisterOk() && NS.pluginRegister) {
        NS.pluginRegister();
      }
    };

    esPlugin.onerror = function () {
      try { esPlugin.close(); } catch (_) {}
      esPlugin = null;
      schedulePluginReconnect();
    };

    esPlugin.onmessage = function (e) {
      let data = e.data;
      try { data = JSON.parse(data); } catch (_) { return; }
      if (!data || typeof data !== "object") return;

      switch (data.type) {
        case "account-updated":
          console.info(TAG + " account-updated (reason=" + data.reason + "):", data);
          break;
        case "account-deleted":
          console.warn(TAG + " account-deleted:", data.accountId);
          break;
        default:
          console.info(TAG + " plugin event:", data);
      }
    };
  }

  // ============================================================
  //  РЕАКЦИЯ НА СМЕНУ АДРЕСА
  // ============================================================
  window.addEventListener("__ds_reconnect_all__", function () {
    console.info(TAG + " reconnect event: переподключаем SSE"
        + " (main=" + NS.SERVER + ", plugin=" + NS.PLUGIN_SERVER + ")");

    // Закрываем оба соединения и отменяем таймеры
    cancelReconnectTimer();
    cancelPluginReconnectTimer();

    if (es) { try { es.close(); } catch (_) {} es = null; }
    if (esPlugin) { try { esPlugin.close(); } catch (_) {} esPlugin = null; }

    // Переподключаемся на актуальные адреса
    connectSSE();
    connectPluginSSE();
  });

  // ============================================================
  //  Старт: ждём settingsReady
  // ============================================================
  NS.settingsReady.then(function () {
    connectSSE();
    connectPluginSSE();

    console.info(TAG + " listener installed, tabId=" + NS.TAB_ID
        + ", main=" + NS.SERVER
        + ", plugin=" + NS.PLUGIN_SERVER
        + ", version=" + NS.PLUGIN_VERSION);
  });

})();