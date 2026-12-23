// content/00-core.js
// Guard + shared namespace + константы + BRIDGE_INFO + postLog/pluginPost.
// Загружается ПЕРВЫМ в isolated world (content scripts).
//
// ─── ИЗМЕНЕНИЕ (v1.9.0) ─────────────────────────────────────────
//  NS.SERVER        и NS.PLUGIN_SERVER теперь читаются из chrome.storage.local
//  (то, что пользователь сохранил на options.html) с приоритетом URL-параметров
//  (?ollama=… / ?bridge=…), которые передаёт BrowserLauncher при авто-запуске.
//
//  Появился NS.settingsReady (Promise). 10-plugin.js и 50-sse.js ждут его
//  перед первой попыткой подключения, чтобы не долбиться на дефолтный
//  11434/11435, если в настройках указан другой сервер.
//
//  При изменении chrome.storage.local.mainServer / pluginServer
//  диспатчится событие window.__ds_reconnect_all__ — SSE-модули
//  переподключаются к новым адресам.
// ────────────────────────────────────────────────────────────────
(function () {
  "use strict";

  const DS_HOST = "chat.deepseek.com";
  const PLUGIN_VERSION = "1.9.0";

  function isDeepSeekPage() {
    try {
      return location.protocol === "https:" && location.hostname === DS_HOST;
    } catch (_) {
      return false;
    }
  }

  if (!isDeepSeekPage()) return;
  if (window.top !== window) return;

  // ----- shared namespace -----
  const NS = window.__DS_CONTENT__ = window.__DS_CONTENT__ || {};
  NS.enabled = true;

  // ----- константы -----
  NS.DS_HOST = DS_HOST;
  NS.PLUGIN_VERSION = PLUGIN_VERSION;
  NS.TAG = "[DS-INTERCEPT]";

  NS.CHANNEL      = "__ds_stream_chunk__";
  NS.EVT_EXEC     = "__ds_execute_cmd__";
  NS.EVT_CONSOLE  = "__ds_console__";
  NS.EVT_RESULT   = "__ds_eval_result__";
  NS.EVT_READY    = "__ds_injected_ready__";
  NS.EVT_MODE_STATE  = "__ds_mode_state__";
  NS.EVT_TOKEN_LIMIT = "__ds_token_limit__";

  NS.RECONNECT_MS = 5000;
  NS.REGISTER_RETRY_MS = 8000;

  // ============================================================
  //  Дефолтные адреса серверов
  // ============================================================
  NS.SERVER_DEFAULT        = "http://127.0.0.1:11434"; // main (bridge + ollama)
  NS.PLUGIN_SERVER_DEFAULT = "http://127.0.0.1:11435"; // plugin (register + heartbeat)

  // Будут заполнены после чтения chrome.storage.local (или URL-параметров).
  NS.SERVER        = NS.SERVER_DEFAULT;
  NS.PLUGIN_SERVER = NS.PLUGIN_SERVER_DEFAULT;

  // ============================================================
  //  TAB_ID
  // ============================================================
  NS.TAB_ID = "tab-" + (
      (typeof crypto !== "undefined" && crypto.randomUUID)
          ? crypto.randomUUID()
          : (Date.now() + "-" + Math.random().toString(36).slice(2, 10))
  );

  // ============================================================
  //  BRIDGE_INFO (только accountId / email — НЕ адреса серверов)
  // ============================================================
  const BRIDGE_INFO_KEY = "__ds_bridge_info__";
  const BRIDGE_INFO = (function () {
    const params = new URLSearchParams(location.search);
    let accountId = params.get("accountId");
    let email     = params.get("email");
    let bridge    = params.get("bridge");  // может использоваться как fallback

    if (accountId || email || bridge) {
      try {
        localStorage.setItem(BRIDGE_INFO_KEY,
            JSON.stringify({ accountId: accountId, email: email, bridge: bridge }));
      } catch (_) {}
    } else {
      try {
        const stored = localStorage.getItem(BRIDGE_INFO_KEY);
        if (stored) {
          const o = JSON.parse(stored);
          accountId = o.accountId;
          email     = o.email;
          bridge    = o.bridge;
        }
      } catch (_) {}
    }
    return {
      accountId: accountId || null,
      email:     email || null,
      bridge:    bridge || null    // ← больше НЕ дефолт; null если не задан
    };
  })();

  NS.BRIDGE_INFO    = BRIDGE_INFO;
  NS.URL_ACCOUNT_ID = BRIDGE_INFO.accountId;
  NS.URL_EMAIL      = BRIDGE_INFO.email;

  // ============================================================
  //  Приоритеты источников для NS.SERVER / NS.PLUGIN_SERVER
  // ============================================================
  (function initServerUrls() {
    const params = new URLSearchParams(location.search);

    // URL-параметры (переданы BrowserLauncher.withBridgeParams — самый высокий приоритет)
    const urlOllama = params.get("ollama");  // → main server
    const urlBridge = params.get("bridge");  // → plugin server

    if (urlOllama) {
      NS.SERVER = stripSlash(urlOllama);
      console.info(NS.TAG + " server URL from ?ollama=: " + NS.SERVER);
    }
    if (urlBridge) {
      NS.PLUGIN_SERVER = stripSlash(urlBridge);
      console.info(NS.TAG + " plugin URL from ?bridge=: " + NS.PLUGIN_SERVER);
    }

    // Также сохраняем из BRIDGE_INFO.bridge как fallback
    if (!urlBridge && BRIDGE_INFO.bridge) {
      NS.PLUGIN_SERVER = stripSlash(BRIDGE_INFO.bridge);
    }

    // Флаги: если URL-параметр задан — при чтении из storage его НЕ перезапишем
    NS._serverFromUrl       = !!urlOllama;
    NS._pluginServerFromUrl = !!urlBridge;
  })();

  function stripSlash(u) {
    return String(u || '').trim().replace(/\/+$/, '');
  }

  // ============================================================
  //  Чтение настроек из chrome.storage.local
  // ============================================================
  NS.settingsReady = new Promise(function (resolve) {
    try {
      chrome.storage.local.get(
          {
            mainServer:   NS.SERVER_DEFAULT,
            pluginServer: NS.PLUGIN_SERVER_DEFAULT
          },
          function (data) {
            if (!data) { resolve(); return; }

            // URL-параметр имеет приоритет — не перезаписываем
            if (!NS._serverFromUrl && data.mainServer) {
              NS.SERVER = stripSlash(data.mainServer);
            }
            if (!NS._pluginServerFromUrl && data.pluginServer) {
              NS.PLUGIN_SERVER = stripSlash(data.pluginServer);
            }

            console.info(NS.TAG + " settings loaded: main=" + NS.SERVER
                + ", plugin=" + NS.PLUGIN_SERVER
                + (NS._serverFromUrl       ? " (main from URL)"       : "")
                + (NS._pluginServerFromUrl ? " (plugin from URL)"     : ""));

            resolve();
          }
      );
    } catch (e) {
      console.warn(NS.TAG + " settings load failed: " + e);
      resolve();
    }
  });

  // ============================================================
  //  Реакция на изменение настроек в другой вкладке (options.html)
  // ============================================================
  try {
    chrome.storage.onChanged.addListener(function (changes, area) {
      if (area !== "local") return;

      let changed = false;

      if (changes.mainServer && !NS._serverFromUrl) {
        const next = stripSlash(changes.mainServer.newValue || NS.SERVER_DEFAULT);
        if (next !== NS.SERVER) {
          console.info(NS.TAG + " mainServer changed: " + NS.SERVER + " → " + next);
          NS.SERVER = next;
          changed = true;
        }
      }
      if (changes.pluginServer && !NS._pluginServerFromUrl) {
        const next = stripSlash(changes.pluginServer.newValue || NS.PLUGIN_SERVER_DEFAULT);
        if (next !== NS.PLUGIN_SERVER) {
          console.info(NS.TAG + " pluginServer changed: "
              + NS.PLUGIN_SERVER + " → " + next);
          NS.PLUGIN_SERVER = next;
          changed = true;
        }
      }

      if (changed) {
        // Сообщаем SSE-модулям: переподключиться к новым адресам
        try {
          window.dispatchEvent(new CustomEvent("__ds_reconnect_all__"));
        } catch (_) {}
      }
    });
  } catch (_) {}

  // ============================================================
  //  postLog (async-очередь, чтобы не потерять порядок)
  // ============================================================
  let postQueue = Promise.resolve();

  NS.postLog = function (level, text, streamId, streamType) {
    if (!isDeepSeekPage()) return postQueue;
    const payload = { level: level, text: text, tabId: NS.TAB_ID };
    if (streamId) payload.streamId = streamId;
    if (streamType) payload.streamType = streamType;
    const body = JSON.stringify(payload);

    postQueue = postQueue.then(function () {
      // Ждём готовности настроек, чтобы не долбиться на дефолтный 11434,
      // если реальный адрес другой.
      return NS.settingsReady.then(function () {
        return fetch(NS.SERVER + "/log", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: body
        }).catch(function () {});
      });
    });
    return postQueue;
  };

  // ============================================================
  //  postTabOp — tab-op через sendBeacon (если возможно)
  // ============================================================
  NS.postTabOp = function (text) {
    if (!isDeepSeekPage()) return;
    try {
      const body = JSON.stringify({ level: "tab-op", text: text, tabId: NS.TAB_ID });
      // sendBeacon — синхронный, ждать settingsReady бессмысленно.
      // Используем текущее значение NS.SERVER (обычно уже готово).
      if (navigator.sendBeacon) {
        const ok = navigator.sendBeacon(
            NS.SERVER + "/log",
            new Blob([body], { type: "application/json" })
        );
        if (ok) return;
      }
      fetch(NS.SERVER + "/log", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: body,
        keepalive: true
      }).catch(function () {});
    } catch (_) {}
  };

  // ============================================================
  //  pluginPost — обёртка над fetch к plugin-серверу
  // ============================================================
  NS.pluginPost = function (path, body) {
    if (!isDeepSeekPage()) return Promise.resolve(null);
    try {
      return NS.settingsReady.then(function () {
        return fetch(NS.PLUGIN_SERVER + path, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(body)
        });
      }).then(function (resp) {
        if (!resp || !resp.ok) return null;
        return resp.json().catch(function () { return {}; });
      }).catch(function () { return null; });
    } catch (_) { return Promise.resolve(null); }
  };

  console.info(NS.TAG + " content core loaded, tabId=" + NS.TAB_ID
      + ", version=" + PLUGIN_VERSION
      + ", main=" + NS.SERVER
      + ", plugin=" + NS.PLUGIN_SERVER);
})();