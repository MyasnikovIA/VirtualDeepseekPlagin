// content/10-plugin.js
// Регистрация вкладки на plugin-сервере, heartbeat, unregister,
// token-limit, status, sendBye (в main).
// Загружается ПОСЛЕ 00-core.js.
//
// ─── ИЗМЕНЕНИЕ (v1.9.0) ─────────────────────────────────────────
//  1) Первая регистрация происходит ТОЛЬКО после NS.settingsReady —
//     не долбимся на дефолтный 11435, если в настройках указан другой адрес.
//
//  2) Слушаем __ds_reconnect_all__ (эмитится из 00-core.js при изменении
//     chrome.storage.local.pluginServer). При смене адреса:
//       • шлём unregister на СТАРЫЙ URL (lastRegisteredUrl);
//       • сбрасываем registerOk;
//       • регистрируемся на НОВОМ (NS.PLUGIN_SERVER).
//
//  3) Слушаем также __ds_reconnect_all__ для смены mainServer — тогда
//     пере-отправляем sendBye (страховка), но регистрация не трогается.
// ────────────────────────────────────────────────────────────────
(function () {
  "use strict";

  const NS = window.__DS_CONTENT__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;

  // ============================================================
  //  состояние регистрации
  // ============================================================
  let registerOk        = false;
  let registerAttempts  = 0;
  let registerTimer     = null;

  /**
   * URL, на котором мы успешно (или хотя бы пытались) зарегистрировались
   * последний раз. Нужен, чтобы при смене PLUGIN_SERVER корректно
   * сняться со старого сервера.
   */
  let lastRegisteredUrl = null;

  NS.isRegisterOk = function () { return registerOk; };

  function scheduleRegisterRetry() {
    if (registerTimer) return;
    registerTimer = setTimeout(function () {
      registerTimer = null;
      if (!registerOk) NS.pluginRegister();
    }, NS.REGISTER_RETRY_MS);
  }

  function clearRegisterRetry() {
    if (registerTimer) {
      clearTimeout(registerTimer);
      registerTimer = null;
    }
  }

  // ============================================================
  //  register
  // ============================================================
  NS.pluginRegister = function () {
    return NS.settingsReady.then(function () {
      registerAttempts++;
      // Запоминаем, на какой адрес идём — на случай последующей смены
      const targetUrl = NS.PLUGIN_SERVER;

      return NS.pluginPost("/api/plugin/register", {
        tabId:         NS.TAB_ID,
        accountId:     NS.URL_ACCOUNT_ID,
        email:         NS.URL_EMAIL,
        url:           location.href,
        userAgent:     navigator.userAgent,
        pluginVersion: NS.PLUGIN_VERSION
      }).then(function (resp) {
        if (resp && resp.ok) {
          // Если адрес не изменился с момента отправки — фиксируем успех
          if (targetUrl === NS.PLUGIN_SERVER) {
            if (!registerOk) {
              registerOk = true;
              lastRegisteredUrl = targetUrl;
              console.info(
                  "%c" + TAG + " ✅ plugin registered on " + targetUrl +
                  " (tab=" + NS.TAB_ID + ", account=" +
                  (NS.URL_ACCOUNT_ID || "—") + ")",
                  "color:#2a7a2a;font-weight:bold"
              );
              clearRegisterRetry();
              NS.pluginHeartbeat(true);
            } else {
              console.info(TAG + " plugin register ACK (repeat) — serverAck OK");
            }
          } else {
            // Адрес сменился, пока запрос был в полёте — пере-регистрируемся
            console.info(TAG + " register ACK получен, но адрес успел смениться — "
                + "пере-регистрируемся на " + NS.PLUGIN_SERVER);
            registerOk = false;
            scheduleRegisterRetry();
          }
        } else {
          // Не смогли зарегистрироваться
          if (registerAttempts === 1 || registerAttempts % 3 === 0) {
            console.warn(
                "%c" + TAG + " ⚠ plugin register failed " +
                "(attempt " + registerAttempts + ", server=" + targetUrl + ")",
                "color:#a06000;font-weight:bold"
            );
          }
          if (registerAttempts >= 3) {
            console.error(
                "%c" + TAG + " ❌ НЕ УДАЛОСЬ ЗАРЕГИСТРИРОВАТЬСЯ НА " + targetUrl + "\n" +
                "   Проверьте:\n" +
                "     1. Запущен ли VirtualDeepseekPlagin (plugin-порт)\n" +
                "     2. Не блокирует ли брандмауэр порт\n" +
                "     3. Открыта ли эта вкладка на chat.deepseek.com\n" +
                "     4. Верный ли адрес указан в настройках расширения\n" +
                "   Плагин БУДЕТ ПЕРЕЗАПУСКАТЬ ПОПЫТКИ каждые " +
                (NS.REGISTER_RETRY_MS / 1000) + " сек.",
                "color:#b00020;font-weight:bold"
            );
          }
          registerOk = false;
          scheduleRegisterRetry();
        }
        return resp;
      });
    });
  };

  // ============================================================
  //  heartbeat
  // ============================================================
  NS.pluginHeartbeat = function (loggedIn) {
    return NS.settingsReady.then(function () {
      return NS.pluginPost("/api/plugin/heartbeat", {
        tabId:    NS.TAB_ID,
        loggedIn: !!loggedIn,
        url:      location.href
      });
    });
  };

  // ============================================================
  //  unregister (при pagehide или при смене адреса)
  // ============================================================
  /**
   * @param {string} reason
   * @param {string} [targetUrl] — по какому URL слать unregister.
   *                               По умолчанию — текущий NS.PLUGIN_SERVER.
   *                               При смене адреса передаём lastRegisteredUrl.
   */
  NS.pluginUnregister = function (reason, targetUrl) {
    if (NS.DS_HOST !== location.hostname) return;
    const url = targetUrl || NS.PLUGIN_SERVER;
    if (!url) return;

    try {
      const body = JSON.stringify({ tabId: NS.TAB_ID, reason: reason || "pagehide" });
      if (navigator.sendBeacon) {
        const ok = navigator.sendBeacon(
            url + "/api/plugin/unregister",
            new Blob([body], { type: "application/json" })
        );
        if (ok) return;
      }
    } catch (_) {}

    // Fallback — fetch (не через NS.pluginPost, потому что там используется
    // текущий NS.PLUGIN_SERVER; нам нужен явный targetUrl).
    try {
      fetch(url + "/api/plugin/unregister", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ tabId: NS.TAB_ID, reason: reason || "pagehide" }),
        keepalive: true
      }).catch(function () {});
    } catch (_) {}
  };

  // ============================================================
  //  token-limit
  // ============================================================
  NS.pluginTokenLimit = function (resetOn) {
    console.warn(TAG + " plugin server notified: token-limit (resetOn=" + resetOn + ")");
    try {
      const body = JSON.stringify({
        tabId: NS.TAB_ID,
        resetOn: resetOn || ""
      });
      if (navigator.sendBeacon) {
        const ok = navigator.sendBeacon(
            NS.PLUGIN_SERVER + "/api/plugin/token-limit",
            new Blob([body], { type: "application/json" })
        );
        if (ok) return;
      }
    } catch (_) {}
    NS.pluginPost("/api/plugin/token-limit", {
      tabId: NS.TAB_ID,
      resetOn: resetOn || ""
    });
  };

  // ============================================================
  //  status
  // ============================================================
  NS.pluginStatus = function (extra) {
    const body = Object.assign({
      tabId:     NS.TAB_ID,
      accountId: NS.URL_ACCOUNT_ID,
      email:     NS.URL_EMAIL,
      url:       location.href
    }, extra || {});
    return NS.pluginPost("/api/plugin/status", body);
  };

  // ============================================================
  //  bye (в main)
  // ============================================================
  let byeSent = false;

  NS.sendBye = function (reason) {
    if (byeSent) return;
    byeSent = true;
    try {
      const body = JSON.stringify({
        level:  "bye",
        tabId:  NS.TAB_ID,
        reason: reason || "pagehide",
        text:   reason || "pagehide"
      });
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

  window.addEventListener("pagehide", function (e) {
    const reason = (e && e.persisted) ? "pagehide-persisted" : "pagehide";
    NS.sendBye(reason);
    NS.pluginUnregister(reason, lastRegisteredUrl || NS.PLUGIN_SERVER);
  }, { capture: true });

  // ============================================================
  //  РЕАКЦИЯ НА СМЕНУ АДРЕСА (__ds_reconnect_all__)
  // ============================================================
  window.addEventListener("__ds_reconnect_all__", function () {
    console.info(TAG + " reconnect event: перерегистрация plugin");

    // 1) Если мы регистрировались на другом адресе — снимаемся со старого
    const oldUrl = lastRegisteredUrl;
    const newUrl = NS.PLUGIN_SERVER;
    if (oldUrl && oldUrl !== newUrl) {
      console.info(TAG + " смена PLUGIN_SERVER: " + oldUrl + " → " + newUrl
          + " (шлём unregister на старый)");
      NS.pluginUnregister("server-changed", oldUrl);
    }

    // 2) Сбрасываем состояние и регистрируемся заново
    registerOk = false;
    registerAttempts = 0;
    clearRegisterRetry();

    // Сбрасываем byeSent — при новой регистрации bye нужно снова разрешить
    byeSent = false;

    // 3) Регистрируемся на новом адресе
    NS.pluginRegister();
  });

  // ============================================================
  //  Начальный старт: ждём settingsReady, потом регистрируемся
  // ============================================================
  NS.settingsReady.then(function () {
    NS.pluginRegister();

    // Периодический heartbeat/перерегистрация
    setInterval(function () {
      if (registerOk) {
        NS.pluginHeartbeat(true);
      } else {
        NS.pluginRegister();
      }
    }, 25000);
  });

  console.info(TAG + " plugin module loaded (v" + NS.PLUGIN_VERSION + ")");
})();