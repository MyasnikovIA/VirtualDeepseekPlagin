# DeepSeek Stream Interceptor — Chrome Extension

Расширение перехватывает SSE-поток DeepSeek и превращает его в
Ollama/OpenAI-совместимый HTTP API, работающий через локальный
сервер-эмулятор `VirtualDeepseekPlagin`.

## Состав

```
deepseek-stream-interceptor/
├── manifest.json              # Манифест MV3
├── background.js              # Service Worker: chrome.tabs API
├── options.html               # Страница настроек (адреса серверов)  
├── options.js                 # Логика настроек                      
├── content/
│   ├── 00-core.js             # Общие константы, NS, чтение настроек ← v1.9.0
│   ├── 10-plugin.js           # Регистрация/heartbeat на plugin-сервере
│   ├── 20-stream.js           # Приём чанков из MAIN world
│   ├── 30-modes.js            # Чтение режимов (thinking / smartSearch)
│   ├── 40-tabs.js             # openTab / closeTab / closeAllTabs
│   └── 50-sse.js              # EventSource-подключения
└── injected/                  # MAIN world (перехват fetch/XHR + команды)
    ├── 00-guard.js
    ├── 10-limit-watcher.js
    ├── 20-network.js
    ├── 30-files.js
    ├── 40-input.js
    ├── 50-chat.js
    ├── 60-modes.js
    └── 70-commands.js
```

## Установка

1. Откройте `chrome://extensions/`.
2. Включите **Режим разработчика** (справа сверху).
3. **Загрузить распакованное расширение** → выберите папку.
4. Иконка появится на панели. Закрепите её (клик по «пазлу» → булавка).

Требуется **Chrome 109+** (используется `chrome.offscreen`, `chrome.storage.onChanged`).

## Настройка адресов сервера

### Способ 1 — страница настроек (рекомендуется для ручного режима)

1. Клик по иконке расширения → **⚙ Настройки** (или ПКМ → «Параметры»).
   Откроется `options.html`.
2. Укажите:
   - **Основной сервер** — куда плагин шлёт `/events`, `/log`, `/api/command`.
     По умолчанию `http://127.0.0.1:11434`.
   - **Сервер плагина** — куда плагин шлёт `/api/plugin/register`, `/heartbeat`,
     `/events`. По умолчанию `http://127.0.0.1:11435`.
3. Нажмите **«Проверить связь»** — обе проверки (`/api/version` на main,
   `/api/plugin/health` на plugin) должны показать ✓.
4. **«Сохранить»**. Появится подтверждение.
5. **Обновите вкладку `chat.deepseek.com` (F5)** — плагин переподключится
   к новым адресам.

### Способ 2 — URL-параметры (автоматический запуск)

Если Chrome открыт через `BrowserLauncher.withBridgeParams`, в URL будут
параметры:

```
https://chat.deepseek.com/?bridge=http%3A%2F%2F127.0.0.1%3A11435
                       &ollama=http%3A%2F%2F127.0.0.1%3A11434
                       &accountId=...
                       &email=...
```

**URL-параметры имеют приоритет над настройками** — это сделано намеренно:
если пользователь запустил Chrome через ярлык с параметрами, плагин
подключится к тем серверам, что задал `BrowserLauncher`, а не к тем,
что сохранены в `chrome.storage.local`.

## Приоритет источников адресов

| Источник | Приоритет | Комментарий |
|----------|-----------|-------------|
| URL-параметр `?ollama=` / `?bridge=` | **высший** | Передаётся `BrowserLauncher` при авто-запуске |
| `chrome.storage.local.mainServer` / `pluginServer` | средний | Сохраняется через `options.html` |
| `http://127.0.0.1:11434` / `11435` | низший | Дефолт, если ничего не задано |

## Как работает переключение на лету

1. Пользователь меняет `mainServer` (например, `11434` → `11436`)
   и нажимает **«Сохранить»**.
2. `chrome.storage.local.set` → срабатывает `chrome.storage.onChanged` в
   каждом content script на всех вкладках `chat.deepseek.com`.
3. `00-core.js`:
   - обновляет `NS.SERVER`;
   - эмитит `window.__ds_reconnect_all__`.
4. `50-sse.js`:
   - закрывает оба `EventSource`;
   - отменяет таймеры переподключения;
   - вызывает `connectSSE()` и `connectPluginSSE()` — уже на новых адресах.
5. `10-plugin.js`:
   - шлёт `unregister` на **старый** `pluginServer` (если он менялся);
   - регистрируется на **новом** `pluginServer`.

**Никакой перезагрузки вкладки не требуется** — кроме случая, когда
поменялся `mainServer` и нужно, чтобы сервер заново получил `hello` +
`getState` от MAIN world. Это происходит автоматически в `es.onopen`.

## Проверка

### 1. Сервер запущен

```bash
java -jar VirtualDeepseekPlagin.jar
```

В консоли должно быть:

```
[MAIN] Ollama API + Bridge : http://127.0.0.1:11436
[MAIN] Plugin server       : http://127.0.0.1:11437
```

(порты зависят от вашего `config.json`)

### 2. Плагин зарегистрировался

Откройте `https://chat.deepseek.com/`. В DevTools (F12) → Console:

```
[DS-INTERCEPT] settings loaded: main=http://127.0.0.1:11436, plugin=http://127.0.0.1:11437
[DS-INTERCEPT] EventSource connected, tabId=tab-…, server=http://127.0.0.1:11436
[DS-INTERCEPT] ✅ plugin registered on http://127.0.0.1:11437 (tab=…)
[DS-INTERCEPT] plugin SSE connected to http://127.0.0.1:11437
```

В консоли сервера:

```
[PLUGIN] 📩 register: tab=tab-…
[PLUGIN]    url=https://chat.deepseek.com/
```

### 3. Настройки применились

Откройте `options.html` (⚙ Настройки):
- поля содержат сохранённые адреса;
- статус «онлайн» (зелёный).

### 4. Смена адреса на лету

1. Остановите сервер.
2. Перезапустите его на другом порту (измените `config.json → "port"`).
3. Откройте `options.html`, введите новый адрес, «Сохранить».
4. В DevTools консоли вкладки `chat.deepseek.com`:

```
[DS-INTERCEPT] mainServer changed: http://127.0.0.1:11436 → http://127.0.0.1:11438
[DS-INTERCEPT] reconnect event: переподключаем SSE (main=http://127.0.0.1:11438, …)
[DS-INTERCEPT] EventSource connected, tabId=…, server=http://127.0.0.1:11438
```

Плагин переподключился без перезагрузки вкладки.

## Типичные проблемы

### «недоступен» на странице настроек

- Проверьте, что сервер запущен: `curl http://127.0.0.1:11436/api/version`
- Убедитесь, что в поле указан правильный порт (`config.json → "port"`)
- Проверьте, что порт не занят другим процессом

### «invalid URL» при сохранении

URL должен начинаться с `http://` или `https://`.
Пример: `http://127.0.0.1:11436` (без завершающего `/`).

### Плагин не регистрируется после смены адреса

1. Откройте DevTools → Console на `chat.deepseek.com`.
2. Ищите строку `settings loaded: main=…, plugin=…`. Если там **старые**
   адреса — `chrome.storage.local` не обновилось (возможно, была ошибка
   сохранения в options).
3. Попробуйте **обновить вкладку (F5)** — при загрузке плагин заново
   прочитает `chrome.storage.local`.

### URL-параметр перебивает настройки

Если Chrome открыт со старого ярлыка `...?ollama=http://…:11434`,
параметр `?ollama=` **перебивает** сохранённые настройки. Закройте вкладку
и откройте `https://chat.deepseek.com/` **без** параметров — тогда
используются настройки из `options.html`.

### Изменения не применяются в других вкладках

`chrome.storage.onChanged` эмитится во всех вкладках, где загружен content
script. Если вкладка была открыта **до** установки/обновления расширения —
перезагрузите её (F5), чтобы content script загрузился заново.

## Отладка

- **Service Worker:** `chrome://extensions/` → карточка расширения →
  «Просмотреть Service Worker».
- **Content script:** DevTools (F12) на вкладке `chat.deepseek.com` →
  Console → фильтр `[DS-INTERCEPT]`.
- **Options:** DevTools (F12) на вкладке `options.html`.
- **Хранилище:** `chrome://extensions/` → карточка расширения →
  «Просмотреть хранилище» (или `chrome.storage.local` в консоли SW).

## Изменения относительно v1.8.0

| Файл | Изменение |
|------|-----------|
| `manifest.json` | + `options_ui`, + `http://*/*` в `host_permissions`, версия → 1.9.0 |
| `options.html` | **НОВЫЙ** — страница настроек |
| `options.js` | **НОВЫЙ** — логика save/load/ping/reset |
| `content/00-core.js` | + `NS.SERVER_DEFAULT`, `NS.PLUGIN_SERVER_DEFAULT`, `NS.settingsReady`, `chrome.storage.onChanged`, `__ds_reconnect_all__` |
| `content/10-plugin.js` | + `NS.settingsReady`, `lastRegisteredUrl`, реакция на `__ds_reconnect_all__` |
| `content/50-sse.js` | + `NS.settingsReady`, реакция на `__ds_reconnect_all__` |
| `background.js` | **без изменений** |
| `injected/*` | **без изменений** |
```

---

## 6.2. Итоговая сводка — что менять в проекте 5

| # | Файл | Действие | Ключевые изменения |
|---|------|----------|-------------------|
| 1 | `manifest.json` | **заменить** | `options_ui`, `host_permissions` → `http://*/*`, версия `1.9.0` |
| 2 | `options.html` | **создать** | Форма: 2 поля (mainServer, pluginServer), кнопки Save/Reset/Ping, статус |
| 3 | `options.js` | **создать** | `chrome.storage.local` (`mainServer`, `pluginServer`), валидация URL, ping |
| 4 | `content/00-core.js` | **заменить** | `NS.SERVER_DEFAULT`, `NS.PLUGIN_SERVER_DEFAULT`, `NS.settingsReady`, `storage.onChanged`, `__ds_reconnect_all__`, приоритет URL-параметров |
| 5 | `content/10-plugin.js` | **заменить** | `NS.settingsReady.then()`, `lastRegisteredUrl`, реакция на `__ds_reconnect_all__` |
| 6 | `content/50-sse.js` | **заменить** | `NS.settingsReady.then()`, реакция на `__ds_reconnect_all__` |
| 7 | `content/20-stream.js` | **не трогать** | Работает через `NS.postLog` (он внутри ждёт `settingsReady`) |
| 8 | `content/30-modes.js` | **не трогать** | Работает через `NS.postLog` |
| 9 | `content/40-tabs.js` | **не трогать** | Использует `chrome.tabs` через background, не зависит от серверов |
| 10 | `background.js` | **не трогать** | Только `chrome.tabs`, к серверам не ходит |
| 11 | `injected/*` | **не трогать** | MAIN world, сетевых запросов не делает |

---

## 6.3. Проверочный чек-лист

**После установки всех изменений:**

### A. Установка расширения

- [ ] `chrome://extensions/` → «Загрузить распакованное расширение» → папка с файлами
- [ ] Ошибок в карточке расширения нет
- [ ] В карточке появилась кнопка «Параметры» (открывает `options.html`)

### B. Страница настроек

- [ ] Открывается по клику «⚙ Настройки» / ПКМ → «Параметры»
- [ ] Поля заполнены дефолтами (`http://127.0.0.1:11434` / `11435`)
- [ ] Кнопка «Проверить связь» показывает **красный** статус (сервер ещё не запущен)
- [ ] Поля валидируются: при вводе `ftp://...` — ошибка «некорректный URL»

### C. Запуск сервера + сохранение настроек

- [ ] Запустите `VirtualDeepseekPlagin.jar` с вашими `config.json` (пусть `port=11436`, `pluginPort=11437`)
- [ ] В `options.html`: `mainServer = http://127.0.0.1:11436`, `pluginServer = http://127.0.0.1:11437`
- [ ] «Проверить связь» → **зелёный** статус ✓✓
- [ ] «Сохранить» → «✓ Сохранено»

### D. Регистрация плагина

- [ ] Откройте `https://chat.deepseek.com/`
- [ ] DevTools → Console:
  - [ ] `[DS-INTERCEPT] settings loaded: main=http://127.0.0.1:11436, plugin=http://127.0.0.1:11437`
  - [ ] `[DS-INTERCEPT] EventSource connected, tabId=tab-…, server=http://127.0.0.1:11436`
  - [ ] `[DS-INTERCEPT] ✅ plugin registered on http://127.0.0.1:11437`
- [ ] В консоли сервера:
  - [ ] `[PLUGIN] 📩 register: tab=tab-…`
  - [ ] `[PLUGIN]    url=https://chat.deepseek.com/`

### E. Смена адреса на лету

- [ ] Остановите сервер, перезапустите на `port=11438` (измените `config.json` или пересоздайте)
- [ ] В `options.html`: `mainServer = http://127.0.0.1:11438` → «Сохранить»
- [ ] DevTools консоль на `chat.deepseek.com`:
  - [ ] `[DS-INTERCEPT] mainServer changed: http://127.0.0.1:11436 → http://127.0.0.1:11438`
  - [ ] `[DS-INTERCEPT] reconnect event: переподключаем SSE`
  - [ ] `[DS-INTERCEPT] EventSource connected, tabId=…, server=http://127.0.0.1:11438`
- [ ] В консоли нового сервера:
  - [ ] `[PLUGIN] 📩 register: tab=tab-…` (повторно зарегистрировалась)

### F. URL-параметр перебивает настройки

- [ ] Откройте вкладку: `https://chat.deepseek.com/?ollama=http%3A%2F%2F127.0.0.1%3A11439`
- [ ] DevTools консоль:
  - [ ] `[DS-INTERCEPT] server URL from ?ollama=: http://127.0.0.1:11439`
  - [ ] `[DS-INTERCEPT] settings loaded: main=http://127.0.0.1:11439, plugin=http://127.0.0.1:11437`
- [ ] В `options.html` при этом всё ещё `mainServer = http://127.0.0.1:11438` (URL-параметр не сохраняется в storage)

### G. Восстановление после ошибки

- [ ] Укажите в `options.html` несуществующий сервер `http://127.0.0.1:9999` → «Сохранить»
- [ ] DevTools консоль: `EventSource` падает с ошибкой, `scheduleReconnect` перезапускает каждые 5 сек
- [ ] Верните правильный адрес в `options.html` → «Сохранить» → `__ds_reconnect_all__` → плагин переподключается

---

## 6.4. Быстрый старт — пошагово

```text
1. Замените файлы в расширении (части 1–5):
   • manifest.json
   • options.html   (новый)
   • options.js     (новый)
   • content/00-core.js
   • content/10-plugin.js
   • content/50-sse.js

2. chrome://extensions/ → «Обновить» (⟳) на карточке расширения.

3. Запустите сервер:
   java -jar VirtualDeepseekPlagin.jar
   (убедитесь, что config.json → port и pluginPort известны)

4. Клик по иконке расширения → «⚙ Настройки»:
   • mainServer   = http://127.0.0.1:<ваш порт>
   • pluginServer = http://127.0.0.1:<ваш plugin порт>
   • «Проверить связь» → должно быть ✓✓
   • «Сохранить»

5. Откройте https://chat.deepseek.com/ (или F5, если уже открыто).
   В DevTools (F12) → Console должны быть строки:
     [DS-INTERCEPT] settings loaded: …
     [DS-INTERCEPT] ✅ plugin registered on …

6. Клиент DSH Desktop Beta → http://127.0.0.1:<ваш порт> →
   4 модели → тестовый запрос должен уйти в DeepSeek.
