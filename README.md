# VirtualDeepseekPlagin

Эмулятор DeepSeek API (Ollama + OpenAI-совместимый слой) для клиента
**DSH Desktop Beta**. Принимает запросы по HTTP, транслирует их в Chrome
с установленным плагином, который вставляет текст в окно
DeepSeek и возвращает стрим обратно.

## Модели

В `/api/tags` и `/v1/models` доступны 4 модели (задаются в `config.json`):

| Модель | thinking | smartSearch |
|--------|----------|-------------|
| `VirtualDeepseekThink`        | ✅ | — |
| `VirtualDeepseek`             | — | — |
| `VirtualDeepseekThinkSearch`  | ✅ | ✅ |
| `VirtualDeepseekSearch`       | — | ✅ |

Имя модели в запросе → набор флагов → цепочка команд в плагин:
`newChat?` → `enable/disableThinking` → `enable/disableSmartSearch` → `send`.

## Сборка

```bash
mvn package
# → target/VirtualDeepseekPlagin.jar
```

Требуется **JDK 21+** и **Maven 3.8+**. Единственная зависимость —
`org.json:json:20230227`.

## Запуск

```bash
java -jar target/VirtualDeepseekPlagin.jar
```

При первом запуске в текущей директории появится `config.json` с
подробными комментариями ко всем параметрам.

## Проверка

```bash
# Ollama-формат
curl http://127.0.0.1:11434/api/tags

# OpenAI-формат
curl http://127.0.0.1:11434/v1/models

# Чат (стрим, NDJSON)
curl -N http://127.0.0.1:11434/api/chat \
  -H 'Content-Type: application/json' \
  -d '{
    "model": "VirtualDeepseekThink",
    "messages": [{"role":"user","content":"Привет"}],
    "stream": true
  }'

# Чат (OpenAI, стрим SSE)
curl -N http://127.0.0.1:11434/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{
    "model": "VirtualDeepseekSearch",
    "messages": [{"role":"user","content":"Что нового?"}],
    "stream": true
  }'
```

## Настройка DSH Desktop Beta

В настройках DSH укажите:
- Base URL: `http://127.0.0.1:11434/v1`
- API Key: любой (не проверяется)
- Модель: одна из 4 (см. выше)

## Плагин Chrome
[DeepSeek Stream Interceptor — Chrome Extension.md](DeepSeek%20Stream%20Interceptor%20%E2%80%94%20Chrome%20Extension.md)

Используется **project 5** (DeepSeek Stream Interceptor v1.8.0).
Установите его в Chrome и откройте `https://chat.deepseek.com/`.
В консоли плагина появится:

```
[DS-INTERCEPT] ✅ plugin registered on http://127.0.0.1:11435
```

В консоли сервера:

```
[PLUGIN] 📩 register: tab=tab-...
[PLUGIN]    url=https://chat.deepseek.com/
```

## Живая перезагрузка config.json

Файл отслеживается через `WatchService`. После правки:

```
[CONFIG] 🔄 перезагружен: port=11434, pluginPort=11435, watchdog=120000, debug=false, models=4
```

**Важно**: смена `port` / `pluginPort` НЕ перезапускает `HttpServer` —
для этого нужен рестарт JVM. А вот `models`, `debug`, `watchdogTimeoutMs`,
`maxFileBytes`, `maxTotalBytes`, `consoleWidth`, `deepseekUrl`,
`stableCompletionIds` — применяются на лету.

## Структура

```
VirtualDeepseekPlagin/
├── pom.xml
├── README.md
└── src/main/java/ru/miacomsoft/
    ├── Main.java
    ├── bridge/
    │   ├── BridgeCommands.java       ← ядро: sendChatStreamWithModes
    │   ├── BridgeConstants.java
    │   ├── BridgeEventsHandler.java
    │   ├── BridgeLogHandler.java
    │   ├── BridgeRouter.java
    │   ├── BridgeTabsHandler.java
    │   ├── BridgeUtils.java
    │   ├── BrowserTab.java
    │   ├── CommandDispatcher.java
    │   ├── ConsoleWriter.java
    │   ├── PendingCommand.java
    │   ├── StreamListener.java
    │   ├── TabRegistry.java
    │   ├── Attachment.java
    │   ├── AjaxRegistry.java
    │   ├── ApiAjaxHandler.java
    │   ├── ApiAjaxEventsHandler.java
    │   └── ApiCommandHandler.java
    ├── ollama/
    │   ├── OllamaConstants.java
    │   ├── OllamaHttpUtils.java
    │   ├── OllamaInputExtractor.java
    │   ├── OllamaRouter.java
    │   ├── OllamaNativeApi.java
    │   └── OllamaV1Api.java
    ├── config/
    │   └── Config.java
    ├── model/
    │   └── ModelCatalog.java
    ├── session/
    │   ├── ChatSession.java
    │   └── SessionManager.java
    └── server/
        ├── PluginConstants.java
        ├── PluginRegistry.java
        ├── PluginEventsHub.java
        ├── PluginRouter.java
        ├── PluginServer.java
        └── handlers/
            ├── HealthHandler.java
            ├── RegisterHandler.java
            ├── HeartbeatHandler.java
            ├── StatusHandler.java
            ├── TokenLimitHandler.java
            └── UnregisterHandler.java
```

## Удалённые классы (были в проекте 4)

- `blitz/*` — нет блиц-менеджера аккаунтов
- `service/BrowserLauncher.java`, `ChromeLauncher.java` — браузер открывает
  пользователь сам
- `storage/*`, `model/Account.java`, `config/BrowserConfig.java`,
  `server/PluginContext.java`, `server/handlers/{Accounts,MarkUsed}Handler.java`
  — нет аккаунтов
- `ui/*` — нет GUI
- `anthropic/*` — DSH Desktop Beta не Anthropic

## Типичные проблемы

### `[PLUGIN]` не появляется в консоли

Chrome-плагин не загрузился или не подключился к 11435.
Проверьте:
- Плагин установлен и включён (`chrome://extensions/`);
- Открыт `https://chat.deepseek.com/`;
- Порт 11435 не занят другим процессом (`netstat -ano | findstr 11435`).

### `[DISPATCHER] нет вкладки 20 сек`

Команда в очередь поступила, но `GET /events` ни одна вкладка не открыла.
Откройте Chrome с плагином — он переподключится и получит команду.

### `[DISPATCHER] timeout: no active browser after 10 minutes`

10 минут ожидания истекли. Клиент получит ошибку. Откройте Chrome
и повторите запрос.

### Модель не распознана

`[MODEL] ⚠ неизвестная модель "XXX" → используется fallback "VirtualDeepseek"`
— опечатка в имени модели. Проверьте `config.json → "models"`.

