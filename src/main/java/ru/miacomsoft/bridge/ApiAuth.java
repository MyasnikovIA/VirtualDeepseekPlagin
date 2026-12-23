package ru.miacomsoft.bridge;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;
import ru.miacomsoft.config.Config;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Проверка API-ключа для Ollama / OpenAI-совместимых эндпоинтов.
 *
 * Логика:
 *   • OPTIONS — всегда пропускаем (CORS preflight).
 *   • Извлекаем ключ из Authorization: Bearer …, x-api-key или api-key.
 *   • Если ключ не передан:
 *       - allowEmptyApiKey=true  → пропускаем;
 *       - allowEmptyApiKey=false → 401.
 *   • Если ключ передан:
 *       - apiKeys пуст      → принимаем любой непустой ключ;
 *       - apiKeys не пуст   → ключ должен быть в списке, иначе 401.
 *
 * Формат ошибки:
 *   /v1/*  → OpenAI-формат: {"error":{"message":...,"type":"invalid_request_error","code":"invalid_api_key"}}
 *   /api/* → Ollama-формат: {"error":"Invalid API key"}
 */
public final class ApiAuth {

    private ApiAuth() {}

    /**
     * Проверить ключ. Если не прошёл — сам отправит 401 и закроет exchange.
     * Возвращает true — можно продолжать обработку запроса.
     */
    public static boolean check(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        if ("OPTIONS".equalsIgnoreCase(method)) return true;

        String key = extractKey(ex);
        Config cfg = Config.get();
        List<String> keys = cfg.getApiKeys();
        boolean allowEmpty = cfg.isAllowEmptyApiKey();

        // Ключ не передан
        if (key == null || key.isEmpty()) {
            if (allowEmpty) return true;
            writeError(ex, 401, "No API key provided");
            return false;
        }

        // Ключ передан, список допустимых пуст — принимаем любой непустой
        if (keys == null || keys.isEmpty()) {
            return true;
        }

        // Ключ передан, список задан — должен быть в списке
        if (keys.contains(key)) {
            return true;
        }

        writeError(ex, 401, "Invalid API key");
        return false;
    }

    public static String extractKey(HttpExchange ex) {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth != null) {
            String a = auth.trim();
            if (a.toLowerCase(Locale.ROOT).startsWith("bearer ")) {
                return a.substring(7).trim();
            }
            if (!a.isEmpty()) return a;
        }
        String xKey = ex.getRequestHeaders().getFirst("x-api-key");
        if (xKey != null && !xKey.trim().isEmpty()) return xKey.trim();

        String apiKey = ex.getRequestHeaders().getFirst("api-key");
        if (apiKey != null && !apiKey.trim().isEmpty()) return apiKey.trim();

        return null;
    }

    private static void writeError(HttpExchange ex, int status, String msg) throws IOException {
        String path = ex.getRequestURI().getPath();
        JSONObject o = new JSONObject();

        if (path != null && path.startsWith("/api/")) {
            // Ollama-формат
            o.put("error", msg);
        } else {
            // OpenAI-формат
            JSONObject inner = new JSONObject();
            inner.put("message", msg);
            inner.put("type", "invalid_request_error");
            inner.put("code", "invalid_api_key");
            o.put("error", inner);
        }

        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        BridgeUtils.setCors(ex);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        ex.close();
    }
}