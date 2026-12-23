package ru.miacomsoft.server.handlers;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;
import ru.miacomsoft.server.PluginConstants;
import ru.miacomsoft.server.PluginEventsHub;
import ru.miacomsoft.server.PluginRegistry;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * GET /api/plugin/health — проверка живости plugin-сервера.
 * Плагин вызывает при старте.
 */
public final class HealthHandler {

    private HealthHandler() {}

    public static void handle(HttpExchange ex) throws IOException {
        PluginEventsHub.setCors(ex);
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1); ex.close(); return;
        }
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            writeError(ex, 405, "method not allowed"); return;
        }

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("service", "virtual-deepseek-plugin-bridge");
        resp.put("version", "1.0.0");
        resp.put("port", PluginConstants.port());
        resp.put("tabsAlive", PluginRegistry.snapshot().size());
        resp.put("serverTime", System.currentTimeMillis());

        writeJson(ex, 200, resp);
    }

    static void writeJson(HttpExchange ex, int status, JSONObject obj) throws IOException {
        byte[] b = obj.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        ex.close();
    }

    static void writeError(HttpExchange ex, int status, String msg) throws IOException {
        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("error", msg == null ? "error" : msg);
        writeJson(ex, status, o);
    }
}