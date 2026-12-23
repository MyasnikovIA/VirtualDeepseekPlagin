package ru.miacomsoft.server;

import com.sun.net.httpserver.HttpServer;

/**
 * Фасад plugin-сервера (порт 11435).
 *
 * Использование из Main:
 *   HttpServer pluginServer = HttpServer.create(new InetSocketAddress(PORT), 0);
 *   pluginServer.setExecutor(Executors.newCachedThreadPool());
 *   PluginServer.register(pluginServer);
 *   pluginServer.start();
 *
 * ensureStarted() — no-op в проекте 6 (нет блиц-менеджера: браузер
 * открывает пользователь вручную). Метод оставлен для совместимости
 * с OllamaNativeApi / OllamaV1Api, которые его вызывают.
 */
public final class PluginServer {

    private PluginServer() {}

    /** Регистрирует все контексты на переданном HttpServer. */
    public static void register(HttpServer server) {
        PluginRouter.register(server);
    }

    /**
     * «По требованию» — в проекте 6 ничего не делает.
     *
     * В проекте 4 здесь был BlitzAccountManager.ensureStarted(),
     * который открывал браузер при первом запросе к LLM. В проекте 6
     * браузер пользователь открывает сам (через ярлык Chrome с плагином).
     *
     * Метод оставлен, потому что OllamaNativeApi и OllamaV1Api его вызывают.
     */
    public static void ensureStarted() {
        // no-op
    }
}