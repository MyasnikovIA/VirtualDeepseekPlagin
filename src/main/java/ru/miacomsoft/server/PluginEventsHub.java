package ru.miacomsoft.server;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * GET /api/plugin/events?tabId=…  — SSE-канал «сервер → плагин».
 *
 * В проекте 6 этот канал используется для:
 *   • account-updated / account-deleted (информационно),
 *   • closeTab — при получении token-limit на 11434 или /api/plugin/token-limit.
 *
 * Плагин (project 5) просто логирует события — реального влияния на UI нет.
 */
public final class PluginEventsHub {

    private PluginEventsHub() {}

    public static void handle(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1); ex.close(); return;
        }
        String tabId = queryParam(ex.getRequestURI().getQuery(), "tabId");
        if (tabId == null || tabId.isBlank()) {
            ex.sendResponseHeaders(400, -1); ex.close(); return;
        }

        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection", "keep-alive");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();

        PluginRegistry.TabEntry tab = PluginRegistry.get(tabId);
        if (tab == null) {
            tab = PluginRegistry.register(tabId, null, null, null, null);
        }

        try {
            os.write(": plugin-connected\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();

            while (true) {
                String cmd = tab.outbound.poll(
                        PluginConstants.SSE_PING_INTERVAL_MS, TimeUnit.MILLISECONDS);
                if (cmd == null) {
                    os.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                } else {
                    os.write(("data: " + cmd + "\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                }
                os.flush();
                if (!tab.isAlive()) break;
            }
        } catch (InterruptedException ignored) {
        } catch (IOException ignored) {
        } finally {
            try { ex.close(); } catch (Exception ignore) {}
        }
    }

    // ---------- helpers ----------
    public static void setCors(HttpExchange ex) {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
    }

    public static String queryParam(String query, String key) {
        if (query == null) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            if (pair.substring(0, eq).equals(key)) {
                try {
                    return java.net.URLDecoder.decode(
                            pair.substring(eq + 1), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    return pair.substring(eq + 1);
                }
            }
        }
        return null;
    }
}