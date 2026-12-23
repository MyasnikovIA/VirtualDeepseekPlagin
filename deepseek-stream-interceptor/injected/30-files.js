// injected/30-files.js
// Работа с файлами: base64, маркеры <!--DSFILE:...-->, attach/detach,
// clipboard-copy/paste/attach.
// Загружается ПОСЛЕ 20-network.js.
(function () {
  "use strict";

  const NS = window.__DS_INJ__;
  if (!NS || !NS.enabled) return;

  const TAG = NS.TAG;
  const sleep = NS.sleep;

  // ============================================================
  //  base64 → bytes / File / text
  // ============================================================
  function base64ToBytes(b64) {
    const bin = atob(b64 || "");
    const len = bin.length;
    const bytes = new Uint8Array(len);
    for (let i = 0; i < len; i++) bytes[i] = bin.charCodeAt(i);
    return bytes;
  }

  function base64ToFile(f) {
    const bytes = base64ToBytes(f.dataBase64);
    return new File([bytes], f.name, {
      type: f.mime || "application/octet-stream",
      lastModified: Date.now()
    });
  }

  function base64ToText(b64) {
    try {
      const bytes = base64ToBytes(b64);
      return new TextDecoder("utf-8", { fatal: false }).decode(bytes);
    } catch (_) {
      return "";
    }
  }

  function isProbablyTextMime(mime, name) {
    const m = (mime || "").toLowerCase();
    const n = (name || "").toLowerCase();
    if (/^text\//.test(m)) return true;
    if (/application\/(json|xml|x-yaml|javascript|typescript)/.test(m)) return true;
    if (/\.(txt|md|markdown|json|csv|tsv|log|xml|html?|js|mjs|ts|jsx|tsx|py|java|c|h|cpp|hpp|cs|go|rs|rb|php|css|scss|sass|yml|yaml|ini|cfg|conf|toml|sh|bat|ps1|sql|env)$/.test(n)) return true;
    return false;
  }

  // ============================================================
  //  маркеры файлов <!--DSFILE:BEGIN ...-->base64<!--DSFILE:END-->
  // ============================================================
  const FILE_MARKER_RE =
      /<!--DSFILE:BEGIN([^>]*)-->([\s\S]*?)<!--DSFILE:END-->/g;

  function parseMarkerAttrs(raw) {
    const attrs = {};
    const re = /(\w+)=(?:"([^"]*)"|(\S+))/g;
    let m;
    while ((m = re.exec(raw)) !== null) {
      attrs[m[1]] = m[2] !== undefined ? m[2] : m[3];
    }
    return attrs;
  }

  function extractFileMarkers(text) {
    const files = [];
    const clean = String(text || "").replace(FILE_MARKER_RE, function (full, rawAttrs, payload) {
      const attrs = parseMarkerAttrs(rawAttrs || "");
      const name = attrs.name ? decodeURIComponent(attrs.name) : "file.bin";
      const mime = attrs.mime || "application/octet-stream";
      const size = Number(attrs.size || 0) || 0;
      const path = attrs.path ? decodeURIComponent(attrs.path) : name;
      const dataBase64 = String(payload || "").replace(/\s+/g, "");
      if (!dataBase64) return "";
      files.push({ name: name, mime: mime, size: size, path: path, dataBase64: dataBase64 });
      return "";
    }).replace(/\n{3,}/g, "\n\n").trim();

    return { cleanText: clean, files: files };
  }

  // ============================================================
  //  chip-и вложений в DOM
  // ============================================================
  const ATTACHMENT_CHIP_SELECTORS = [
    '[class*="file-chip"]', '[class*="fileCard"]', '[class*="file-card"]',
    '[class*="file-preview"]', '[class*="filePreview"]', '[class*="file-item"]',
    '[class*="fileItem"]', '[class*="attachment"]', '[class*="attached-file"]'
  ].join(",");

  function countAttachmentChips() {
    return document.querySelectorAll(ATTACHMENT_CHIP_SELECTORS).length;
  }

  // ============================================================
  //  attach: input[type=file] + DataTransfer
  // ============================================================
  async function findFileInput(timeout) {
    timeout = timeout || 5000;
    let input = document.querySelector('input[type="file"]');
    if (input) return input;

    const btns = document.querySelectorAll('[role="button"], button');
    for (let i = 0; i < btns.length; i++) {
      const el = btns[i];
      const label = (
          (el.getAttribute("aria-label") || "") + " " +
          (el.getAttribute("title") || "") + " " +
          (el.textContent || "")
      ).toLowerCase();
      if (/attach|файл|upload|прикреп|file/i.test(label)) {
        try { NS.clickWithMouse(el); } catch (_) {}
        await sleep(300);
        input = document.querySelector('input[type="file"]');
        if (input) return input;
      }
    }
    return await NS.waitForElement('input[type="file"]', timeout);
  }

  async function waitForAttachments(expected, timeoutMs) {
    timeoutMs = timeoutMs || 30000;
    const start = Date.now();
    let sawProgress = false;
    let lastProgressAt = 0;
    while (Date.now() - start < timeoutMs) {
      const progress = document.querySelectorAll(
          '[class*="uploading"], [class*="upload-progress"], ' +
          '[class*="uploadProgress"], [role="progressbar"]'
      );
      if (progress.length > 0) {
        sawProgress = true;
        lastProgressAt = Date.now();
        await sleep(250);
        continue;
      }
      if (sawProgress && Date.now() - lastProgressAt > 800) {
        if (countAttachmentChips() >= expected) return true;
      }
      if (countAttachmentChips() >= expected) {
        console.log("[DS-MARKER] attachments ready:", countAttachmentChips(), "/", expected);
        return true;
      }
      await sleep(300);
    }
    console.warn("[DS-MARKER] waitForAttachments TIMEOUT (",
        countAttachmentChips(), "/", expected, ")");
    return false;
  }

  async function attachFiles(files) {
    if (!files || files.length === 0) return true;
    const input = await findFileInput(8000);
    if (!input) {
      console.error("[DS-MARKER] input[type=file] not found");
      return false;
    }
    if (files.length > 1 && !input.multiple) {
      try { input.multiple = true; } catch (_) {}
    }
    const dt = new DataTransfer();
    for (let i = 0; i < files.length; i++) dt.items.add(base64ToFile(files[i]));

    let assigned = false;
    try {
      input.files = dt.files;
      assigned = !!(input.files && input.files.length === files.length);
    } catch (e) {
      console.warn("[DS-MARKER] native setter failed:", e);
    }
    if (!assigned) {
      try {
        Object.defineProperty(input, "files", { configurable: true, get: function () { return dt.files; } });
        assigned = true;
      } catch (e) {
        console.error("[DS-MARKER] cannot assign files:", e);
        return false;
      }
    }
    input.dispatchEvent(new Event("input", { bubbles: true }));
    input.dispatchEvent(new Event("change", { bubbles: true }));
    return await waitForAttachments(files.length, 30000);
  }

  async function detachFiles() {
    let removed = 0;
    const before = countAttachmentChips();
    const fileInput = document.querySelector('input[type="file"]');
    if (fileInput) {
      try {
        const dt = new DataTransfer();
        fileInput.files = dt.files;
        fileInput.dispatchEvent(new Event("change", { bubbles: true }));
      } catch (_) {}
    }
    const chipSelectors = ATTACHMENT_CHIP_SELECTORS.split(",");
    for (let s = 0; s < chipSelectors.length; s++) {
      const chips = document.querySelectorAll(chipSelectors[s].trim());
      for (let c = 0; c < chips.length; c++) {
        const chip = chips[c];
        const candidates = chip.querySelectorAll('button, [role="button"], [aria-label]');
        for (let b = 0; b < candidates.length; b++) {
          const btn = candidates[b];
          const label = (
              (btn.getAttribute("aria-label") || "") + " " +
              (btn.getAttribute("title") || "") + " " +
              (btn.textContent || "")
          );
          if (/close|remove|delete|clear|удал|✕|×|x/i.test(label)) {
            try { NS.clickWithMouse(btn); removed++; await sleep(80); } catch (_) {}
            break;
          }
        }
      }
    }
    await sleep(200);
    return countAttachmentChips() < before || before === 0;
  }

  // ============================================================
  //  clipboard
  // ============================================================
  function filesToClipboardText(files) {
    const parts = [];
    for (let i = 0; i < (files || []).length; i++) {
      const f = files[i];
      const content = isProbablyTextMime(f.mime, f.name) ? base64ToText(f.dataBase64) : "";
      parts.push(f.name + "\n" + content);
    }
    return parts.join("\n\n---\n\n");
  }

  async function clipboardCopy(files) {
    if (!files || files.length === 0) return false;
    const clip = filesToClipboardText(files);
    if (!clip) return false;
    try {
      await navigator.clipboard.writeText(clip);
      console.log("[DS-MARKER] clipboardCopy: ok, length =", clip.length);
      return true;
    } catch (e) {
      console.warn("[DS-MARKER] clipboardCopy failed:", e);
      return false;
    }
  }

  async function clipboardPaste() {
    const input = await NS.findChatInput ? await NS.findChatInput(10000) : null;
    // Защита от порядка загрузки: если 40-input.js ещё не подключён,
    // берём поле напрямую через querySelector.
    const inp = input || document.querySelector('textarea, [contenteditable="true"]');
    if (!inp) throw new Error("[DS] Поле ввода не найдено");
    inp.focus();
    await sleep(100);
    try {
      const text = await navigator.clipboard.readText();
      if (text) {
        await NS.appendText(text);
        console.log("[DS-MARKER] clipboardPaste: via readText, len =", text.length);
        return true;
      }
    } catch (e) {
      console.warn("[DS-MARKER] clipboardPaste: readText failed:", e && e.message);
    }
    try {
      if (document.execCommand("paste")) {
        console.log("[DS-MARKER] clipboardPaste: via execCommand('paste')");
        return true;
      }
    } catch (_) {}
    return false;
  }

  function simulatePasteHotkey(input, text) {
    if (!input) return;
    input.focus();

    const isMac = navigator.platform.toUpperCase().indexOf('MAC') >= 0;
    const ctrlKey = !isMac;
    const metaKey = isMac;

    const keyDownEvent = new KeyboardEvent('keydown', {
      key: 'v', code: 'KeyV', keyCode: 86, which: 86,
      ctrlKey: ctrlKey, metaKey: metaKey,
      bubbles: true, cancelable: true
    });
    input.dispatchEvent(keyDownEvent);

    if (text) {
      const dt = new DataTransfer();
      dt.setData('text/plain', text);
      const pasteEvent = new ClipboardEvent('paste', {
        bubbles: true, cancelable: true, clipboardData: dt
      });
      input.dispatchEvent(pasteEvent);
    }

    const keyUpEvent = new KeyboardEvent('keyup', {
      key: 'v', code: 'KeyV', keyCode: 86, which: 86,
      ctrlKey: ctrlKey, metaKey: metaKey,
      bubbles: true, cancelable: true
    });
    input.dispatchEvent(keyUpEvent);
  }

  async function clipboardAttach(files) {
    if (!files || files.length === 0) return true;
    const input = await (NS.findChatInput ? NS.findChatInput(10000) : Promise.resolve(null))
        || document.querySelector('textarea, [contenteditable="true"]');
    if (!input) throw new Error("[DS] Поле ввода не найдено");

    const clip = filesToClipboardText(files);
    if (!clip) return false;

    let wrote = false;
    try {
      await navigator.clipboard.writeText(clip);
      wrote = true;
    } catch (e) {
      console.warn("[DS-MARKER] clipboardAttach: write failed:", e && e.message);
    }

    if (wrote) {
      input.focus();
      await sleep(50);
      simulatePasteHotkey(input, clip);
      await sleep(150);

      const currentText = NS.readInputText ? NS.readInputText(input) : (input.value || "");
      if (currentText && currentText.trim().length > 0) {
        console.log("[DS-MARKER] clipboardAttach: text inserted via simulated Ctrl+V");
        return true;
      }
      try {
        if (document.execCommand("paste")) {
          console.log("[DS-MARKER] clipboardAttach: via execCommand('paste')");
          return true;
        }
      } catch (_) {}
      try {
        if (document.execCommand("insertText", false, clip)) {
          console.log("[DS-MARKER] clipboardAttach: via execCommand('insertText')");
          return true;
        }
      } catch (_) {}
    }

    input.focus();
    await sleep(50);
    const cur = NS.readInputText ? NS.readInputText(input) : (input.value || "");
    if (NS.insertTextIntoInput) {
      NS.insertTextIntoInput(input, cur + (cur ? "\n" : "") + clip);
    }
    console.log("[DS-MARKER] clipboardAttach: via insertText fallback, len =", clip.length);
    return true;
  }

  // ============================================================
  //  экспорт в namespace
  // ============================================================
  NS.base64ToBytes = base64ToBytes;
  NS.base64ToFile = base64ToFile;
  NS.base64ToText = base64ToText;
  NS.isProbablyTextMime = isProbablyTextMime;

  NS.extractFileMarkers = extractFileMarkers;
  NS.countAttachmentChips = countAttachmentChips;

  NS.findFileInput = findFileInput;
  NS.waitForAttachments = waitForAttachments;
  NS.attachFiles = attachFiles;
  NS.detachFiles = detachFiles;

  NS.filesToClipboardText = filesToClipboardText;
  NS.clipboardCopy = clipboardCopy;
  NS.clipboardPaste = clipboardPaste;
  NS.clipboardAttach = clipboardAttach;

  console.info(TAG + " files/clipboard module loaded");
})();