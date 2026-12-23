package ru.miacomsoft.ollama;

import ru.miacomsoft.config.Config;
import ru.miacomsoft.model.ModelCatalog;

import java.util.List;

/**
 * Константы эмуляции Ollama / OpenAI-совместимого API.
 *
 * Значения могут перезаписываться из Config (при старте и при живой
 * перезагрузке config.json — см. Config.startWatcher()).
 */
public final class OllamaConstants {

    /** «Главная» модель (fallback, если клиент не указал). */
    public static volatile String MODEL_NAME = "VirtualDeepseek";

    /** Отладка: печатать входящие JSON-запросы в консоль. */
    public static volatile boolean DEBUG = false;

    /** Порт основного API (Ollama + OpenAI + Bridge). */
    public static volatile int PORT = 11434;

    /** Порт сервера регистрации Chrome-плагина. */
    public static volatile int PLUGIN_PORT = 11435;

    public static final String MODIFIED_AT   = "2024-01-01T00:00:00Z";
    public static final String DIGEST        =
            "sha256:0000000000000000000000000000000000000000000000000000000000000000";
    public static final long   CREATED_EPOCH = 1704067200L;

    /** Максимальная длина тела запроса, которую печатаем целиком. */
    public static final int LOG_BODY_MAX = 4000;

    private OllamaConstants() {}

    /**
     * Применить значения из Config. Вызывать один раз при старте
     * и при каждой перезагрузке config.json.
     */
    public static void applyFromConfig() {
        Config c = Config.get();
        if (System.getProperty("ds.debug") != null) {
            DEBUG = Boolean.parseBoolean(System.getProperty("ds.debug"));
        } else {
            DEBUG = c.isDebug();
        }
        MODEL_NAME  = ModelCatalog.firstModelName();
        PORT        = c.getPort();
        PLUGIN_PORT = c.getPluginPort();
    }

    /** Актуальный список моделей (перечитывается из Config). */
    public static List<Config.ModelSpec> MODELS() {
        return ModelCatalog.models();
    }
}