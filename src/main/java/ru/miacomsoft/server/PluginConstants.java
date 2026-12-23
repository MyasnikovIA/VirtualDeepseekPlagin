package ru.miacomsoft.server;

import ru.miacomsoft.config.Config;

/**
 * Константы сервера регистрации Chrome-плагина (порт 11435).
 *
 * ─── ИСПРАВЛЕНИЕ ────────────────────────────────────────────────
 *  Добавлен метод ollamaBaseUrl() — он используется в:
 *    • BridgeLogHandler.accountIdOf() — при логировании ошибок;
 *    • PluginServer.ensureStarted() — как дефолтный URL (no-op);
 *    • потенциальном внешнем коде, который ожидает этот метод
 *      (был в проекте 4).
 * ────────────────────────────────────────────────────────────────
 */
public final class PluginConstants {

    /** Как долго вкладка считается «живой» после heartbeat. */
    public static final long HEARTBEAT_TTL_MS = 60_000L;

    /** Как часто шлём ": ping" в SSE, чтобы прокси не рвали соединение. */
    public static final long SSE_PING_INTERVAL_MS = 15_000L;

    private PluginConstants() {}

    /** Текущий порт plugin-сервера (читается из Config динамически). */
    public static int port() {
        return Config.get().getPluginPort();
    }

    /** Текущий порт Ollama-сервера (читается из Config динамически). */
    public static int ollamaPort() {
        return Config.get().getPort();
    }

    /** Базовый URL plugin-сервера (для логов). */
    public static String pluginBaseUrl() {
        return "http://127.0.0.1:" + port();
    }

    /**
     * Базовый URL Ollama-сервера (для логов и bridge-параметров).
     * Дублирует OllamaConstants.PORT, но через Config — чтобы
     * переживать живую перезагрузку.
     */
    public static String ollamaBaseUrl() {
        return "http://127.0.0.1:" + ollamaPort();
    }
}