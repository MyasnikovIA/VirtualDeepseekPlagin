package ru.miacomsoft.ollama;

import org.json.JSONArray;
import org.json.JSONObject;
import ru.miacomsoft.bridge.Attachment;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Сборщик «агентного» промпта для DeepSeek.
 *
 * DSH Desktop Beta (OpenAI-совместимый агент) присылает в /v1/chat/completions:
 *   • messages[] — system, user, assistant (с tool_calls), tool (результаты);
 *   • tools[]    — JSON-схемы доступных инструментов.
 *
 * Веб-версия chat.deepseek.com НЕ понимает role="tool" и tools[].
 * Поэтому здесь всё склеивается в единый текстовый промпт и снабжается
 * жёсткой инструкцией:
 *
 *   чтобы вызвать инструмент, выведи ровно один/несколько блоков:
 *     <tool_call>{"name":"TOOL_NAME","arguments":{...}}</tool_call>
 *
 * Парсер ответа (ToolCallParser, часть 2) вырежет этот блок из текста и
 * вернёт клиенту стандартные OpenAI tool_calls.
 *
 * ─── Что здесь учитывается ──────────────────────────────────────
 *  1) Удаляются <system-reminder>...</system-reminder> и [model changed: ...]
 *     из любых текстов (чтобы не улетали в чат).
 *  2) В промпт попадает ВСЯ история, включая assistant.tool_calls и role="tool".
 *  3) Если последнее сообщение role="tool" — это продолжение агентного цикла
 *     (isToolContinuation = true), в конце добавляется напоминание
 *     «вызови следующий инструмент или дай финальный ответ».
 *  4) Вложения (attachments) собираются из всех user-сообщений истории
 *     (дедупликация по имени+размеру), чтобы при fresh-чате картинки/файлы
 *     не терялись.
 *  5) Если запрос НЕ агентный (нет tools[], нет role=tool, нет tool_calls)
 *     — build() всё равно может использоваться, но isAgentRequest() = false,
 *     и OllamaV1Api сохранит прежнее поведение (последний user).
 * ────────────────────────────────────────────────────────────────
 */
public final class AgentPromptBuilder {

    private AgentPromptBuilder() {}

    // ---------- регулярные выражения очистки ----------
    private static final Pattern SYSTEM_REMINDER_RE =
            Pattern.compile("(?is)<system-reminder>.*?</system-reminder>");

    private static final Pattern MODEL_CHANGED_RE =
            Pattern.compile("(?is)\\[model\\s+changed\\s*:[^\\]]*\\]");

    // ---------- результат сборки ----------
    public static final class AgentPrompt {
        /** Полный текст промпта для DeepSeek. */
        public String prompt = "";

        /** Имена доступных инструментов (для ToolCallParser). */
        public final Set<String> toolNames = new LinkedHashSet<>();

        /** Был ли в запросе блок tools[]. */
        public boolean hasTools = false;

        /** Последнее сообщение — role="tool" (продолжение агентного цикла). */
        public boolean isToolContinuation = false;

        /** В запросе были tool_calls у assistant (значит, цикл уже идёт). */
        public boolean hasToolHistory = false;

        /** Сообщение было только служебным ([model changed] / system-reminder). */
        public boolean syntheticOnly = false;

        /** Вложения из всех user-сообщений истории. */
        public final List<Attachment> attachments = new ArrayList<>();

        public boolean hasContent() {
            return !syntheticOnly && (prompt != null && !prompt.trim().isEmpty());
        }
    }

    // ============================================================
    //  Очистка текста
    // ============================================================
    public static String stripSystemReminders(String text) {
        if (text == null || text.isEmpty()) return text;
        return SYSTEM_REMINDER_RE.matcher(text).replaceAll("").trim();
    }

    public static String stripModelChanged(String text) {
        if (text == null || text.isEmpty()) return text;
        return MODEL_CHANGED_RE.matcher(text).replaceAll("").trim();
    }

    public static String cleanText(String text) {
        if (text == null) return "";
        String s = stripSystemReminders(text);
        s = stripModelChanged(s);
        s = s.replaceAll("\\n{3,}", "\n\n").trim();
        return s;
    }

    // ============================================================
    //  Определение «это агентный запрос?»
    // ============================================================
    public static boolean isAgentRequest(JSONObject req) {
        if (req == null) return false;

        JSONArray tools = req.optJSONArray("tools");
        if (tools != null && tools.length() > 0) return true;

        JSONArray functions = req.optJSONArray("functions");
        if (functions != null && functions.length() > 0) return true;

        JSONArray msgs = req.optJSONArray("messages");
        if (msgs != null) {
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "");
                if ("tool".equals(role)) return true;
                JSONArray tc = m.optJSONArray("tool_calls");
                if (tc != null && tc.length() > 0) return true;
            }
        }
        return false;
    }

    // ============================================================
    //  Сборка агентного промпта
    // ============================================================
    public static AgentPrompt build(JSONObject req) {
        AgentPrompt out = new AgentPrompt();
        if (req == null) {
            out.syntheticOnly = true;
            return out;
        }

        JSONArray messages = req.optJSONArray("messages");
        if (messages == null) {
            out.syntheticOnly = true;
            return out;
        }

        // ---------- 1) tools[] ----------
        String toolsBlock = buildToolsBlock(req, out);

        // ---------- 2) сообщения ----------
        StringBuilder sb = new StringBuilder();

        boolean anyRealContent = false;
        String lastRole = "";
        int userMsgCount = 0;

        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;

            String role = m.optString("role", "");
            if (role.isEmpty()) continue;
            lastRole = role;

            if ("system".equals(role) || "developer".equals(role)) {
                String text = cleanText(extractText(m));
                if (!text.isEmpty()) {
                    sb.append("System: ").append(text).append("\n\n");
                    anyRealContent = true;
                }
                continue;
            }

            if ("user".equals(role)) {
                String raw = extractText(m);
                String text = cleanText(raw);
                List<Attachment> atts = extractAttachmentsFromMessage(m);

                if (text.isEmpty() && atts.isEmpty()) {
                    // чисто служебное сообщение ([model changed] / system-reminder)
                    continue;
                }

                if (!text.isEmpty()) {
                    sb.append("User: ").append(text).append("\n");
                    anyRealContent = true;
                    userMsgCount++;
                }
                if (!atts.isEmpty()) {
                    sb.append("User attached file(s): ");
                    for (int k = 0; k < atts.size(); k++) {
                        if (k > 0) sb.append(", ");
                        sb.append(atts.get(k).name);
                        addAttachmentUnique(out.attachments, atts.get(k));
                    }
                    sb.append("\n");
                    anyRealContent = true;
                    userMsgCount++;
                }
                sb.append("\n");
                continue;
            }

            if ("assistant".equals(role)) {
                JSONArray toolCalls = m.optJSONArray("tool_calls");
                String text = cleanText(extractText(m));

                if (toolCalls != null && toolCalls.length() > 0) {
                    out.hasToolHistory = true;
                    sb.append("Assistant (tool_calls):\n");
                    for (int k = 0; k < toolCalls.length(); k++) {
                        JSONObject tc = toolCalls.optJSONObject(k);
                        if (tc == null) continue;
                        sb.append(serializeToolCall(tc)).append("\n");
                    }
                    if (!text.isEmpty()) {
                        sb.append("Assistant text: ").append(text).append("\n");
                    }
                    sb.append("\n");
                    anyRealContent = true;
                    continue;
                }

                if (!text.isEmpty()) {
                    sb.append("Assistant: ").append(text).append("\n\n");
                    anyRealContent = true;
                }
                continue;
            }

            if ("tool".equals(role) || "function".equals(role)) {
                String text = cleanText(extractText(m));
                String toolName = m.optString("name", "");
                String callId   = m.optString("tool_call_id", "");
                if (toolName.isEmpty()) toolName = "tool";
                if (text.length() > 8000) text = text.substring(0, 8000) + "\n… [truncated]";

                sb.append("Tool result");
                if (!callId.isEmpty()) sb.append(" [id=").append(callId).append("]");
                sb.append(" [name=").append(toolName).append("]:\n");
                sb.append(text).append("\n\n");
                anyRealContent = true;
                continue;
            }

            // неизвестная роль — пропускаем
        }

        out.isToolContinuation = "tool".equals(lastRole) || "function".equals(lastRole);

        if (!anyRealContent) {
            out.syntheticOnly = true;
            return out;
        }

        // ---------- 3) финальная сборка ----------
        StringBuilder prompt = new StringBuilder();

        // 3.1. Агентная инструкция вверху (если есть tools)
        if (!toolsBlock.isEmpty()) {
            prompt.append("========== AGENT TOOL PROTOCOL ==========\n");
            prompt.append("You are an agent with access to external tools executed by the user's client.\n");
            prompt.append("To call a tool, output ONLY one or more blocks of exactly this form:\n");
            prompt.append("<tool_call>{\"name\":\"TOOL_NAME\",\"arguments\":{...}}</tool_call>\n");
            prompt.append("Rules:\n");
            prompt.append("  • Do NOT wrap <tool_call> in markdown code fences (```).\n");
            prompt.append("  • \"arguments\" MUST be a valid JSON object matching the tool schema.\n");
            prompt.append("  • You may output several <tool_call> blocks in one message.\n");
            prompt.append("  • If no tool is needed, answer normally in Markdown.\n");
            prompt.append("  • Never claim you cannot write files or run commands — you MUST use the provided tools.\n\n");
            prompt.append(toolsBlock).append("\n");
            prompt.append("========== END AGENT TOOL PROTOCOL ==========\n\n");
        }

        // 3.2. История
        prompt.append(sb.toString().trim()).append("\n\n");

        // 3.3. Финальный толчок, если это продолжение после tool
        if (out.isToolContinuation) {
            prompt.append("[AGENT NEXT STEP]\n");
            prompt.append("Analyze the tool result above. If you need another tool, output <tool_call>...</tool_call>. ");
            prompt.append("Otherwise provide the final answer to the user.\n");
        }

        out.prompt = prompt.toString().trim();
        out.hasTools = !toolsBlock.isEmpty();
        return out;
    }

    // ============================================================
    //  tools[] → текст
    // ============================================================
    private static String buildToolsBlock(JSONObject req, AgentPrompt out) {
        JSONArray arr = req.optJSONArray("tools");
        if (arr == null || arr.length() == 0) {
            arr = req.optJSONArray("functions");
        }
        if (arr == null || arr.length() == 0) return "";

        StringBuilder sb = new StringBuilder();
        sb.append("Available tools:\n");

        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t == null) continue;

            JSONObject fn = t.optJSONObject("function");
            if (fn == null) fn = t; // Ollama-формат может быть без обёртки function

            String name = fn.optString("name", "").trim();
            if (name.isEmpty()) continue;

            out.toolNames.add(name);

            String desc = fn.optString("description", "");
            JSONObject params = fn.optJSONObject("parameters");
            if (params == null) params = fn.optJSONObject("input_schema");
            if (params == null) params = new JSONObject();

            sb.append("- ").append(name);
            if (!desc.isEmpty()) sb.append(": ").append(desc.replace('\n', ' '));
            sb.append("\n  parameters: ").append(params.toString()).append("\n");
        }
        return sb.toString();
    }

    // ============================================================
    //  Сериализация assistant.tool_calls
    // ============================================================
    private static String serializeToolCall(JSONObject tc) {
        JSONObject fn = tc.optJSONObject("function");
        if (fn == null) fn = tc;

        String name = fn.optString("name", "tool");
        Object argsObj = fn.opt("arguments");

        String argsJson;
        if (argsObj instanceof String) {
            argsJson = (String) argsObj;
            if (argsJson.trim().isEmpty()) argsJson = "{}";
        } else if (argsObj != null) {
            argsJson = argsObj.toString();
        } else {
            argsJson = "{}";
        }

        // Собираем в тот же формат <tool_call>, что ожидаем от модели
        JSONObject wrapper = new JSONObject();
        wrapper.put("name", name);
        try {
            wrapper.put("arguments", new JSONObject(argsJson));
        } catch (Exception e) {
            wrapper.put("arguments", argsJson);
        }
        return "<tool_call>" + wrapper.toString() + "</tool_call>";
    }

    // ============================================================
    //  Извлечение текста из content (string | parts[])
    // ============================================================
    private static String extractText(JSONObject msg) {
        if (msg == null) return "";
        Object content = msg.opt("content");
        if (content == null || content == JSONObject.NULL) return "";

        if (content instanceof String) return (String) content;

        if (content instanceof JSONArray) {
            JSONArray parts = (JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                Object po = parts.opt(i);
                if (po instanceof String) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append((String) po);
                    continue;
                }
                if (!(po instanceof JSONObject)) continue;
                JSONObject p = (JSONObject) po;
                String type = p.optString("type", "");
                if ("text".equals(type) || "input_text".equals(type) || "output_text".equals(type)) {
                    String t = p.optString("text", "");
                    if (!t.isEmpty()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(t);
                    }
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    // ============================================================
    //  Извлечение вложений из user-сообщения
    // ============================================================
    private static List<Attachment> extractAttachmentsFromMessage(JSONObject userMsg) {
        List<Attachment> out = new ArrayList<>();
        if (userMsg == null) return out;

        Object content = userMsg.opt("content");
        if (content instanceof JSONArray) {
            JSONArray parts = (JSONArray) content;
            for (int i = 0; i < parts.length(); i++) {
                Object po = parts.opt(i);
                if (!(po instanceof JSONObject)) continue;
                JSONObject p = (JSONObject) po;
                String type = p.optString("type", "");

                if ("image_url".equals(type) || "input_image".equals(type)) {
                    Object imgObj = p.opt("image_url");
                    String url = null;
                    if (imgObj instanceof JSONObject) {
                        url = ((JSONObject) imgObj).optString("url", null);
                    } else if (imgObj instanceof String) {
                        url = (String) imgObj;
                    }
                    if (url != null && url.startsWith("data:")) {
                        Attachment a = OllamaInputExtractor.parseDataUrl(url, "image");
                        if (a != null) out.add(a);
                    }
                } else if ("image".equals(type)) {
                    Object srcObj = p.opt("source");
                    if (srcObj instanceof JSONObject) {
                        JSONObject src = (JSONObject) srcObj;
                        if ("base64".equals(src.optString("type"))) {
                            String data  = src.optString("data", "");
                            String media = src.optString("media_type", "image/png");
                            if (!data.isEmpty()) {
                                String ext = media.contains("/")
                                        ? media.substring(media.indexOf('/') + 1)
                                        : "png";
                                out.add(new Attachment("image." + ext, media, data));
                            }
                        }
                    }
                } else if ("file".equals(type)) {
                    Object fObj = p.opt("file");
                    if (fObj instanceof JSONObject) {
                        JSONObject f = (JSONObject) fObj;
                        String data = f.optString("dataBase64", "");
                        if (!data.isEmpty()) {
                            String name = f.optString("name", "");
                            if (name.isEmpty()) name = f.optString("filename", "");
                            if (name.isEmpty()) name = "file.bin";

                            String mime = f.optString("mimeType", "");
                            if (mime.isEmpty()) mime = f.optString("mime_type", "");
                            if (mime.isEmpty()) mime = OllamaInputExtractor.guessMimeByName(name);
                            int semi = mime.indexOf(';');
                            if (semi > 0) mime = mime.substring(0, semi).trim();

                            out.add(new Attachment(name, mime, data));
                        }
                    }
                }
            }
        }

        JSONArray imgs = userMsg.optJSONArray("images");
        if (imgs != null) {
            for (int i = 0; i < imgs.length(); i++) {
                String b64 = imgs.optString(i, "");
                if (!b64.isEmpty()) {
                    String clean = b64.startsWith("data:")
                            ? OllamaInputExtractor.stripDataUrl(b64) : b64;
                    out.add(new Attachment(
                            "image-" + (i + 1) + ".png", "image/png", clean));
                }
            }
        }
        return out;
    }

    private static void addAttachmentUnique(List<Attachment> list, Attachment a) {
        if (a == null) return;
        String key = (a.name == null ? "" : a.name) + "|"
                + (a.dataBase64 == null ? 0 : a.dataBase64.length());
        for (Attachment x : list) {
            String k2 = (x.name == null ? "" : x.name) + "|"
                    + (x.dataBase64 == null ? 0 : x.dataBase64.length());
            if (key.equals(k2)) return;
        }
        list.add(a);
    }
}