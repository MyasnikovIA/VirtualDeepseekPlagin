// options.js — страница настроек расширения (v1.9.0)
'use strict';

/* ============================================================
   Значения по умолчанию
   ============================================================ */

const DEFAULTS = {
  mainServer:   'http://127.0.0.1:11434',
  pluginServer: 'http://127.0.0.1:11435'
};

/* ============================================================
   DOM
   ============================================================ */

const $main    = document.getElementById('mainServer');
const $plugin  = document.getElementById('pluginServer');
const $btnSave = document.getElementById('btn-save');
const $btnRst  = document.getElementById('btn-reset');
const $btnPing = document.getElementById('btn-ping');
const $status  = document.getElementById('status');

/* ============================================================
   Утилиты
   ============================================================ */

/**
 * Убирает завершающие слэши.
 *   "http://127.0.0.1:11434/"  → "http://127.0.0.1:11434"
 *   "http://127.0.0.1:11434///" → "http://127.0.0.1:11434"
 */
function stripSlash(u) {
  return String(u || '').trim().replace(/\/+$/, '');
}

/**
 * Проверяет и нормализует URL.
 * Возвращает null, если URL невалидный.
 *   • принимает только http:// и https://
 *   • требует hostname (не пустой)
 *   • убирает завершающий '/'
 */
function normalizeUrl(raw) {
  const s = String(raw || '').trim();
  if (!s) return null;
  if (!/^https?:\/\//i.test(s)) return null;

  let u;
  try {
    u = new URL(s);
  } catch (e) {
    return null;
  }
  if (!u.hostname) return null;
  // Отбрасываем path/query/hash — нам нужен только origin.
  // (Настройка задаёт «сервер», а не конкретный endpoint.)
  return u.origin;
}

function setStatus(text, kind) {
  $status.textContent = text || '';
  $status.className = 'status' + (kind ? ' ' + kind : '');
}

function clearStatus() {
  $status.textContent = '';
  $status.className = 'status';
}

/* ============================================================
   Загрузка / сохранение
   ============================================================ */

async function load() {
  try {
    const data = await chrome.storage.local.get(DEFAULTS);
    $main.value   = data.mainServer   || DEFAULTS.mainServer;
    $plugin.value = data.pluginServer || DEFAULTS.pluginServer;
  } catch (e) {
    console.warn('[options] load failed:', e);
    $main.value   = DEFAULTS.mainServer;
    $plugin.value = DEFAULTS.pluginServer;
  }
}

async function save() {
  const mainNorm   = normalizeUrl($main.value);
  const pluginNorm = normalizeUrl($plugin.value);

  if (!mainNorm) {
    setStatus(
      '❌ Основной сервер: некорректный URL.\n' +
      '   Пример: http://127.0.0.1:11434',
      'err'
    );
    $main.focus();
    return;
  }
  if (!pluginNorm) {
    setStatus(
      '❌ Сервер плагина: некорректный URL.\n' +
      '   Пример: http://127.0.0.1:11435',
      'err'
    );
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

    // Нормализованные значения обратно в поля
    $main.value   = mainNorm;
    $plugin.value = pluginNorm;

    setStatus(
      '✓ Сохранено.\n' +
      '   Основной сервер: ' + mainNorm + '\n' +
      '   Сервер плагина:  ' + pluginNorm + '\n\n' +
      '   Не забудьте обновить вкладку chat.deepseek.com (F5),\n' +
      '   чтобы плагин переподключился к новым адресам.',
      'ok'
    );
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

/* ============================================================
   Проверка связи (ping)
   ============================================================ */

/**
 * Проверяет один URL через fetch.
 * Возвращает { ok, status, ms, error? }.
 */
async function pingOne(url, path) {
  const t0 = performance.now();
  try {
    const res = await fetch(stripSlash(url) + path, {
      method: 'GET',
      cache: 'no-store'
    });
    const ms = Math.round(performance.now() - t0);
    return {
      ok: res.ok,
      status: res.status,
      ms: ms,
      error: res.ok ? null : ('HTTP ' + res.status)
    };
  } catch (e) {
    const ms = Math.round(performance.now() - t0);
    return {
      ok: false,
      status: 0,
      ms: ms,
      error: (e && e.message ? e.message : String(e))
    };
  }
}

async function ping() {
  const mainNorm   = normalizeUrl($main.value);
  const pluginNorm = normalizeUrl($plugin.value);

  if (!mainNorm || !pluginNorm) {
    setStatus('Укажите корректные URL перед проверкой связи.', 'err');
    return;
  }

  $btnPing.disabled = true;
  setStatus('Проверка связи…', 'info');

  try {
    // Основной сервер — /api/version (Ollama) или /v1/models (OpenAI).
    // В проекте 6 обязательно есть /api/version.
    const mainRes = await pingOne(mainNorm, '/api/version');

    // Сервер плагина — /api/plugin/health (в проекте 6 обязательно).
    const pluginRes = await pingOne(pluginNorm, '/api/plugin/health');

    const lines = [];
    lines.push(
      (mainRes.ok ? '✓' : '✗') +
      ' Основной сервер ' + mainNorm +
      ' → ' + (mainRes.ok
            ? 'OK (' + mainRes.ms + ' мс)'
            : 'ОШИБКА: ' + (mainRes.error || 'нет ответа'))
    );
    lines.push(
      (pluginRes.ok ? '✓' : '✗') +
      ' Сервер плагина  ' + pluginNorm +
      ' → ' + (pluginRes.ok
            ? 'OK (' + pluginRes.ms + ' мс)'
            : 'ОШИБКА: ' + (pluginRes.error || 'нет ответа'))
    );

    if (mainRes.ok && pluginRes.ok) {
      lines.push('');
      lines.push('Оба сервера доступны.');
      setStatus(lines.join('\n'), 'ok');
    } else if (mainRes.ok || pluginRes.ok) {
      lines.push('');
      lines.push('Один из серверов недоступен. Проверьте, запущен ли VirtualDeepseekPlagin.');
      setStatus(lines.join('\n'), 'info');
    } else {
      lines.push('');
      lines.push('Сервер не запущен или неверный адрес. Проверьте config.json.');
      setStatus(lines.join('\n'), 'err');
    }
  } catch (e) {
    setStatus('Ошибка проверки: ' + (e && e.message ? e.message : e), 'err');
  } finally {
    $btnPing.disabled = false;
  }
}

/* ============================================================
   Слушатели
   ============================================================ */

$btnSave.addEventListener('click', save);
$btnRst.addEventListener('click', reset);
$btnPing.addEventListener('click', ping);

// Enter в любом поле — сохранить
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

// Изменения в других вкладках / из storage
chrome.storage.onChanged.addListener((changes, area) => {
  if (area !== 'local') return;

  if (changes.mainServer && document.activeElement !== $main) {
    $main.value = changes.mainServer.newValue || DEFAULTS.mainServer;
  }
  if (changes.pluginServer && document.activeElement !== $plugin) {
    $plugin.value = changes.pluginServer.newValue || DEFAULTS.pluginServer;
  }
});

/* ============================================================
   Инициализация
   ============================================================ */

load().then(() => {
  clearStatus();
  // Автоматически проверять связь при открытии страницы настроек
  // — удобно, если пользователь только что запустил сервер.
  ping();
});