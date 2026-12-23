// popup.js — компактное окно настроек при клике на иконку расширения
'use strict';

const DEFAULTS = {
  mainServer:   'http://127.0.0.1:11434',
  pluginServer: 'http://127.0.0.1:11435'
};

const $main    = document.getElementById('mainServer');
const $plugin  = document.getElementById('pluginServer');
const $btnSave = document.getElementById('btn-save');
const $btnPing = document.getElementById('btn-ping');
const $btnRst  = document.getElementById('btn-reset');
const $status  = document.getElementById('status');
const $opts    = document.getElementById('link-options');

function stripSlash(u) {
  return String(u || '').trim().replace(/\/+$/, '');
}

function normalizeUrl(raw) {
  const s = String(raw || '').trim();
  if (!s) return null;
  if (!/^https?:\/\//i.test(s)) return null;
  let u;
  try { u = new URL(s); } catch (e) { return null; }
  if (!u.hostname) return null;
  return u.origin;
}

function setStatus(text, kind) {
  $status.textContent = text || '';
  $status.className = 'status' + (kind ? ' ' + kind : '');
}

async function load() {
  try {
    const data = await chrome.storage.local.get(DEFAULTS);
    $main.value   = data.mainServer   || DEFAULTS.mainServer;
    $plugin.value = data.pluginServer || DEFAULTS.pluginServer;
  } catch (e) {
    $main.value   = DEFAULTS.mainServer;
    $plugin.value = DEFAULTS.pluginServer;
  }
}

async function save() {
  const mainNorm   = normalizeUrl($main.value);
  const pluginNorm = normalizeUrl($plugin.value);

  if (!mainNorm) {
    setStatus('❌ Основной сервер: некорректный URL.\nПример: http://127.0.0.1:11434', 'err');
    $main.focus();
    return;
  }
  if (!pluginNorm) {
    setStatus('❌ Сервер плагина: некорректный URL.\nПример: http://127.0.0.1:11435', 'err');
    $plugin.focus();
    return;
  }

  $btnSave.disabled = true;
  setStatus('Сохранение…', 'info');

  try {
    await chrome.storage.local.set({
      mainServer:   mainNorm,
      pluginServer: pluginNorm
    });
    $main.value   = mainNorm;
    $plugin.value = pluginNorm;
    setStatus('✓ Сохранено.\nОбновите вкладку chat.deepseek.com (F5).', 'ok');
  } catch (e) {
    setStatus('Ошибка сохранения: ' + (e && e.message ? e.message : e), 'err');
  } finally {
    $btnSave.disabled = false;
  }
}

async function reset() {
  try {
    await chrome.storage.local.set(DEFAULTS);
    $main.value   = DEFAULTS.mainServer;
    $plugin.value = DEFAULTS.pluginServer;
    setStatus('Сброшено на значения по умолчанию.', 'ok');
  } catch (e) {
    setStatus('Ошибка сброса: ' + (e && e.message ? e.message : e), 'err');
  }
}

async function pingOne(url, path) {
  const t0 = performance.now();
  try {
    const res = await fetch(stripSlash(url) + path, { method: 'GET', cache: 'no-store' });
    const ms = Math.round(performance.now() - t0);
    return { ok: res.ok, status: res.status, ms, error: res.ok ? null : ('HTTP ' + res.status) };
  } catch (e) {
    const ms = Math.round(performance.now() - t0);
    return { ok: false, status: 0, ms, error: (e && e.message ? e.message : String(e)) };
  }
}

async function ping() {
  const mainNorm   = normalizeUrl($main.value);
  const pluginNorm = normalizeUrl($plugin.value);

  if (!mainNorm || !pluginNorm) {
    setStatus('Укажите корректные URL перед проверкой.', 'err');
    return;
  }

  $btnPing.disabled = true;
  setStatus('Проверка связи…', 'info');

  try {
    const mainRes   = await pingOne(mainNorm,   '/api/version');
    const pluginRes = await pingOne(pluginNorm, '/api/plugin/health');

    const lines = [];
    lines.push((mainRes.ok ? '✓' : '✗') + ' Основной: ' + mainNorm +
      ' → ' + (mainRes.ok ? 'OK (' + mainRes.ms + ' мс)' : 'ОШИБКА: ' + (mainRes.error || 'нет ответа')));
    lines.push((pluginRes.ok ? '✓' : '✗') + ' Плагин:  ' + pluginNorm +
      ' → ' + (pluginRes.ok ? 'OK (' + pluginRes.ms + ' мс)' : 'ОШИБКА: ' + (pluginRes.error || 'нет ответа')));

    if (mainRes.ok && pluginRes.ok) {
      lines.push('');
      lines.push('Оба сервера доступны.');
      setStatus(lines.join('\n'), 'ok');
    } else if (mainRes.ok || pluginRes.ok) {
      lines.push('');
      lines.push('Один из серверов недоступен.');
      setStatus(lines.join('\n'), 'info');
    } else {
      lines.push('');
      lines.push('Сервер не запущен или неверный адрес.');
      setStatus(lines.join('\n'), 'err');
    }
  } catch (e) {
    setStatus('Ошибка проверки: ' + (e && e.message ? e.message : e), 'err');
  } finally {
    $btnPing.disabled = false;
  }
}

$btnSave.addEventListener('click', save);
$btnRst.addEventListener('click', reset);
$btnPing.addEventListener('click', ping);
$opts.addEventListener('click', (e) => {
  e.preventDefault();
  chrome.runtime.openOptionsPage();
});

document.addEventListener('keydown', (e) => {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's') {
    e.preventDefault();
    save();
  }
  if (e.key === 'Enter' && (e.target === $main || e.target === $plugin)) {
    e.preventDefault();
    save();
  }
});

chrome.storage.onChanged.addListener((changes, area) => {
  if (area !== 'local') return;
  if (changes.mainServer && document.activeElement !== $main) {
    $main.value = changes.mainServer.newValue || DEFAULTS.mainServer;
  }
  if (changes.pluginServer && document.activeElement !== $plugin) {
    $plugin.value = changes.pluginServer.newValue || DEFAULTS.pluginServer;
  }
});

load().then(() => {
  setStatus('', '');
  ping();
});