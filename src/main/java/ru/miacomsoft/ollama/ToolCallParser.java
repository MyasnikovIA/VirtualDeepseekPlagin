package ru.miacomsoft.ollama;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Потоковый парсер вызовов инструментов в ответе DeepSeek.
 *
 * Поддерживаются:
 *   1) <tool_call>{"name":"TOOL","arguments":{...}}</tool_call>
 *   2) Нативный DSML DeepSeek:
 *      <｜｜DSML｜｜ calls>
 *      <｜｜DSML｜｜ invoke name="pwsh">
 *      <｜｜DSML｜｜ parameter name="description" string="true">...</｜｜DSML｜｜ parameter>
 *      ...
 *      </｜｜DSML｜｜ invoke>
 *      </｜｜DSML｜｜ calls>
 *
 * Внутри DSML-блока разбор идёт по «мягким» регулярным выражениям:
 *   <... parameter ... name="X" ...>VALUE</... parameter ...>
 * — без привязки к конкретным символам-разделителям.
 */
public final class ToolCallParser {

    private static final String OPEN_A  = "<tool_call>";
    private static final String CLOSE_A = "</tool_call>";
    private static final String OPEN_B  = "<tool-call>";
    private static final String CLOSE_B = "</tool-call>";

    // ---------- «мягкие» DSML-паттерны (для тела блока) ----------
    private static final Pattern DSML_INVOKE_OPEN = Pattern.compile(
            "<[^>]*\\binvoke\\b[^>]*\\bname\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern DSML_INVOKE_CLOSE = Pattern.compile(
            "</[^>]*\\binvoke\\b[^>]*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern DSML_PARAM = Pattern.compile(
            "<[^>]*\\bparameter\\b[^>]*\\bname\\s*=\\s*[\"']([^\"']+)[\"']([^>]*)>"
                    + "([\\s\\S]*?)"
                    + "</[^>]*\\bparameter\\b[^>]*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    public static final class ToolCall {
        public final String id;
        public final String name;
        public final String argumentsJson;

        public ToolCall(String id, String name, String argumentsJson) {
            this.id = id;
            this.name = name;
            this.argumentsJson = (argumentsJson == null || argumentsJson.trim().isEmpty())
                    ? "{}" : argumentsJson;
        }

        public JSONObject toOpenAI() {
            JSONObject fn = new JSONObject();
            fn.put("name", name);
            fn.put("arguments", argumentsJson);

            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("type", "function");
            o.put("function", fn);
            return o;
        }

        public JSONObject toOpenAIStreamDelta(int index) {
            JSONObject o = toOpenAI();
            o.put("index", index);
            return o;
        }
    }

    public interface Sink {
        void onContent(String text);
        void onToolCall(ToolCall tc);
    }

    private final Sink sink;
    private final StringBuilder pending = new StringBuilder();
    private final StringBuilder fullContent = new StringBuilder();
    private final List<ToolCall> allCalls = new ArrayList<>();

    private boolean inToolCall = false;
    private boolean currentIsDsml = false;

    public ToolCallParser(Sink sink) {
        this.sink = sink;
    }

    public void feed(String text) {
        if (text == null || text.isEmpty()) return;
        pending.append(text);
        pump();
    }

    public List<ToolCall> finish() {
        pump();

        if (inToolCall) {
            String inside = pending.toString();
            pending.setLength(0);
            inToolCall = false;
            boolean wasDsml = currentIsDsml;
            currentIsDsml = false;
            if (wasDsml) parseDsmlBlock(inside);
            else         parseAndEmit(inside, false);
        }
        if (pending.length() > 0) {
            String rest = pending.toString();
            pending.setLength(0);
            emitContent(rest);
        }
        return new ArrayList<>(allCalls);
    }

    public String getFullContent() {
        return fullContent.toString();
    }

    public List<ToolCall> getAllToolCalls() {
        return new ArrayList<>(allCalls);
    }

    public boolean hasToolCalls() {
        return !allCalls.isEmpty();
    }

    private void pump() {
        while (pending.length() > 0) {
            if (!inToolCall) {
                TagHit hit = findOpenTag(pending, 0);
                if (hit != null) {
                    if (hit.index > 0) emitContent(pending.substring(0, hit.index));
                    removeAt(pending, 0, hit.index + hit.length);
                    inToolCall = true;
                    currentIsDsml = hit.isDsml;
                    continue;
                }

                int hold = longestPartialOpenSuffix(pending);
                int emitLen = pending.length() - hold;
                if (emitLen > 0) {
                    String chunk = pending.substring(0, emitLen);
                    removeAt(pending, 0, emitLen);
                    emitContent(chunk);
                }
                return;

            } else {
                int closeIdx;
                int closeLen;

                if (currentIsDsml) {
                    closeIdx = findDsmlTag(pending, 0, true);
                    closeLen = closeIdx >= 0 ? matchDsmlTagAt(pending, closeIdx, true) : 0;
                } else {
                    int cA = indexOf(pending, CLOSE_A, 0);
                    int cB = indexOf(pending, CLOSE_B, 0);
                    closeIdx = pickMin(cA, cB);
                    if (closeIdx >= 0) {
                        closeLen = startsWithAt(pending, CLOSE_A, closeIdx)
                                ? CLOSE_A.length() : CLOSE_B.length();
                    } else {
                        closeLen = 0;
                    }
                }

                if (closeIdx >= 0) {
                    String inside = pending.substring(0, closeIdx);
                    removeAt(pending, 0, closeIdx + closeLen);
                    inToolCall = false;
                    boolean wasDsml = currentIsDsml;
                    currentIsDsml = false;
                    if (wasDsml) parseDsmlBlock(inside);
                    else         parseAndEmit(inside, true);
                    continue;
                }
                return;
            }
        }
    }

    private void emitContent(String text) {
        if (text == null || text.isEmpty()) return;
        fullContent.append(text);
        if (sink != null) sink.onContent(text);
    }

    private void parseAndEmit(String inside, boolean hadClose) {
        String trimmed = inside == null ? "" : inside.trim();
        if (trimmed.isEmpty()) {
            emitFallback(inside, hadClose);
            return;
        }

        if (trimmed.startsWith("```")) {
            int nl = trimmed.indexOf('\n');
            if (nl >= 0) trimmed = trimmed.substring(nl + 1).trim();
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
            }
        }

        String name = null;
        String argsJson = null;

        try {
            JSONObject obj = new JSONObject(trimmed);
            name = optStringAlias(obj, "name", "tool", "function", "tool_name");

            Object rawArgs = null;
            for (String k : new String[]{"arguments", "params", "args", "parameters", "input"}) {
                if (obj.has(k) && !obj.isNull(k)) { rawArgs = obj.opt(k); break; }
            }
            if (rawArgs instanceof JSONObject) {
                argsJson = rawArgs.toString();
            } else if (rawArgs instanceof String) {
                argsJson = (String) rawArgs;
            }
        } catch (Exception ignored) {}

        if (name == null || name.isEmpty()) {
            Pattern NAME_PATTERN = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
            Pattern ARGS_PATTERN = Pattern.compile("\"arguments\"\\s*:\\s*(\\{.*\\})", Pattern.DOTALL);
            Matcher nm = NAME_PATTERN.matcher(trimmed);
            if (nm.find()) {
                name = nm.group(1);
                Matcher am = ARGS_PATTERN.matcher(trimmed);
                if (am.find()) argsJson = am.group(1);
            }
        }

        if (name == null || name.trim().isEmpty()) {
            emitFallback(inside, hadClose);
            return;
        }

        if (argsJson == null || argsJson.trim().isEmpty()) argsJson = "{}";
        try {
            new JSONObject(argsJson);
        } catch (Exception e) {
            JSONObject wrap = new JSONObject();
            wrap.put("raw", argsJson);
            argsJson = wrap.toString();
        }

        String id = "call_" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 24);

        ToolCall tc = new ToolCall(id, name.trim(), argsJson);
        allCalls.add(tc);
        if (sink != null) sink.onToolCall(tc);
    }

    private void emitFallback(String inside, boolean hadClose) {
        String restored = OPEN_A + (inside == null ? "" : inside)
                + (hadClose ? CLOSE_A : "");
        emitContent(restored);
    }

    // ============================================================
    //  Разбор DSML
    // ============================================================
    private void parseDsmlBlock(String block) {
        if (block == null || block.isEmpty()) return;

        int pos = 0;
        boolean anyParsed = false;

        while (pos < block.length()) {
            Matcher openM = DSML_INVOKE_OPEN.matcher(block);
            openM.region(pos, block.length());
            if (!openM.find()) break;

            String name = openM.group(1).trim();
            int bodyStart = openM.end();

            int bodyEnd;
            int nextPos;

            Matcher closeM = DSML_INVOKE_CLOSE.matcher(block);
            closeM.region(bodyStart, block.length());
            if (closeM.find()) {
                bodyEnd = closeM.start();
                nextPos = closeM.end();
            } else {
                bodyEnd = block.length();
                nextPos = block.length();
            }

            String body = block.substring(bodyStart, bodyEnd);
            JSONObject args = new JSONObject();

            Matcher pm = DSML_PARAM.matcher(body);
            while (pm.find()) {
                String pName = pm.group(1).trim();
                String attrs = pm.group(2) == null ? "" : pm.group(2);
                String pVal  = pm.group(3) == null ? "" : pm.group(3);
                Object converted = convertParamValue(attrs, pVal);
                try { args.put(pName, converted); } catch (Exception ignored) {}
            }

            String id = "call_" + UUID.randomUUID().toString()
                    .replace("-", "").substring(0, 24);

            ToolCall tc = new ToolCall(id, name, args.toString());
            allCalls.add(tc);
            if (sink != null) sink.onToolCall(tc);

            anyParsed = true;
            pos = nextPos;
        }

        if (!anyParsed) {
            emitContent(block);
        }
    }

    private static Object convertParamValue(String attrs, String rawVal) {
        String val = decodeXmlEntities(rawVal);

        boolean isString = attrs.matches("(?is).*\\bstring\\s*=\\s*\"true\".*");
        boolean isBool   = attrs.matches("(?is).*\\bboolean\\s*=\\s*\"true\".*");
        boolean isNum    = attrs.matches("(?is).*\\b(integer|number)\\s*=\\s*\"true\".*");

        if (isString) return val;
        if (isBool)   return Boolean.parseBoolean(val.trim());
        if (isNum) {
            try { return Long.parseLong(val.trim()); } catch (Exception ignored) {}
            try { return Double.parseDouble(val.trim()); } catch (Exception ignored) {}
        }

        String trimmed = val.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try { return new JSONObject(trimmed); } catch (Exception ignored) {}
            try { return new JSONArray(trimmed); } catch (Exception ignored) {}
        }
        return val;
    }

    private static String decodeXmlEntities(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        return s.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    private static final class TagHit {
        final int index;
        final int length;
        final boolean isDsml;

        TagHit(int index, int length, boolean isDsml) {
            this.index = index;
            this.length = length;
            this.isDsml = isDsml;
        }
    }

    private static TagHit findOpenTag(CharSequence s, int from) {
        int idxA = indexOf(s, OPEN_A, from);
        int idxB = indexOf(s, OPEN_B, from);
        int idxMin = pickMin(idxA, idxB);

        int dsmlIdx = findDsmlTag(s, from, false);

        int bestIdx = -1;
        int bestLen = 0;
        boolean bestIsDsml = false;

        if (idxMin >= 0) {
            bestIdx = idxMin;
            bestLen = startsWithAt(s, OPEN_A, idxMin) ? OPEN_A.length() : OPEN_B.length();
        }
        if (dsmlIdx >= 0 && (bestIdx < 0 || dsmlIdx < bestIdx)) {
            bestIdx = dsmlIdx;
            bestLen = matchDsmlTagAt(s, dsmlIdx, false);
            bestIsDsml = true;
        }
        if (bestIdx < 0) return null;
        return new TagHit(bestIdx, bestLen, bestIsDsml);
    }

    private static int findDsmlTag(CharSequence s, int from, boolean isClose) {
        int n = s.length();
        for (int i = from; i < n; i++) {
            if (s.charAt(i) == '<') {
                int len = matchDsmlTagAt(s, i, isClose);
                if (len > 0) return i;
            }
        }
        return -1;
    }

    private static int matchDsmlTagAt(CharSequence s, int start, boolean isClose) {
        int n = s.length();
        int pos = start;
        if (pos >= n || s.charAt(pos) != '<') return -1;
        pos++;

        if (isClose) {
            if (pos >= n || s.charAt(pos) != '/') return -1;
            pos++;
        }

        int bars = 0;
        while (pos < n && bars < 2 && isBar(s.charAt(pos))) { pos++; bars++; }
        if (bars < 1) return -1;

        String dsml = "DSML";
        for (int i = 0; i < 4; i++) {
            if (pos >= n) return -1;
            char c = Character.toUpperCase(s.charAt(pos));
            if (c != dsml.charAt(i)) return -1;
            pos++;
        }

        bars = 0;
        while (pos < n && bars < 2 && isBar(s.charAt(pos))) { pos++; bars++; }
        if (bars < 1) return -1;

        while (pos < n && Character.isWhitespace(s.charAt(pos))) pos++;

        String calls = "calls";
        for (int i = 0; i < 5; i++) {
            if (pos >= n) return -1;
            char c = Character.toLowerCase(s.charAt(pos));
            if (c != calls.charAt(i)) return -1;
            pos++;
        }

        while (pos < n && Character.isWhitespace(s.charAt(pos))) pos++;

        if (pos >= n || s.charAt(pos) != '>') return -1;
        pos++;
        return pos - start;
    }

    private static boolean isBar(char c) {
        return c == '｜' || c == '|' || c == '▁' || c == '¦';
    }

    private static int pickMin(int a, int b) {
        if (a < 0) return b;
        if (b < 0) return a;
        return Math.min(a, b);
    }

    private static boolean startsWithAt(CharSequence s, String needle, int at) {
        if (at < 0 || at + needle.length() > s.length()) return false;
        for (int i = 0; i < needle.length(); i++) {
            if (s.charAt(at + i) != needle.charAt(i)) return false;
        }
        return true;
    }

    private static int indexOf(CharSequence hay, String needle, int from) {
        int n = hay.length(), m = needle.length();
        if (m == 0) return from;
        outer:
        for (int i = Math.max(0, from); i <= n - m; i++) {
            for (int j = 0; j < m; j++) {
                if (hay.charAt(i + j) != needle.charAt(j)) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static void removeAt(StringBuilder sb, int start, int end) {
        if (start < 0) start = 0;
        if (end > sb.length()) end = sb.length();
        if (end > start) sb.delete(start, end);
    }

    private static int longestPartialOpenSuffix(CharSequence s) {
        int max = Math.min(s.length(),
                Math.max(OPEN_A.length(), OPEN_B.length()));
        max = Math.max(max, 32);
        max = Math.min(max, s.length());

        for (int len = max; len >= 1; len--) {
            int start = s.length() - len;
            if (isPossibleOpenPrefix(s, start, len)) return len;
        }
        return 0;
    }

    private static boolean isPossibleOpenPrefix(CharSequence s, int start, int len) {
        String t = s.subSequence(start, start + len).toString();
        if (OPEN_A.startsWith(t) || OPEN_B.startsWith(t)) return true;

        if (t.length() > 32) return false;
        if (!t.startsWith("<")) return false;
        if (t.length() == 1) return true;

        int i = 1;
        int bars = 0;
        while (i < t.length() && bars < 2 && isBar(t.charAt(i))) { i++; bars++; }
        if (bars < 1) return false;
        if (i == t.length()) return true;

        String dsml = "DSML";
        int k = 0;
        while (i < t.length() && k < 4) {
            char c = Character.toUpperCase(t.charAt(i));
            if (c != dsml.charAt(k)) return false;
            i++; k++;
        }
        if (k < 4) return true;

        bars = 0;
        while (i < t.length() && bars < 2 && isBar(t.charAt(i))) { i++; bars++; }
        if (bars < 1) return false;
        if (i == t.length()) return true;

        while (i < t.length() && Character.isWhitespace(t.charAt(i))) i++;
        if (i == t.length()) return true;

        String calls = "calls";
        k = 0;
        while (i < t.length() && k < 5) {
            char c = Character.toLowerCase(t.charAt(i));
            if (c != calls.charAt(k)) return false;
            i++; k++;
        }
        if (k < 5) return true;

        while (i < t.length() && Character.isWhitespace(t.charAt(i))) i++;
        return false;
    }

    private static String optStringAlias(JSONObject o, String... keys) {
        for (String k : keys) {
            if (o.has(k) && !o.isNull(k)) {
                Object v = o.opt(k);
                if (v instanceof String) return (String) v;
            }
        }
        return null;
    }
}