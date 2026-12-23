package ru.miacomsoft.server.handlers;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;
import ru.miacomsoft.server.PluginEventsHub;
import ru.miacomsoft.server.PluginRegistry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * POST /api/plugin/unregister — вкладка закрывается (pagehide).
 *
 * Тело: { "tabId": "tab-…", "reason": "pagehide" | "logout" | "…" }
 */
public final class UnregisterHandler {

    private UnregisterHandler() {}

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
        String reason = req.optString("reason", "");

        System.out.println("[PLUGIN] unregister tab=" + tabId
                + (reason.isEmpty() ? "" : " (" + reason + ")"));

        PluginRegistry.unregister(tabId);

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("tabId", tabId);
        HealthHandler.writeJson(ex, 200, resp);
    }
}