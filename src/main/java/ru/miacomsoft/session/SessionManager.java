package ru.miacomsoft.session;

import org.json.JSONArray;
import org.json.JSONObject;
import ru.miacomsoft.ollama.OllamaInputExtractor;

/**
 * Владелец ChatSession + логика «новый диалог» + кэш режимов DeepSeek.
 */
public final class SessionManager {

    private static final ChatSession SESSION = new ChatSession();

    private static volatile Boolean lastThinking    = null;
    private static volatile Boolean lastSmartSearch = null;

    private SessionManager() {}

    public static ChatSession get() { return SESSION; }

    public static void clearHistory() {
        SESSION.clearHistory();
    }

    public static void addMessage(String role, String content) {
        SESSION.addMessage(role, content);
    }

    public static int getHistorySize() {
        return SESSION.getHistorySize();
    }

    /**
     * Детектор нового диалога.
     * Служебные [model changed: ...] сообщения НЕ считаются пользовательскими.
     */
    public static boolean resetIfNewDialog(JSONArray messages) {
        if (messages == null) return false;

        int userMsgCount = 0;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            if (!"user".equals(m.optString("role"))) continue;

            String text = OllamaInputExtractor.extractMessageText(m);
            if (OllamaInputExtractor.isOnlyModelChanged(text)) {
                continue; // служебное сообщение смены модели — игнорируем
            }
            userMsgCount++;
        }

        if (userMsgCount <= 1 && SESSION.getHistorySize() > 0) {
            SESSION.clearHistory();
            return true;
        }
        return false;
    }

    public static Boolean getLastThinking()    { return lastThinking; }
    public static Boolean getLastSmartSearch() { return lastSmartSearch; }

    public static void setLastThinking(Boolean v)    { lastThinking = v; }
    public static void setLastSmartSearch(Boolean v) { lastSmartSearch = v; }

    public static void resetModeState() {
        lastThinking    = null;
        lastSmartSearch = null;
    }
}