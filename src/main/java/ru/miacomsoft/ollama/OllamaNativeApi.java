package ru.miacomsoft.ollama;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONArray;
import org.json.JSONObject;
import ru.miacomsoft.bridge.ApiAuth;
import ru.miacomsoft.bridge.Attachment;
import ru.miacomsoft.bridge.BridgeCommands;
import ru.miacomsoft.bridge.StreamListener;
import ru.miacomsoft.config.Config;
import ru.miacomsoft.model.ModelCatalog;
import ru.miacomsoft.session.SessionManager;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import static ru.miacomsoft.ollama.OllamaConstants.*;
import static ru.miacomsoft.ollama.OllamaHttpUtils.*;

/**
 * Нативные эндпоинты Ollama: /api/* и корень "/".
 *
 * ─── ИЗМЕНЕНИЕ (агентный режим) ─────────────────────────────────
 *  В /api/chat определяется агентный запрос (AgentPromptBuilder.isAgentRequest):
 *    • есть tools[] / functions[];
 *    • есть role="tool";
 *    • есть assistant.tool_calls.
 *
 *  Для агентного запроса:
 *    • собирается полный промпт (AgentPromptBuilder.build);
 *    • отправка идёт через fresh=true;
 *    • ответ парсится ToolCallParser;
 *    • в NDJSON-чанках появляется message.tool_calls;
 *    • финальный done содержит done_reason="tool_calls" или "stop".
 *
 *  Для обычного запроса — прежняя логика, но текст очищается от
 *  <system-reminder> и [model changed: …].
 * ────────────────────────────────────────────────────────────────
 */
public final class OllamaNativeApi {

    private OllamaNativeApi() {}

    // ------------------------------------------------------------
    //  "/" — "Ollama is running"
    // ------------------------------------------------------------
    public static void handleRoot(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        logIncomingRequest(ex, null);
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }
        byte[] body = "Ollama is running".getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(200, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    // ------------------------------------------------------------
    //  /api/version
    // ------------------------------------------------------------
    public static void handleVersion(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        logIncomingRequest(ex, null);
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        JSONObject o = new JSONObject();
        o.put("version", "0.1.0");
        writeJson(ex, 200, o);
    }

    // ------------------------------------------------------------
    //  /api/tags
    // ------------------------------------------------------------
    public static void handleTags(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        logIncomingRequest(ex, null);
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }

        JSONArray modelsArr = new JSONArray();
        for (Config.ModelSpec spec : ModelCatalog.models()) {
            JSONObject model = new JSONObject();
            model.put("name", spec.model);
            model.put("model", spec.model);
            model.put("modified_at", MODIFIED_AT);
            model.put("size", 0);
            model.put("digest", DIGEST);

            JSONObject details = new JSONObject();
            details.put("format", "gguf");
            details.put("family", "deepseek");
            details.put("families", new JSONArray().put("deepseek"));
            details.put("parameter_size", "0B");
            details.put("quantization_level", "Q4_K_M");
            model.put("details", details);

            if (spec.description != null && !spec.description.isEmpty()) {
                model.put("description", spec.description);
            }
            model.put("thinking",    spec.thinking);
            model.put("smartSearch", spec.smartSearch);
            modelsArr.put(model);
        }

        JSONObject resp = new JSONObject();
        resp.put("models", modelsArr);
        writeJson(ex, 200, resp);
    }

    // ------------------------------------------------------------
    //  /api/ps
    // ------------------------------------------------------------
    public static void handlePs(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        logIncomingRequest(ex, null);
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        JSONObject resp = new JSONObject();
        resp.put("models", new JSONArray());
        writeJson(ex, 200, resp);
    }

    // ============================================================
    //  /api/chat
    // ============================================================
    public static void handleChat(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        String raw = readBody(ex);
        JSONObject req;
        try { req = new JSONObject(raw); }
        catch (Exception e) { writeError(ex, 400, "invalid json"); return; }

        try { ru.miacomsoft.server.PluginServer.ensureStarted(); } catch (Exception ignored) {}

        String requestedModel = req.optString("model", "");
        ModelCatalog.Resolved resolved = ModelCatalog.resolve(requestedModel);
        boolean stream = req.optBoolean("stream", true);

        // ---------- 1) Агентный запрос? ----------
        if (AgentPromptBuilder.isAgentRequest(req)) {
            AgentPromptBuilder.AgentPrompt ap = AgentPromptBuilder.build(req);

            if (ap.syntheticOnly || !ap.hasContent()) {
                System.out.println("[OLLAMA/chat][AGENT] synthetic/empty — NOT sent to DeepSeek");
                if (stream) sendSyntheticChatStream(ex, resolved.model);
                else        writeJson(ex, 200, doneObject(resolved.model, "", "stop"));
                return;
            }

            System.out.println("[OLLAMA/chat][AGENT] model=" + requestedModel
                    + " → " + resolved.describe()
                    + ", tools=" + ap.toolNames.size()
                    + ", continuation=" + ap.isToolContinuation
                    + ", promptLen=" + ap.prompt.length());

            SessionManager.clearHistory();

            if (stream) handleChatStreamAgent(ex, ap, resolved);
            else        handleChatNonStreamAgent(ex, ap, resolved);
            return;
        }

        // ---------- 2) Обычный запрос ----------
        boolean sessionReset = SessionManager.resetIfNewDialog(req.optJSONArray("messages"));

        OllamaInputExtractor.UserInput ui = OllamaInputExtractor.extractUserInput(req);

        JSONArray filesArr = req.optJSONArray("files");
        if (filesArr != null) {
            for (int i = 0; i < filesArr.length(); i++) {
                JSONObject f = filesArr.optJSONObject(i);
                if (f == null) continue;
                String name = f.optString("name", "file.bin");
                String mime = f.optString("mimeType",
                        f.optString("mime", "application/octet-stream"));
                String b64  = f.optString("dataBase64", "");
                if (!b64.isEmpty()) {
                    ui.attachments.add(new Attachment(name, mime, b64));
                }
            }
        }

        ui.text = AgentPromptBuilder.cleanText(ui.text);
        if (!ui.hasContent() && !ui.syntheticOnly) ui.syntheticOnly = true;

        if (ui.syntheticOnly) {
            System.out.println("[OLLAMA/chat] intercepted synthetic/empty message — NOT sent to DeepSeek");
            if (stream) sendSyntheticChatStream(ex, resolved.model);
            else        writeJson(ex, 200, doneObject(resolved.model, "", "stop"));
            return;
        }

        if (!ui.hasContent()) {
            writeError(ex, 400, "no user content (text or images) in 'messages'");
            return;
        }

        System.out.println("[OLLAMA/chat] model=" + requestedModel
                + " → " + resolved.describe()
                + (sessionReset ? " [session reset]" : ""));

        SessionManager.get().addMessage("user", ui.text);

        boolean clipboard    = req.optBoolean("clipboard", false);
        boolean skipAttach   = req.optBoolean("skipAttach", false);
        boolean strict       = req.optBoolean("strict", false);
        boolean setTextFirst = req.optBoolean("setTextFirst", true);
        boolean fresh = sessionReset;

        if (stream) {
            handleChatStream(ex, ui, resolved, fresh,
                    clipboard, skipAttach, strict, setTextFirst);
        } else {
            handleChatNonStream(ex, ui, resolved, fresh);
        }
    }

    // ============================================================
    //  Агентный стрим (NDJSON)
    // ============================================================
    static void handleChatStreamAgent(HttpExchange ex,
                                      AgentPromptBuilder.AgentPrompt ap,
                                      ModelCatalog.Resolved resolved) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();

        ToolCallParser parser = new ToolCallParser(new ToolCallParser.Sink() {
            @Override
            public void onContent(String text) {
                if (text == null || text.isEmpty()) return;
                writeNdjsonChunk(os, resolved.model, text, null, false, null);
            }

            @Override
            public void onToolCall(ToolCallParser.ToolCall tc) {
                writeNdjsonChunk(os, resolved.model, "", tc, false, null);
            }
        });

        BridgeCommands.sendChatStreamWithModes(
                ap.prompt, ap.attachments,
                resolved.thinking, resolved.smartSearch,
                true,
                new StreamListener() {
                    @Override
                    public void onChunk(String text, String type) {
                        if (!"RESPONSE".equals(type)) return;
                        parser.feed(text);
                    }

                    @Override
                    public void onDone() {
                        try {
                            parser.finish();
                            boolean hasTools = parser.hasToolCalls();
                            JSONObject done = doneObject(
                                    resolved.model,
                                    "",
                                    hasTools ? "tool_calls" : "stop");
                            os.write((done.toString() + "\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }

                    @Override
                    public void onError(String message) {
                        try {
                            JSONObject err = new JSONObject();
                            err.put("error", message == null ? "error" : message);
                            os.write((err.toString() + "\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }
                });
    }

    // ============================================================
    //  Агентный non-stream
    // ============================================================
    static void handleChatNonStreamAgent(HttpExchange ex,
                                         AgentPromptBuilder.AgentPrompt ap,
                                         ModelCatalog.Resolved resolved) {
        ToolCallParser parser = new ToolCallParser(null);

        BridgeCommands.sendChatStreamWithModes(
                ap.prompt, ap.attachments,
                resolved.thinking, resolved.smartSearch,
                true,
                new StreamListener() {
                    @Override public void onChunk(String text, String type) {
                        if ("RESPONSE".equals(type)) parser.feed(text);
                    }

                    @Override public void onDone() {
                        try {
                            parser.finish();
                            boolean hasTools = parser.hasToolCalls();

                            JSONObject done = doneObject(
                                    resolved.model,
                                    parser.getFullContent(),
                                    hasTools ? "tool_calls" : "stop");

                            if (hasTools) {
                                JSONArray tcArr = new JSONArray();
                                for (ToolCallParser.ToolCall tc : parser.getAllToolCalls()) {
                                    tcArr.put(toOllamaToolCall(tc));
                                }
                                done.getJSONObject("message").put("tool_calls", tcArr);
                            }

                            byte[] b = done.toString().getBytes(StandardCharsets.UTF_8);
                            ex.getResponseHeaders().set(
                                    "Content-Type", "application/json; charset=utf-8");
                            ex.sendResponseHeaders(200, b.length);
                            ex.getResponseBody().write(b);
                            ex.close();
                        } catch (Exception ignored) {}
                    }

                    @Override public void onError(String m) {
                        try { writeError(ex, 500, m == null ? "error" : m); }
                        catch (Exception ignored) {}
                    }
                });
    }

    // ============================================================
    //  Обычный стрим (не агентный)
    // ============================================================
    static void handleChatStream(HttpExchange ex,
                                 OllamaInputExtractor.UserInput ui,
                                 ModelCatalog.Resolved resolved,
                                 boolean fresh,
                                 boolean clipboard,
                                 boolean skipAttach,
                                 boolean strict,
                                 boolean setTextFirst) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();

        BridgeCommands.sendChatStreamWithModes(
                ui.text, ui.attachments,
                resolved.thinking, resolved.smartSearch, fresh,
                new StreamListener() {
                    @Override
                    public void onChunk(String text, String type) {
                        writeNdjsonChunk(os, resolved.model, text, null, false, type);
                    }

                    @Override
                    public void onDone() {
                        JSONObject done = doneObject(resolved.model, "", "stop");
                        try {
                            os.write((done.toString() + "\n")
                                    .getBytes(StandardCharsets.UTF_8));
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }

                    @Override
                    public void onError(String message) {
                        try {
                            JSONObject err = new JSONObject();
                            err.put("error", message == null ? "error" : message);
                            os.write((err.toString() + "\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }
                },
                clipboard, strict, skipAttach, setTextFirst);
    }

    // ============================================================
    //  Обычный non-stream
    // ============================================================
    static void handleChatNonStream(HttpExchange ex,
                                    OllamaInputExtractor.UserInput ui,
                                    ModelCatalog.Resolved resolved,
                                    boolean fresh) {
        StringBuilder buf = new StringBuilder();
        BridgeCommands.sendChatStreamWithModes(
                ui.text, ui.attachments,
                resolved.thinking, resolved.smartSearch, fresh,
                new StreamListener() {
                    @Override public void onChunk(String t, String type) {
                        if ("RESPONSE".equals(type)) buf.append(t);
                    }
                    @Override public void onDone() {
                        try {
                            JSONObject resp = doneObject(resolved.model, buf.toString(), "stop");
                            byte[] b = resp.toString().getBytes(StandardCharsets.UTF_8);
                            ex.getResponseHeaders().set(
                                    "Content-Type", "application/json; charset=utf-8");
                            ex.sendResponseHeaders(200, b.length);
                            ex.getResponseBody().write(b);
                            ex.close();
                        } catch (Exception ignored) {}
                    }
                    @Override public void onError(String m) {
                        try { writeError(ex, 500, m == null ? "error" : m); }
                        catch (Exception ignored) {}
                    }
                },
                false, false, false, true);
    }

    // ------------------------------------------------------------
    //  /api/generate — FRESH + mode switching
    // ------------------------------------------------------------
    public static void handleGenerate(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        String raw = readBody(ex);
        JSONObject req;
        try { req = new JSONObject(raw); }
        catch (Exception e) { writeError(ex, 400, "invalid json"); return; }

        try { ru.miacomsoft.server.PluginServer.ensureStarted(); } catch (Exception ignored) {}

        OllamaInputExtractor.UserInput ui = OllamaInputExtractor.extractTopLevelInput(req);
        String requestedModel = req.optString("model", "");
        ModelCatalog.Resolved resolved = ModelCatalog.resolve(requestedModel);

        ui.text = AgentPromptBuilder.cleanText(ui.text);
        if (!ui.hasContent() && !ui.syntheticOnly) ui.syntheticOnly = true;

        if (ui.syntheticOnly) {
            System.out.println("[OLLAMA/generate] intercepted synthetic/empty prompt — NOT sent to DeepSeek");
            boolean stream = req.optBoolean("stream", true);
            if (stream) sendSyntheticGenerateStream(ex, resolved.model);
            else        writeJson(ex, 200, syntheticGenerateDone(resolved.model));
            return;
        }

        if (!ui.hasContent()) {
            writeError(ex, 400, "empty 'prompt' and no 'images'");
            return;
        }

        System.out.println("[OLLAMA/generate] model=" + requestedModel
                + " → " + resolved.describe()
                + " [FRESH]");

        SessionManager.clearHistory();
        SessionManager.get().addMessage("user", ui.text);

        boolean stream = req.optBoolean("stream", true);

        if (stream) {
            ex.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, 0);
            OutputStream os = ex.getResponseBody();

            BridgeCommands.sendChatStreamWithModes(
                    ui.text, ui.attachments,
                    resolved.thinking, resolved.smartSearch, true,
                    new StreamListener() {
                        @Override
                        public void onChunk(String text, String type) {
                            if (!"RESPONSE".equals(type)) return;
                            JSONObject chunk = new JSONObject();
                            chunk.put("model", resolved.model);
                            chunk.put("created_at", nowIso());
                            chunk.put("response", text);
                            chunk.put("done", false);
                            try {
                                os.write((chunk.toString() + "\n")
                                        .getBytes(StandardCharsets.UTF_8));
                                os.flush();
                            } catch (Exception ignored) {}
                        }
                        @Override
                        public void onDone() {
                            JSONObject done = syntheticGenerateDone(resolved.model);
                            try {
                                os.write((done.toString() + "\n")
                                        .getBytes(StandardCharsets.UTF_8));
                            } catch (Exception ignored) {}
                            try { os.close(); } catch (Exception ignored) {}
                        }
                        @Override
                        public void onError(String message) {
                            try {
                                JSONObject err = new JSONObject();
                                err.put("error", message == null ? "error" : message);
                                os.write((err.toString() + "\n")
                                        .getBytes(StandardCharsets.UTF_8));
                                os.flush();
                            } catch (Exception ignored) {}
                            try { os.close(); } catch (Exception ignored) {}
                        }
                    });
        } else {
            StringBuilder buf = new StringBuilder();
            BridgeCommands.sendChatStreamWithModes(
                    ui.text, ui.attachments,
                    resolved.thinking, resolved.smartSearch, true,
                    new StreamListener() {
                        @Override public void onChunk(String t, String type) {
                            if ("RESPONSE".equals(type)) buf.append(t);
                        }
                        @Override public void onDone() {
                            try {
                                JSONObject resp = new JSONObject();
                                resp.put("model", resolved.model);
                                resp.put("created_at", nowIso());
                                resp.put("response", buf.toString());
                                resp.put("done", true);
                                resp.put("done_reason", "stop");
                                resp.put("total_duration", 0);
                                resp.put("prompt_eval_count", 0);
                                resp.put("eval_count", 0);
                                byte[] b = resp.toString().getBytes(StandardCharsets.UTF_8);
                                ex.getResponseHeaders().set(
                                        "Content-Type", "application/json; charset=utf-8");
                                ex.sendResponseHeaders(200, b.length);
                                ex.getResponseBody().write(b);
                                ex.close();
                            } catch (Exception ignored) {}
                        }
                        @Override public void onError(String m) {
                            try { writeError(ex, 500, m == null ? "error" : m); }
                            catch (Exception ignored) {}
                        }
                    });
        }
    }

    // ------------------------------------------------------------
    //  /api/show
    // ------------------------------------------------------------
    public static void handleShow(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        logIncomingRequest(ex, null);
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        String raw = readBody(ex);
        JSONObject req;
        try { req = new JSONObject(raw); }
        catch (Exception e) { writeError(ex, 400, "invalid json"); return; }

        String requestedModel = req.optString("name",
                req.optString("model", ""));
        ModelCatalog.Resolved resolved = ModelCatalog.resolve(requestedModel);

        JSONObject resp = new JSONObject();
        resp.put("modelfile", "FROM " + resolved.model);
        resp.put("parameters", "");
        resp.put("template", "");
        resp.put("license", "");

        JSONObject details = new JSONObject();
        details.put("format", "gguf");
        details.put("family", "deepseek");
        details.put("families", new JSONArray().put("deepseek"));
        details.put("parameter_size", "0B");
        details.put("quantization_level", "Q4_K_M");
        resp.put("details", details);

        JSONObject info = new JSONObject();
        info.put("general.architecture", "deepseek");
        info.put("virtualdeepseek.thinking",    resolved.thinking);
        info.put("virtualdeepseek.smartSearch", resolved.smartSearch);
        resp.put("model_info", info);

        writeJson(ex, 200, resp);
    }

    // ------------------------------------------------------------
    //  /api/embed
    // ------------------------------------------------------------
    public static void handleEmbed(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        String raw = readBody(ex);
        JSONObject req;
        try { req = new JSONObject(raw); }
        catch (Exception e) { writeError(ex, 400, "invalid json"); return; }

        JSONArray inputs = new JSONArray();
        if (req.has("input")) {
            Object in = req.get("input");
            if (in instanceof JSONArray) inputs = (JSONArray) in;
            else inputs.put(in);
        }
        JSONArray embeddings = new JSONArray();
        for (int i = 0; i < inputs.length(); i++) {
            embeddings.put(new JSONArray().put(0.0));
        }
        String model = req.optString("model", MODEL_NAME);
        JSONObject resp = new JSONObject();
        resp.put("model", model);
        resp.put("embeddings", embeddings);
        writeJson(ex, 200, resp);
    }

    // ------------------------------------------------------------
    //  /api/pull, /api/push, /api/create
    // ------------------------------------------------------------
    public static void handlePull(HttpExchange ex) throws IOException {
        handleModelOp(ex, "success", true);
    }
    public static void handlePush(HttpExchange ex) throws IOException {
        handleModelOp(ex, "success", true);
    }
    public static void handleCreate(HttpExchange ex) throws IOException {
        handleModelOp(ex, "success", true);
    }

    // ------------------------------------------------------------
    //  /api/copy
    // ------------------------------------------------------------
    public static void handleCopy(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        String raw = readBody(ex);
        JSONObject req;
        try { req = new JSONObject(raw); }
        catch (Exception e) { writeError(ex, 400, "invalid json"); return; }

        String source = req.optString("source", "");
        String dest   = req.optString("destination", "");
        if (source.isEmpty() || dest.isEmpty()) {
            writeError(ex, 400, "missing 'source' or 'destination'");
            return;
        }
        JSONObject resp = new JSONObject();
        resp.put("status", "success");
        writeJson(ex, 200, resp);
    }

    // ------------------------------------------------------------
    //  /api/delete
    // ------------------------------------------------------------
    public static void handleDelete(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        if (!"DELETE".equalsIgnoreCase(ex.getRequestMethod())
                && !"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            methodNotAllowed(ex);
            return;
        }

        String raw = readBody(ex);
        JSONObject req;
        try { req = new JSONObject(raw); }
        catch (Exception e) { writeError(ex, 400, "invalid json"); return; }

        String name = req.optString("name", "");
        if (name.isEmpty()) {
            writeError(ex, 400, "missing 'name'");
            return;
        }
        JSONObject resp = new JSONObject();
        resp.put("status", "success");
        writeJson(ex, 200, resp);
    }

    // ------------------------------------------------------------
    //  helper: pull/push/create
    // ------------------------------------------------------------
    private static void handleModelOp(HttpExchange ex, String status, boolean allowEmptyBody)
            throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        String raw = readBody(ex);
        JSONObject req;
        try { req = raw.isEmpty() ? new JSONObject() : new JSONObject(raw); }
        catch (Exception e) { writeError(ex, 400, "invalid json"); return; }

        boolean stream = req.optBoolean("stream", true);

        if (stream) {
            ex.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, 0);
            OutputStream os = ex.getResponseBody();
            JSONObject st = new JSONObject();
            st.put("status", status);
            try {
                os.write((st.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.close();
            } catch (Exception ignored) {}
        } else {
            JSONObject resp = new JSONObject();
            resp.put("status", status);
            writeJson(ex, 200, resp);
        }
    }

    // ------------------------------------------------------------
    //  helpers: NDJSON, done, tool_call
    // ------------------------------------------------------------
    private static void writeNdjsonChunk(OutputStream os,
                                         String modelName,
                                         String content,
                                         ToolCallParser.ToolCall tc,
                                         boolean done,
                                         String type) {
        try {
            JSONObject chunk = new JSONObject();
            chunk.put("model", modelName);
            chunk.put("created_at", nowIso());
            if (type != null) chunk.put("type", type);

            JSONObject msg = new JSONObject();
            msg.put("role", "assistant");
            msg.put("content", content == null ? "" : content);
            if (tc != null) {
                JSONArray arr = new JSONArray();
                arr.put(toOllamaToolCall(tc));
                msg.put("tool_calls", arr);
            }
            chunk.put("message", msg);
            chunk.put("done", done);

            os.write((chunk.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Exception ignored) {}
    }

    /** Ollama-формат: function.arguments — JSON-объект (не строка). */
    private static JSONObject toOllamaToolCall(ToolCallParser.ToolCall tc) {
        JSONObject fn = new JSONObject();
        fn.put("name", tc.name);
        try {
            fn.put("arguments", new JSONObject(tc.argumentsJson));
        } catch (Exception e) {
            fn.put("arguments", new JSONObject().put("raw", tc.argumentsJson));
        }
        JSONObject o = new JSONObject();
        o.put("function", fn);
        return o;
    }

    static JSONObject doneObject(String modelName, String content, String doneReason) {
        JSONObject done = new JSONObject();
        done.put("model", (modelName == null || modelName.isEmpty())
                ? MODEL_NAME : modelName);
        done.put("created_at", nowIso());
        JSONObject msg = new JSONObject();
        msg.put("role", "assistant");
        msg.put("content", content == null ? "" : content);
        done.put("message", msg);
        done.put("done", true);
        done.put("done_reason", doneReason == null ? "stop" : doneReason);
        done.put("total_duration", 0);
        done.put("prompt_eval_count", 0);
        done.put("eval_count", 0);
        return done;
    }

    /** Обратная совместимость: doneObject с done_reason="stop". */
    static JSONObject doneObject(String modelName, String content) {
        return doneObject(modelName, content, "stop");
    }

    static void sendSyntheticChatStream(HttpExchange ex, String modelName) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();
        try {
            JSONObject done = doneObject(modelName, "", "stop");
            os.write((done.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Exception ignored) {}
        try { os.close(); } catch (Exception ignored) {}
    }

    static void sendSyntheticGenerateStream(HttpExchange ex, String modelName) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();
        try {
            JSONObject done = syntheticGenerateDone(modelName);
            os.write((done.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Exception ignored) {}
        try { os.close(); } catch (Exception ignored) {}
    }

    static JSONObject syntheticGenerateDone(String modelName) {
        JSONObject done = new JSONObject();
        done.put("model", modelName);
        done.put("created_at", nowIso());
        done.put("response", "");
        done.put("done", true);
        done.put("done_reason", "stop");
        done.put("total_duration", 0);
        done.put("prompt_eval_count", 0);
        done.put("eval_count", 0);
        return done;
    }
}