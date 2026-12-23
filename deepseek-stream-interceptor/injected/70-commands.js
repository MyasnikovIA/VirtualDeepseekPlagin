// injected/70-commands.js
// Финальный модуль MAIN world: слушает EVT_EXEC и диспетчеризует команды,
// приходящие из content.js. Отправляет EVT_READY в конце загрузки — чтобы
// content.js знал, что все предыдущие модули (00..60) уже на месте.
// Загружается ПОСЛЕДНИМ.
(function () {
  "use strict";

  const NS = window.__DS_INJ__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;

  // ============================================================
  //  диспетчер команд
  // ============================================================
  window.addEventListener(NS.EVT_EXEC, function (evt) {
    const data = evt.detail;
    try {
      if (!data || typeof data !== "object") {
        NS.emitResult(false, "unknown command shape");
        return;
      }

      switch (data.type) {
        case "getState":
          // Игнорируем запрос состояния при старте
          return;

        case "send":
          NS.sendToDeepSeek(data.text, data.files, {
            clipboard: !!data.clipboard,
            skipAttach: !!data.skipAttach,
            strict: !!data.strict
          })
              .then(function () { NS.emitResult(true, "sent"); })
              .catch(function (e) {
                NS.emitResult(false, "send failed: " + ((e && e.message) || e));
              });
          return;

        case "sendWithAttached":
          NS.sendWithAttached(data.text || "")
              .then(function () { NS.emitResult(true, "sent-with-attached"); })
              .catch(function (e) {
                NS.emitResult(false, "sendWithAttached failed: " + ((e && e.message) || e));
              });
          return;

        case "attach":
          NS.attachFiles(data.files || [])
              .then(function (ok) {
                NS.emitResult(ok, ok ? "attached" : "attach failed");
              })
              .catch(function (e) {
                NS.emitResult(false, "attach failed: " + ((e && e.message) || e));
              });
          return;

        case "detach":
          NS.detachFiles()
              .then(function () { NS.emitResult(true, "detached"); })
              .catch(function (e) {
                NS.emitResult(false, "detach failed: " + ((e && e.message) || e));
              });
          return;

        case "clipboardAttach":
          NS.clipboardAttach(data.files || [])
              .then(function (ok) {
                NS.emitResult(ok, ok ? "clipboard-attached" : "clipboard-attach failed");
              })
              .catch(function (e) {
                NS.emitResult(false, "clipboardAttach failed: " + ((e && e.message) || e));
              });
          return;

        case "clipboardCopy":
          NS.clipboardCopy(data.files || [])
              .then(function (ok) {
                NS.emitResult(ok, ok ? "clipboard-copied" : "clipboard-copy failed");
              })
              .catch(function (e) {
                NS.emitResult(false, "clipboardCopy failed: " + ((e && e.message) || e));
              });
          return;

        case "clipboardPaste":
          NS.clipboardPaste()
              .then(function (ok) {
                NS.emitResult(ok, ok ? "clipboard-pasted" : "clipboard-paste failed");
              })
              .catch(function (e) {
                NS.emitResult(false, "clipboardPaste failed: " + ((e && e.message) || e));
              });
          return;

        case "newChat":
          NS.newChat()
              .then(function () { NS.emitResult(true, "Новый чат создан"); })
              .catch(function (e) {
                NS.emitResult(false, "newChat failed: " + ((e && e.message) || e));
              });
          return;

        case "enableThinking":
          NS.enableThinking()
              .then(function () { NS.emitResult(true, "Режим размышления включён"); })
              .catch(function (e) {
                NS.emitResult(false, "enableThinking failed: " + e.message);
              });
          return;

        case "disableThinking":
          NS.disableThinking()
              .then(function () { NS.emitResult(true, "Режим размышления выключен"); })
              .catch(function (e) {
                NS.emitResult(false, "disableThinking failed: " + e.message);
              });
          return;

        case "enableSmartSearch":
          NS.enableSmartSearch()
              .then(function () { NS.emitResult(true, "Умный поиск включён"); })
              .catch(function (e) {
                NS.emitResult(false, "enableSmartSearch failed: " + e.message);
              });
          return;

        case "disableSmartSearch":
          NS.disableSmartSearch()
              .then(function () { NS.emitResult(true, "Умный поиск выключен"); })
              .catch(function (e) {
                NS.emitResult(false, "disableSmartSearch failed: " + e.message);
              });
          return;

        case "stopGeneration":
          NS.stopGeneration()
              .then(function () { NS.emitResult(true, "Генерация остановлена"); })
              .catch(function (e) {
                NS.emitResult(false, "stopGeneration failed: " + e.message);
              });
          return;

        case "resumeGeneration":
          NS.resumeGeneration()
              .then(function () { NS.emitResult(true, "Генерация продолжена"); })
              .catch(function (e) {
                NS.emitResult(false, "resumeGeneration failed: " + e.message);
              });
          return;

        case "eval": {
          let result;
          try { result = (0, eval)(data.code); }
          catch (e) {
            NS.emitResult(false, "eval error: " + ((e && e.message) || e));
            return;
          }
          if (result && typeof result.then === "function") {
            result.then(
                function (v) { NS.emitResult(true, "→ " + NS.safeStringify(v)); },
                function (err) {
                  NS.emitResult(false, "async error: " + ((err && err.message) || err));
                });
          } else {
            NS.emitResult(true, "→ " + NS.safeStringify(result));
          }
          return;
        }

        case "cmd": {
          let result;
          try { result = (0, eval)(data.cmd); }
          catch (e) {
            NS.emitResult(false, "eval error: " + ((e && e.message) || e));
            return;
          }
          NS.emitResult(true, "→ " + NS.safeStringify(result));
          return;
        }

        default:
          NS.emitResult(false, "unknown command type: " + NS.safeStringify(data.type));
      }
    } catch (e) {
      NS.emitResult(false, "handler error: " + ((e && e.message) || e));
    }
  });

  // ============================================================
  //  сигнал «все модули MAIN world готовы»
  // ============================================================
  try {
    window.dispatchEvent(new CustomEvent(NS.EVT_READY));
  } catch (_) {}

  console.info(TAG + " commands dispatcher installed; all MAIN modules loaded");
  console.info(TAG + " split mode + clipboard mode active");
})();