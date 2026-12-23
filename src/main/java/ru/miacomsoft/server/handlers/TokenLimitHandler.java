package ru.miacomsoft.server.handlers;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;
import ru.miacomsoft.server.PluginEventsHub;
import ru.miacomsoft.server.PluginRegistry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * POST /api/plugin/token-limit — плагин сообщает, что у вкладки
 * закончился лимит токенов.
 *
 * Тело: { "tabId": "tab-…", "resetOn": "3h" }
 *
 * В проекте 6 нет аккаунтов — просто:
 *   1) логируем,
 *   2) шлём closeTab через SSE plugin-канал (плагин закроет вкладку).
 *
 * ВАЖНО: основной канал для token-limit — 11434 /log (level="token-limit").
 * Здесь — дублирующий, для совместимости с плагином (project 5).
 */
public final class TokenLimitHandler {

    private TokenLimitHandler() {}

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

        String tabId   = req.optString("tabId", "").trim();
        String resetOn = req.optString("resetOn", "");
        if (tabId.isEmpty()) {
            HealthHandler.writeError(ex, 400, "empty 'tabId'"); return;
        }

        PluginRegistry.TabEntry tab = PluginRegistry.get(tabId);
        System.out.println("[PLUGIN] token-limit tab=" + tabId
                + (tab != null && tab.accountId != null
                ? " account=" + tab.accountId : "")
                + " resetOn=" + (resetOn.isEmpty() ? "?" : resetOn));

        // Шлём closeTab через plugin-SSE — плагин сам закроет вкладку.
        try {
            JSONObject cmd = new JSONObject();
            cmd.put("type", "closeTab");
            cmd.put("tabId", tabId);
            PluginRegistry.broadcast(cmd.toString());
        } catch (Exception ignored) {}

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("tabId", tabId);
        resp.put("acknowledged", true);
        HealthHandler.writeJson(ex, 200, resp);
    }
}