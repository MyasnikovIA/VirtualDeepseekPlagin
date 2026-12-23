package ru.miacomsoft.server;

import com.sun.net.httpserver.HttpServer;
import ru.miacomsoft.server.handlers.*;

/**
 * Регистрация всех эндпоинтов plugin-сервера (порт 11435).
 */
public final class PluginRouter {

    private PluginRouter() {}

    public static void register(HttpServer server) {
        // служебное
        server.createContext("/api/plugin/health",      HealthHandler::handle);

        // от плагина к серверу
        server.createContext("/api/plugin/register",    RegisterHandler::handle);
        server.createContext("/api/plugin/heartbeat",   HeartbeatHandler::handle);
        server.createContext("/api/plugin/status",      StatusHandler::handle);
        server.createContext("/api/plugin/token-limit", TokenLimitHandler::handle);
        server.createContext("/api/plugin/unregister",  UnregisterHandler::handle);

        // от сервера к плагину (SSE)
        server.createContext("/api/plugin/events",      PluginEventsHub::handle);
    }
}