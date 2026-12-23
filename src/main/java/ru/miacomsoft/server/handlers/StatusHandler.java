package ru.miacomsoft.server.handlers;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;
import ru.miacomsoft.server.PluginEventsHub;
import ru.miacomsoft.server.PluginRegistry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * POST /api/plugin/status — статус вкладки (loggedIn, url, streaming, …).
 *
 * Тело: { "tabId": "tab-…", "loggedIn": true, "url": "...", "streaming": false, ... }
 * Ответ: { "ok": true, "changed": [...] }
 */
public final class StatusHandler {

    private StatusHandler() {}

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
            tab = PluginRegistry.register(tabId, null, null, null, null);
        }
        PluginRegistry.heartbeat(tabId);

        org.json.JSONArray changed = new org.json.JSONArray();

        String newAcc = req.has("accountId") && !req.isNull("accountId")
                ? req.optString("accountId") : null;
        if (req.has("accountId")
                && !java.util.Objects.equals(tab.accountId, newAcc)) {
            tab.accountId = newAcc;
            changed.put("accountId");
        }

        String newEmail = req.has("email") && !req.isNull("email")
                ? req.optString("email") : null;
        if (newEmail != null
                && !java.util.Objects.equals(tab.email, newEmail)) {
            tab.email = newEmail;
            changed.put("email");
        }

        String newUrl = req.optString("url", null);
        if (newUrl != null && !newUrl.equals(tab.url)) {
            tab.url = newUrl;
            changed.put("url");
        }

        if (req.has("loggedIn")) {
            boolean newVal = req.optBoolean("loggedIn");
            if (tab.loggedIn != newVal) {
                tab.loggedIn = newVal;
                changed.put("loggedIn");
            }
        }

        if (changed.length() > 0) {
            System.out.println("[PLUGIN] status tab=" + tabId
                    + " changed=" + changed
                    + " loggedIn=" + tab.loggedIn);
        }

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("changed", changed);
        HealthHandler.writeJson(ex, 200, resp);
    }
}