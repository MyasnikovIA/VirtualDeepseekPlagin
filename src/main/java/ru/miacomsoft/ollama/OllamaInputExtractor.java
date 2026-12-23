package ru.miacomsoft.ollama;

import org.json.JSONArray;
import org.json.JSONObject;
import ru.miacomsoft.bridge.Attachment;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Извлечение пользовательского ввода из запросов Ollama/OpenAI.
 *
 * Очищает служебные вставки клиента DSH Desktop Beta:
 *   • [model changed: ...]
 *   • <system-reminder>...</system-reminder>
 *
 * Если сообщение состояло только из служебных блоков — syntheticOnly = true,
 * запрос не отправляется в веб-чат DeepSeek.
 */
public final class OllamaInputExtractor {

    private OllamaInputExtractor() {}

    private static final Pattern MODEL_CHANGED_PATTERN =
            Pattern.compile("(?is)\\[model\\s+changed\\s*:[^\\]]*\\]");

    private static final Pattern SYSTEM_REMINDER_PATTERN =
            Pattern.compile("(?is)<system-reminder>.*?</system-reminder>");

    public static class UserInput {
        public String text = "";
        public final List<Attachment> attachments = new ArrayList<>();
        public boolean syntheticOnly = false;

        public boolean hasContent() {
            return (text != null && !text.trim().isEmpty()) || !attachments.isEmpty();
        }
    }

    /** Удаляет [model changed: ...] и <system-reminder>…</system-reminder>. */
    public static String cleanText(String text) {
        if (text == null || text.isEmpty()) return text;
        String s = MODEL_CHANGED_PATTERN.matcher(text).replaceAll("");
        s = SYSTEM_REMINDER_PATTERN.matcher(s).replaceAll("");
        s = s.replaceAll("\\n{3,}", "\n\n").trim();
        return s;
    }

    /** Обратная совместимость: удаляет только [model changed: ...]. */
    public static String stripModelChanged(String text) {
        if (text == null || text.isEmpty()) return text;
        return MODEL_CHANGED_PATTERN.matcher(text).replaceAll("").trim();
    }

    /** Удаляет только <system-reminder>…</system-reminder>. */
    public static String stripSystemReminders(String text) {
        if (text == null || text.isEmpty()) return text;
        return SYSTEM_REMINDER_PATTERN.matcher(text).replaceAll("").trim();
    }

    /** true, если в тексте был [model changed: ...] или <system-reminder>. */
    public static boolean hasSyntheticMarkers(String text) {
        if (text == null) return false;
        return MODEL_CHANGED_PATTERN.matcher(text).find()
                || SYSTEM_REMINDER_PATTERN.matcher(text).find();
    }

    /** true, если после удаления служебных блоков текст пуст (но маркеры были). */
    public static boolean isOnlySynthetic(String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.isEmpty()) return false;
        if (!hasSyntheticMarkers(t)) return false;
        return cleanText(t).isEmpty();
    }

    /** Обратная совместимость. */
    public static boolean isOnlyModelChanged(String text) {
        return isOnlySynthetic(text);
    }

    /** Сырой текст сообщения (string | parts[]) без очистки. */
    public static String extractMessageText(JSONObject msg) {
        if (msg == null) return "";
        Object content = msg.opt("content");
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
                if ("text".equals(type) || "input_text".equals(type)
                        || "output_text".equals(type)) {
                    String t = p.optString("text", "");
                    if (!t.isEmpty()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(t);
                    }
                }
            }
            return sb.toString();
        }
        return "";
    }

    public static UserInput extractUserInput(JSONObject req) {
        UserInput out = new UserInput();
        if (req == null || !req.has("messages")) return out;
        JSONArray msgs = req.optJSONArray("messages");
        if (msgs == null) return out;

        boolean sawSynthetic = false;

        for (int i = msgs.length() - 1; i >= 0; i--) {
            Object mo = msgs.opt(i);
            if (!(mo instanceof JSONObject)) continue;
            JSONObject m = (JSONObject) mo;
            String role = m.optString("role", "");

            if (!"user".equals(role)) {
                if (sawSynthetic) break;
                continue;
            }

            UserInput candidate = parseUserMessage(m);
            String rawText = candidate.text;
            candidate.text = cleanText(rawText);

            if (candidate.hasContent()) {
                out.text = candidate.text;
                out.attachments.addAll(candidate.attachments);
                out.syntheticOnly = false;
                return out;
            }

            if (isOnlySynthetic(rawText)) {
                sawSynthetic = true;
                continue;
            }

            if (sawSynthetic) break;
        }

        if (sawSynthetic) {
            out.syntheticOnly = true;
        }
        return out;
    }

    private static UserInput parseUserMessage(JSONObject userMsg) {
        UserInput out = new UserInput();
        out.text = extractMessageText(userMsg);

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
                        Attachment a = parseDataUrl(url, "image");
                        if (a != null) out.attachments.add(a);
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
                                out.attachments.add(new Attachment(
                                        "image." + ext, media, data));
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
                            if (mime.isEmpty()) mime = guessMimeByName(name);

                            int semi = mime.indexOf(';');
                            if (semi > 0) mime = mime.substring(0, semi).trim();

                            out.attachments.add(new Attachment(name, mime, data));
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
                    String clean = b64.startsWith("data:") ? stripDataUrl(b64) : b64;
                    out.attachments.add(new Attachment(
                            "image-" + (i + 1) + ".png", "image/png", clean));
                }
            }
        }

        return out;
    }

    public static UserInput extractTopLevelInput(JSONObject req) {
        UserInput out = new UserInput();
        String raw = req.optString("prompt", "");
        out.text = cleanText(raw);
        if (raw != null && !raw.trim().isEmpty()
                && out.text.isEmpty() && isOnlySynthetic(raw)) {
            out.syntheticOnly = true;
        }

        JSONArray imgs = req.optJSONArray("images");
        if (imgs != null) {
            for (int i = 0; i < imgs.length(); i++) {
                String b64 = imgs.optString(i, "");
                if (!b64.isEmpty()) {
                    String clean = b64.startsWith("data:") ? stripDataUrl(b64) : b64;
                    out.attachments.add(new Attachment(
                            "image-" + (i + 1) + ".png", "image/png", clean));
                }
            }
        }

        if (out.hasContent()) out.syntheticOnly = false;
        return out;
    }

    static Attachment parseDataUrl(String url, String fallbackBase) {
        try {
            int comma = url.indexOf(',');
            if (comma < 0) return null;
            String meta = url.substring("data:".length(), comma);
            String data = url.substring(comma + 1);
            String mime = "application/octet-stream";
            boolean isBase64 = false;
            for (String part : meta.split(";")) {
                if ("base64".equalsIgnoreCase(part)) isBase64 = true;
                else if (part.contains("/")) mime = part;
            }
            if (!isBase64 || data.isEmpty()) return null;
            String ext = mime.contains("/")
                    ? mime.substring(mime.indexOf('/') + 1)
                    : "bin";
            return new Attachment(fallbackBase + "." + ext, mime, data);
        } catch (Exception e) {
            return null;
        }
    }

    static String stripDataUrl(String s) {
        int comma = s.indexOf(',');
        return comma < 0 ? s : s.substring(comma + 1);
    }

    static String guessMimeByName(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".png"))  return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif"))  return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".bmp"))  return "image/bmp";
        if (n.endsWith(".svg"))  return "image/svg+xml";
        if (n.endsWith(".pdf"))  return "application/pdf";
        if (n.endsWith(".txt"))  return "text/plain";
        if (n.endsWith(".md"))   return "text/markdown";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".csv"))  return "text/csv";
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".xml"))  return "application/xml";
        if (n.endsWith(".yaml") || n.endsWith(".yml")) return "application/x-yaml";
        if (n.endsWith(".js"))   return "application/javascript";
        if (n.endsWith(".ts"))   return "application/typescript";
        if (n.endsWith(".java")) return "text/plain";
        if (n.endsWith(".py"))   return "text/x-python";
        if (n.endsWith(".doc"))  return "application/msword";
        if (n.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (n.endsWith(".xls"))  return "application/vnd.ms-excel";
        if (n.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (n.endsWith(".zip"))  return "application/zip";
        return "application/octet-stream";
    }
}