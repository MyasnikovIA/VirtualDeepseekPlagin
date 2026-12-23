package ru.miacomsoft.server.handlers;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;
import ru.miacomsoft.server.PluginEventsHub;
import ru.miacomsoft.server.PluginRegistry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * POST /api/plugin/heartbeat — сердцебиение от плагина.
 *
 * Тело: { "tabId": "tab-…", "loggedIn": true|false, "url": "...", "tokenLeft": 12345 }
 * Ответ: { "ok": true, "alive": true }
 */
public final class HeartbeatHandler {

    private HeartbeatHandler() {}

    public static void handle(HttpExchange ex) throws IOException {
        PluginEventsHub.setCors(ex);
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1); ex.close(); return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            HealthHandler.writeError(ex, 405, "method not allowed"); return;
        }

        String raw;
        try (InputStream is = ex.getRequestBody()) {
            raw = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }

        JSONObject req;
        try { req = new JSONObject(raw); }
        catch (Exception e) {
            HealthHandler.writeError(ex, 400, "invalid json"); return;
        }

        String tabId = req.optString("tabId", "").trim();
        if (tabId.isEmpty()) {
            HealthHandler.writeError(ex, 400, "empty 'tabId'"); return;
        }

        PluginRegistry.TabEntry tab = PluginRegistry.get(tabId);
        if (tab == null) {
            // lazy-register: плагин мог стартовать раньше сервера
            tab = PluginRegistry.register(tabId, null, null,
                    req.optString("url", ""), null);
        }
        PluginRegistry.heartbeat(tabId);

        if (req.has("loggedIn")) tab.loggedIn = req.optBoolean("loggedIn");
        if (req.has("url"))      tab.url      = req.optString("url", tab.url);

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("alive", tab.isAlive());
        HealthHandler.writeJson(ex, 200, resp);
    }
}