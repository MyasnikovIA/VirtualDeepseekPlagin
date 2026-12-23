// content/40-tabs.js
// Обработка команд управления вкладками из MAIN world:
//   openTab / closeTab / closeAllTabs
// Эти команды приходят не через EVT_EXEC, а через SSE-канал (50-sse.js),
// и пересылаются в background.js (chrome.tabs API).
// Загружается ПОСЛЕ 30-modes.js.
(function () {
  "use strict";

  const NS = window.__DS_CONTENT__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;

  // ============================================================
  //  основная функция: handleTabCommand(cmd)
  //  cmd.type ∈ { openTab, closeTab, closeAllTabs }
  // ============================================================
  NS.handleTabCommand = function (cmd) {
    if (!NS.DS_HOST || NS.DS_HOST !== location.hostname) return;
    const type = cmd && cmd.type;

    // ----- openTab -----
    if (type === "openTab") {
      const url = (cmd.url && String(cmd.url).trim()) || "https://chat.deepseek.com/";
      const active = cmd.active !== false;
      try {
        chrome.runtime.sendMessage({ type: "open_tab", url: url, active: active }, function (resp) {
          if (chrome.runtime.lastError) {
            NS.postTabOp("openTab failed: " + chrome.runtime.lastError.message);
            return;
          }
          if (resp && resp.ok) {
            NS.postTabOp("opened tab (chrome " + resp.chromeTabId + "): " + url);
          } else {
            NS.postTabOp("openTab error: " + ((resp && resp.error) || "unknown"));
          }
        });
      } catch (e) {
        NS.postTabOp("openTab exception: " + e.message);
      }
      return;
    }

    // ----- closeTab -----
    if (type === "closeTab") {
      const target = cmd.tabId || "";
      if (!target) {
        NS.postTabOp("closeTab: empty tabId");
        return;
      }
      NS.postTabOp("closing: " + target);
      try {
        chrome.runtime.sendMessage({ type: "close_tab", tabId: target }, function (resp) {
          if (chrome.runtime.lastError) return;
          if (resp && resp.ok) {
            // ok — ничего дополнительно не логируем
          } else {
            NS.postTabOp("closeTab error: " + ((resp && resp.error) || "unknown"));
          }
        });
      } catch (e) {
        NS.postTabOp("closeTab exception: " + e.message);
      }
      return;
    }

    // ----- closeAllTabs -----
    if (type === "closeAllTabs") {
      NS.postTabOp("closing all deepseek tabs...");
      try {
        chrome.runtime.sendMessage({ type: "close_all_deepseek" }, function (resp) {
          if (chrome.runtime.lastError) return;
          if (resp && resp.ok) {
            NS.postTabOp("closed " + (resp.closed || 0) + " deepseek tab(s)");
          } else {
            NS.postTabOp("closeAllTabs error: " + ((resp && resp.error) || "unknown"));
          }
        });
      } catch (e) {
        NS.postTabOp("closeAllTabs exception: " + e.message);
      }
      return;
    }
  };

  console.info(TAG + " tabs module loaded");
})();