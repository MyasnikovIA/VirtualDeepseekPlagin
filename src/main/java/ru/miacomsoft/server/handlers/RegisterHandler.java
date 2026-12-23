package ru.miacomsoft.server.handlers;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;
import ru.miacomsoft.server.PluginConstants;
import ru.miacomsoft.server.PluginEventsHub;
import ru.miacomsoft.server.PluginRegistry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * POST /api/plugin/register — регистрация вкладки плагина.
 *
 * Тело:
 *   {
 *     "tabId":         "tab-<uuid>",
 *     "accountId":     "<uuid>" | null,
 *     "email":         "user@outlook.com" | null,
 *     "url":           "https://chat.deepseek.com/",
 *     "userAgent":     "Mozilla/5.0 ...",
 *     "pluginVersion": "1.8.0"
 *   }
 *
 * Ответ:
 *   {
 *     "ok": true,
 *     "tabId": "...",
 *     "accountId": "..." | null,
 *     "heartbeatTtlMs": 60000,
 *     "serverAck": true,
 *     "pluginExpected": true,
 *     "registerAcceptedAt": <ms>
 *   }
 */
public final class RegisterHandler {

    private RegisterHandler() {}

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

        String accountId = req.optString("accountId", null);
        if (accountId != null && accountId.isBlank()) accountId = null;

        String email     = req.optString("email", null);
        String url       = req.optString("url", "");
        String userAgent = req.optString("userAgent", "");
        String pluginVersion = req.optString("pluginVersion", "");

        PluginRegistry.register(tabId, accountId, email, url, userAgent);

        System.out.println("[PLUGIN] 📩 register: tab=" + tabId);
        System.out.println("[PLUGIN]    account=" + (accountId == null ? "—" : accountId));
        System.out.println("[PLUGIN]    email=" + (email == null ? "—" : email));
        System.out.println("[PLUGIN]    url=" + (url == null || url.isEmpty() ? "—" : url));
        if (!pluginVersion.isEmpty()) {
            System.out.println("[PLUGIN]    version=" + pluginVersion);
        }

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("tabId", tabId);
        resp.put("accountId", accountId == null ? JSONObject.NULL : accountId);
        resp.put("heartbeatTtlMs", PluginConstants.HEARTBEAT_TTL_MS);
        resp.put("serverAck", true);
        resp.put("pluginExpected", true);
        resp.put("registerAcceptedAt", System.currentTimeMillis());

        HealthHandler.writeJson(ex, 200, resp);
    }
}