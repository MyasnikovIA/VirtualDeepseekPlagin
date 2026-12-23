// injected/40-input.js
// Работа с полем ввода чата: поиск, вставка/дописывание текста, клик «Отправить».
// Загружается ПОСЛЕ 30-files.js.
(function () {
  "use strict";

  const NS = window.__DS_INJ__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;
  const sleep = NS.sleep;
  const clickWithMouse = NS.clickWithMouse;

  // ============================================================
  //  поиск поля ввода
  // ============================================================
  const KNOWN_PLACEHOLDERS = [
    "Message DeepSeek", "Сообщение для DeepSeek",
    "Send a message", "Написать сообщение",
    "Type a message", "Введите сообщение"
  ];

  function findChatInputSync() {
    // 1) по известным placeholder
    for (let i = 0; i < KNOWN_PLACEHOLDERS.length; i++) {
      const ph = KNOWN_PLACEHOLDERS[i].replace(/"/g, '\\"');
      const el = document.querySelector('textarea[placeholder="' + ph + '"]');
      if (NS.isVisible(el)) return el;
    }
    // 2) любой видимый textarea с placeholder
    let all = document.querySelectorAll('textarea[placeholder]');
    for (let i = 0; i < all.length; i++) {
      if (NS.isVisible(all[i])) return all[i];
    }
    // 3) любой видимый textarea
    all = document.querySelectorAll('textarea');
    for (let i = 0; i < all.length; i++) {
      if (NS.isVisible(all[i])) return all[i];
    }
    // 4) contenteditable
    all = document.querySelectorAll('[contenteditable="true"]');
    for (let i = 0; i < all.length; i++) {
      if (NS.isVisible(all[i])) return all[i];
    }
    return null;
  }

  async function findChatInput(timeout) {
    timeout = timeout || 10000;
    const start = Date.now();
    while (Date.now() - start < timeout) {
      const el = findChatInputSync();
      if (el) return el;
      await sleep(100);
    }
    return null;
  }

  // ============================================================
  //  вставка/чтение текста
  // ============================================================
  function insertTextIntoInput(input, text) {
    if (!input) return;
    input.focus();

    if (input.isContentEditable) {
      const range = document.createRange();
      range.selectNodeContents(input);
      range.collapse(false);
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(range);

      const ok = document.execCommand("insertText", false, text);
      if (!ok) {
        input.textContent = (input.textContent || "") + text;
        input.dispatchEvent(new InputEvent("input", {
          bubbles: true, data: text, inputType: "insertText"
        }));
      }
    } else if (input.tagName === "TEXTAREA" || input.tagName === "INPUT") {
      const proto = input.tagName === "TEXTAREA"
          ? HTMLTextAreaElement.prototype
          : HTMLInputElement.prototype;
      const setter = Object.getOwnPropertyDescriptor(proto, "value").set;
      setter.call(input, text);
      input.dispatchEvent(new Event("input", { bubbles: true }));
      input.dispatchEvent(new Event("change", { bubbles: true }));
    }
  }

  function readInputText(input) {
    if (!input) return "";
    if (input.isContentEditable) return input.textContent || "";
    if (input.tagName === "TEXTAREA" || input.tagName === "INPUT") return input.value || "";
    return "";
  }

  async function setText(text) {
    if (!text) return true;
    const input = await findChatInput(10000);
    if (!input) {
      console.error("[DS-MARKER] chat input not found");
      return false;
    }
    const rect = input.getBoundingClientRect();
    const mouseOpts = {
      bubbles: true, cancelable: true, view: window,
      clientX: rect.left + rect.width / 2,
      clientY: rect.top + rect.height / 2,
      button: 0, buttons: 1
    };
    input.dispatchEvent(new MouseEvent("mousedown", mouseOpts));
    input.dispatchEvent(new MouseEvent("mouseup", mouseOpts));
    input.dispatchEvent(new MouseEvent("click", mouseOpts));
    input.focus();

    await sleep(50);
    insertTextIntoInput(input, text);
    await sleep(150);
    return true;
  }

  async function appendText(text) {
    if (!text) return true;
    const input = await findChatInput(10000);
    if (!input) return false;
    const current = readInputText(input);
    insertTextIntoInput(input, current + (current ? "\n" : "") + text);
    return true;
  }

  // ============================================================
  //  кнопка «Отправить»
  // ============================================================
  async function clickSend() {
    let sendBtn = null;
    const btnStart = Date.now();
    while (Date.now() - btnStart < 20000) {
      if (!sendBtn) {
        const icons = document.querySelectorAll(".ds-button__icon.ds-button__icon--last-child");
        for (let i = 0; i < icons.length; i++) {
          const icon = icons[i];
          const path = icon.querySelector("svg path");
          if (path && /M8\.3125\s+0\.980206/.test(path.getAttribute("d") || "")) {
            sendBtn = icon.closest(".ds-button") || icon.closest("button") || icon.parentElement || icon;
            break;
          }
        }
      }
      if (sendBtn) {
        const disabled = sendBtn.disabled || sendBtn.getAttribute("aria-disabled") === "true";
        if (!disabled) break;
      }
      await sleep(100);
    }

    if (!sendBtn) {
      console.error("[DS] Кнопка отправки не найдена");
      return false;
    }
    if (sendBtn.disabled || sendBtn.getAttribute("aria-disabled") === "true") {
      console.error("[DS] Кнопка отправки заблокирована");
      return false;
    }

    const bRect = sendBtn.getBoundingClientRect();
    const bOpts = {
      bubbles: true, cancelable: true, view: window,
      clientX: bRect.left + bRect.width / 2,
      clientY: bRect.top + bRect.height / 2,
      button: 0, buttons: 1
    };
    sendBtn.dispatchEvent(new MouseEvent("mousedown", bOpts));
    sendBtn.dispatchEvent(new MouseEvent("mouseup", bOpts));
    sendBtn.dispatchEvent(new MouseEvent("click", bOpts));
    return true;
  }

  // ============================================================
  //  экспорт в namespace
  // ============================================================
  NS.findChatInputSync = findChatInputSync;
  NS.findChatInput = findChatInput;
  NS.insertTextIntoInput = insertTextIntoInput;
  NS.readInputText = readInputText;
  NS.setText = setText;
  NS.appendText = appendText;
  NS.clickSend = clickSend;

  console.info(TAG + " input module loaded");
})();