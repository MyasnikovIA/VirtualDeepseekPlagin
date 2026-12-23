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
import java.time.Instant;
import java.util.UUID;

import static ru.miacomsoft.ollama.OllamaConstants.CREATED_EPOCH;
import static ru.miacomsoft.ollama.OllamaConstants.MODEL_NAME;
import static ru.miacomsoft.ollama.OllamaHttpUtils.*;

public final class OllamaV1Api {

    private OllamaV1Api() {}

    public static void handleV1(HttpExchange ex) throws IOException {
        setCors(ex);
        if (!ApiAuth.check(ex)) return;
        logIncomingRequest(ex, null);
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { noContent(ex); return; }

        String path = ex.getRequestURI().getPath();

        if ("/v1/models".equals(path)) {
            handleV1ModelsList(ex);
        } else if (path.startsWith("/v1/models/")) {
            handleV1ModelById(ex, path.substring("/v1/models/".length()));
        } else if ("/v1/chat/completions".equals(path)) {
            handleV1ChatCompletions(ex);
        } else if ("/v1/completions".equals(path)) {
            handleV1Completions(ex);
        } else if ("/v1/embeddings".equals(path)) {
            handleV1Embeddings(ex);
        } else {
            writeError(ex, 404, "unknown v1 path: " + path);
        }
    }

    static void handleV1ModelsList(HttpExchange ex) throws IOException {
        logIncomingRequest(ex, null);
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        JSONArray data = new JSONArray();
        for (Config.ModelSpec spec : ModelCatalog.models()) {
            JSONObject m = new JSONObject();
            m.put("id", spec.model);
            m.put("object", "model");
            m.put("created", CREATED_EPOCH);
            m.put("owned_by", "miacomsoft");
            if (spec.description != null && !spec.description.isEmpty()) {
                m.put("description", spec.description);
            }
            m.put("thinking",    spec.thinking);
            m.put("smartSearch", spec.smartSearch);
            data.put(m);
        }

        JSONObject resp = new JSONObject();
        resp.put("object", "list");
        resp.put("data", data);
        writeJson(ex, 200, resp);
    }

    static void handleV1ModelById(HttpExchange ex, String id) throws IOException {
        logIncomingRequest(ex, null);
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        Config.ModelSpec spec = ModelCatalog.find(id);
        if (spec == null) {
            writeError(ex, 404, "model not found: " + id);
            return;
        }

        JSONObject m = new JSONObject();
        m.put("id", spec.model);
        m.put("object", "model");
        m.put("created", CREATED_EPOCH);
        m.put("owned_by", "miacomsoft");
        if (spec.description != null && !spec.description.isEmpty()) {
            m.put("description", spec.description);
        }
        m.put("thinking",    spec.thinking);
        m.put("smartSearch", spec.smartSearch);
        writeJson(ex, 200, m);
    }

    static void handleV1ChatCompletions(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        String raw = readBody(ex);
        JSONObject req;
        try { req = new JSONObject(raw); }
        catch (Exception e) { writeError(ex, 400, "invalid json"); return; }

        try { ru.miacomsoft.server.PluginServer.ensureStarted(); } catch (Exception ignored) {}

        String requestedModel = req.optString("model", MODEL_NAME);
        ModelCatalog.Resolved resolved = ModelCatalog.resolve(requestedModel);
        boolean stream = req.optBoolean("stream", false);

        boolean isAgent = AgentPromptBuilder.isAgentRequest(req);

        if (isAgent) {
            AgentPromptBuilder.AgentPrompt ap = AgentPromptBuilder.build(req);

            if (ap.syntheticOnly || !ap.hasContent()) {
                System.out.println("[V1/chat][AGENT] synthetic/empty — NOT sent to DeepSeek");
                String completionId = generateCompletionId("chatcmpl", "", resolved.model);
                if (stream) sendSyntheticEmptyStreamChat(ex, resolved.model, completionId);
                else        sendSyntheticEmptyJsonChat(ex, resolved.model, completionId);
                return;
            }

            System.out.println("[V1/chat][AGENT] model=" + requestedModel
                    + " → " + resolved.describe()
                    + ", tools=" + ap.toolNames.size()
                    + ", continuation=" + ap.isToolContinuation
                    + ", promptLen=" + ap.prompt.length());

            SessionManager.clearHistory();

            String completionId = generateCompletionId("chatcmpl", ap.prompt, resolved.model);

            if (stream) v1ChatStreamAgent(ex, ap, resolved, completionId);
            else        v1ChatNonStreamAgent(ex, ap, resolved, completionId);
            return;
        }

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
        if (!ui.hasContent() && !ui.syntheticOnly) {
            ui.syntheticOnly = true;
        }

        if (ui.syntheticOnly) {
            System.out.println("[V1/chat] intercepted synthetic/empty message — NOT sent to DeepSeek");
            String completionId = generateCompletionId("chatcmpl", "", resolved.model);
            if (stream) sendSyntheticEmptyStreamChat(ex, resolved.model, completionId);
            else        sendSyntheticEmptyJsonChat(ex, resolved.model, completionId);
            return;
        }

        if (!ui.hasContent()) {
            writeError(ex, 400, "no user content (text or images) in 'messages'");
            return;
        }

        System.out.println("[V1/chat] model=" + requestedModel
                + " → " + resolved.describe()
                + (sessionReset ? " [session reset]" : ""));

        SessionManager.get().addMessage("user", ui.text);

        boolean fresh = sessionReset;
        String completionId = generateCompletionId("chatcmpl", ui.text, resolved.model);

        if (stream) v1ChatStream(ex, ui, resolved, fresh, completionId);
        else        v1ChatNonStream(ex, ui, resolved, fresh, completionId);
    }

    // ============================================================
    //  Агентный стрим
    // ============================================================
    static void v1ChatStreamAgent(HttpExchange ex,
                                  AgentPromptBuilder.AgentPrompt ap,
                                  ModelCatalog.Resolved resolved,
                                  String completionId) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection", "keep-alive");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();

        final long created = Instant.now().getEpochSecond();
        final String modelName = resolved.model;

        writeSseStart(os, completionId, created, modelName);

        final int[] toolIndex = {0};

        ToolCallParser parser = new ToolCallParser(new ToolCallParser.Sink() {
            @Override
            public void onContent(String text) {
                if (text == null || text.isEmpty()) return;
                JSONObject delta = new JSONObject();
                delta.put("content", text);
                writeSseDelta(os, completionId, created, modelName, delta, null);
            }

            @Override
            public void onToolCall(ToolCallParser.ToolCall tc) {
                try {
                    int idx = toolIndex[0];

                    // Шаг 1: id + name + пустые arguments
                    JSONObject delta1 = new JSONObject();
                    JSONArray arr1 = new JSONArray();
                    JSONObject tc1 = new JSONObject();
                    tc1.put("index", idx);
                    tc1.put("id", tc.id);
                    tc1.put("type", "function");
                    JSONObject fn1 = new JSONObject();
                    fn1.put("name", tc.name);
                    fn1.put("arguments", "");
                    tc1.put("function", fn1);
                    arr1.put(tc1);
                    delta1.put("tool_calls", arr1);
                    writeSseDelta(os, completionId, created, modelName, delta1, null);

                    // Шаг 2: аргументы (строкой, как в OpenAI)
                    JSONObject delta2 = new JSONObject();
                    JSONArray arr2 = new JSONArray();
                    JSONObject tc2 = new JSONObject();
                    tc2.put("index", idx);
                    JSONObject fn2 = new JSONObject();
                    fn2.put("arguments", tc.argumentsJson);
                    tc2.put("function", fn2);
                    arr2.put(tc2);
                    delta2.put("tool_calls", arr2);
                    writeSseDelta(os, completionId, created, modelName, delta2, null);

                    toolIndex[0]++;
                } catch (Exception ignored) {}
            }
        });

        BridgeCommands.sendChatStreamWithModes(
                ap.prompt, ap.attachments,
                resolved.thinking, resolved.smartSearch,
                true,
                new StreamListener() {
                    @Override
                    public void onChunk(String text, String type) {
                        if ("THINK".equals(type)) {
                            JSONObject delta = new JSONObject();
                            delta.put("reasoning_content", text);
                            writeSseDelta(os, completionId, created, modelName, delta, null);
                            return;
                        }
                        if (!"RESPONSE".equals(type)) return;
                        parser.feed(text);
                    }

                    @Override
                    public void onDone() {
                        try {
                            parser.finish();
                            boolean hasTools = parser.hasToolCalls();
                            writeSseFinish(os, completionId, created, modelName,
                                    hasTools ? "tool_calls" : "stop");
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }

                    @Override
                    public void onError(String message) {
                        try {
                            JSONObject err = new JSONObject();
                            err.put("error", new JSONObject()
                                    .put("message", message == null ? "error" : message));
                            os.write(("data: " + err.toString() + "\n\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }
                });
    }

    // ============================================================
    //  Агентный non-stream
    // ============================================================
    static void v1ChatNonStreamAgent(HttpExchange ex,
                                     AgentPromptBuilder.AgentPrompt ap,
                                     ModelCatalog.Resolved resolved,
                                     String completionId) {
        final String modelName = resolved.model;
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

                            long created = Instant.now().getEpochSecond();
                            JSONObject resp = new JSONObject();
                            resp.put("id", completionId);
                            resp.put("object", "chat.completion");
                            resp.put("created", created);
                            resp.put("model", modelName);

                            JSONObject msg = new JSONObject();
                            msg.put("role", "assistant");
                            msg.put("content", parser.getFullContent());

                            if (hasTools) {
                                JSONArray tcArr = new JSONArray();
                                for (ToolCallParser.ToolCall tc : parser.getAllToolCalls()) {
                                    tcArr.put(tc.toOpenAI());
                                }
                                msg.put("tool_calls", tcArr);
                            }

                            JSONObject choice = new JSONObject();
                            choice.put("index", 0);
                            choice.put("message", msg);
                            choice.put("finish_reason", hasTools ? "tool_calls" : "stop");
                            resp.put("choices", new JSONArray().put(choice));

                            JSONObject usage = new JSONObject();
                            usage.put("prompt_tokens", 0);
                            usage.put("completion_tokens", 0);
                            usage.put("total_tokens", 0);
                            resp.put("usage", usage);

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

    // ============================================================
    //  Обычный стрим (не агентный) + reasoning_content
    // ============================================================
    static void v1ChatStream(HttpExchange ex,
                             OllamaInputExtractor.UserInput ui,
                             ModelCatalog.Resolved resolved,
                             boolean fresh,
                             String completionId) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection", "keep-alive");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();

        final long created = Instant.now().getEpochSecond();
        final String modelName = resolved.model;

        writeSseStart(os, completionId, created, modelName);

        BridgeCommands.sendChatStreamWithModes(
                ui.text, ui.attachments,
                resolved.thinking, resolved.smartSearch, fresh,
                new StreamListener() {
                    @Override
                    public void onChunk(String text, String type) {
                        if ("THINK".equals(type)) {
                            JSONObject delta = new JSONObject();
                            delta.put("reasoning_content", text);
                            writeSseDelta(os, completionId, created, modelName, delta, null);
                            return;
                        }
                        if (!"RESPONSE".equals(type)) return;
                        JSONObject delta = new JSONObject();
                        delta.put("content", text);
                        writeSseDelta(os, completionId, created, modelName, delta, null);
                    }

                    @Override
                    public void onDone() {
                        try {
                            writeSseFinish(os, completionId, created, modelName, "stop");
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }

                    @Override
                    public void onError(String message) {
                        try {
                            JSONObject err = new JSONObject();
                            err.put("error", new JSONObject()
                                    .put("message", message == null ? "error" : message));
                            os.write(("data: " + err.toString() + "\n\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }
                });
    }

    // ============================================================
    //  Обычный non-stream
    // ============================================================
    static void v1ChatNonStream(HttpExchange ex,
                                OllamaInputExtractor.UserInput ui,
                                ModelCatalog.Resolved resolved,
                                boolean fresh,
                                String completionId) {
        final String modelName = resolved.model;
        StringBuilder buf = new StringBuilder();

        BridgeCommands.sendChatStreamWithModes(
                ui.text, ui.attachments,
                resolved.thinking, resolved.smartSearch, fresh,
                new StreamListener() {
                    @Override public void onChunk(String text, String type) {
                        if ("RESPONSE".equals(type)) buf.append(text);
                    }
                    @Override public void onDone() {
                        try {
                            long created = Instant.now().getEpochSecond();
                            JSONObject resp = new JSONObject();
                            resp.put("id", completionId);
                            resp.put("object", "chat.completion");
                            resp.put("created", created);
                            resp.put("model", modelName);

                            JSONObject msg = new JSONObject();
                            msg.put("role", "assistant");
                            msg.put("content", buf.toString());

                            JSONObject choice = new JSONObject();
                            choice.put("index", 0);
                            choice.put("message", msg);
                            choice.put("finish_reason", "stop");
                            resp.put("choices", new JSONArray().put(choice));

                            JSONObject usage = new JSONObject();
                            usage.put("prompt_tokens", 0);
                            usage.put("completion_tokens", 0);
                            usage.put("total_tokens", 0);
                            resp.put("usage", usage);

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

    // ============================================================
    //  SSE helpers
    // ============================================================
    private static void writeSseStart(OutputStream os, String completionId,
                                      long created, String modelName) {
        try {
            JSONObject start = new JSONObject();
            start.put("id", completionId);
            start.put("object", "chat.completion.chunk");
            start.put("created", created);
            start.put("model", modelName);
            JSONObject delta = new JSONObject();
            delta.put("role", "assistant");
            delta.put("content", "");
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("delta", delta);
            choice.put("finish_reason", JSONObject.NULL);
            start.put("choices", new JSONArray().put(choice));
            os.write(("data: " + start.toString() + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Exception ignored) {}
    }

    private static void writeSseDelta(OutputStream os, String completionId, long created,
                                      String modelName, JSONObject delta, String finishReason) {
        try {
            JSONObject chunk = new JSONObject();
            chunk.put("id", completionId);
            chunk.put("object", "chat.completion.chunk");
            chunk.put("created", created);
            chunk.put("model", modelName);
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("delta", delta);
            choice.put("finish_reason", finishReason == null
                    ? JSONObject.NULL : finishReason);
            chunk.put("choices", new JSONArray().put(choice));
            os.write(("data: " + chunk.toString() + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Exception ignored) {}
    }

    private static void writeSseFinish(OutputStream os, String completionId, long created,
                                       String modelName, String finishReason) {
        try {
            JSONObject fin = new JSONObject();
            fin.put("id", completionId);
            fin.put("object", "chat.completion.chunk");
            fin.put("created", created);
            fin.put("model", modelName);
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("delta", new JSONObject());
            choice.put("finish_reason", finishReason);
            fin.put("choices", new JSONArray().put(choice));
            os.write(("data: " + fin.toString() + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Exception ignored) {}
    }

    // ============================================================
    //  Синтетические пустые ответы
    // ============================================================
    static void sendSyntheticEmptyStreamChat(HttpExchange ex, String modelName, String completionId)
            throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection", "keep-alive");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();
        long created = Instant.now().getEpochSecond();

        writeSseStart(os, completionId, created, modelName);
        writeSseFinish(os, completionId, created, modelName, "stop");
        try { os.close(); } catch (Exception ignored) {}
    }

    static void sendSyntheticEmptyJsonChat(HttpExchange ex, String modelName, String completionId)
            throws IOException {
        long created = Instant.now().getEpochSecond();
        JSONObject resp = new JSONObject();
        resp.put("id", completionId);
        resp.put("object", "chat.completion");
        resp.put("created", created);
        resp.put("model", modelName);
        JSONObject msg = new JSONObject();
        msg.put("role", "assistant");
        msg.put("content", "");
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("message", msg);
        choice.put("finish_reason", "stop");
        resp.put("choices", new JSONArray().put(choice));
        JSONObject usage = new JSONObject();
        usage.put("prompt_tokens", 0);
        usage.put("completion_tokens", 0);
        usage.put("total_tokens", 0);
        resp.put("usage", usage);
        writeJson(ex, 200, resp);
    }

    // ============================================================
    //  POST /v1/completions
    // ============================================================
    static void handleV1Completions(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { methodNotAllowed(ex); return; }

        String raw = readBody(ex);
        JSONObject req;
        try { req = new JSONObject(raw); }
        catch (Exception e) { writeError(ex, 400, "invalid json"); return; }

        try { ru.miacomsoft.server.PluginServer.ensureStarted(); } catch (Exception ignored) {}

        OllamaInputExtractor.UserInput ui = OllamaInputExtractor.extractTopLevelInput(req);
        String requestedModel = req.optString("model", MODEL_NAME);
        ModelCatalog.Resolved resolved = ModelCatalog.resolve(requestedModel);

        ui.text = AgentPromptBuilder.cleanText(ui.text);
        if (!ui.hasContent() && !ui.syntheticOnly) ui.syntheticOnly = true;

        if (ui.syntheticOnly) {
            System.out.println("[V1/completions] intercepted synthetic/empty prompt — NOT sent to DeepSeek");
            boolean stream = req.optBoolean("stream", false);
            String completionId = generateCompletionId("cmpl", "", resolved.model);
            if (stream) sendSyntheticEmptyStreamCompletion(ex, resolved.model, completionId);
            else        sendSyntheticEmptyJsonCompletion(ex, resolved.model, completionId);
            return;
        }

        if (!ui.hasContent()) {
            writeError(ex, 400, "empty 'prompt' and no 'images'");
            return;
        }

        System.out.println("[V1/completions] model=" + requestedModel
                + " → " + resolved.describe() + " [FRESH]");

        SessionManager.clearHistory();
        SessionManager.get().addMessage("user", ui.text);

        boolean stream = req.optBoolean("stream", false);
        String completionId = generateCompletionId("cmpl", ui.text, resolved.model);

        if (stream) {
            v1CompletionStream(ex, ui, resolved, completionId);
        } else {
            v1CompletionNonStream(ex, ui, resolved, completionId);
        }
    }

    static void sendSyntheticEmptyStreamCompletion(HttpExchange ex, String modelName, String completionId)
            throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection", "keep-alive");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();
        long created = Instant.now().getEpochSecond();
        try {
            JSONObject fin = new JSONObject();
            fin.put("id", completionId);
            fin.put("object", "text_completion");
            fin.put("created", created);
            fin.put("model", modelName);
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("text", "");
            choice.put("finish_reason", "stop");
            fin.put("choices", new JSONArray().put(choice));
            os.write(("data: " + fin.toString() + "\n\n").getBytes(StandardCharsets.UTF_8));
            os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Exception ignored) {}
        try { os.close(); } catch (Exception ignored) {}
    }

    static void sendSyntheticEmptyJsonCompletion(HttpExchange ex, String modelName, String completionId)
            throws IOException {
        long created = Instant.now().getEpochSecond();
        JSONObject resp = new JSONObject();
        resp.put("id", completionId);
        resp.put("object", "text_completion");
        resp.put("created", created);
        resp.put("model", modelName);
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("text", "");
        choice.put("finish_reason", "stop");
        resp.put("choices", new JSONArray().put(choice));
        JSONObject usage = new JSONObject();
        usage.put("prompt_tokens", 0);
        usage.put("completion_tokens", 0);
        usage.put("total_tokens", 0);
        resp.put("usage", usage);
        writeJson(ex, 200, resp);
    }

    static void v1CompletionStream(HttpExchange ex,
                                   OllamaInputExtractor.UserInput ui,
                                   ModelCatalog.Resolved resolved,
                                   String completionId) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection", "keep-alive");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();

        final long created = Instant.now().getEpochSecond();
        final String modelName = resolved.model;

        BridgeCommands.sendChatStreamWithModes(
                ui.text, ui.attachments,
                resolved.thinking, resolved.smartSearch, true,
                new StreamListener() {
                    @Override
                    public void onChunk(String text, String type) {
                        if (!"RESPONSE".equals(type)) return;
                        JSONObject chunk = new JSONObject();
                        chunk.put("id", completionId);
                        chunk.put("object", "text_completion");
                        chunk.put("created", created);
                        chunk.put("model", modelName);
                        JSONObject choice = new JSONObject();
                        choice.put("index", 0);
                        choice.put("text", text);
                        choice.put("finish_reason", JSONObject.NULL);
                        chunk.put("choices", new JSONArray().put(choice));
                        try {
                            os.write(("data: " + chunk.toString() + "\n\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (Exception ignored) {}
                    }

                    @Override
                    public void onDone() {
                        try {
                            JSONObject fin = new JSONObject();
                            fin.put("id", completionId);
                            fin.put("object", "text_completion");
                            fin.put("created", created);
                            fin.put("model", modelName);
                            JSONObject choice = new JSONObject();
                            choice.put("index", 0);
                            choice.put("text", "");
                            choice.put("finish_reason", "stop");
                            fin.put("choices", new JSONArray().put(choice));
                            os.write(("data: " + fin.toString() + "\n\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            os.write("data: [DONE]\n\n"
                                    .getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }

                    @Override
                    public void onError(String message) {
                        try {
                            JSONObject err = new JSONObject();
                            err.put("error", new JSONObject()
                                    .put("message", message == null ? "error" : message));
                            os.write(("data: " + err.toString() + "\n\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            os.write("data: [DONE]\n\n"
                                    .getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (Exception ignored) {}
                        try { os.close(); } catch (Exception ignored) {}
                    }
                });
    }

    static void v1CompletionNonStream(HttpExchange ex,
                                      OllamaInputExtractor.UserInput ui,
                                      ModelCatalog.Resolved resolved,
                                      String completionId) {
        final String modelName = resolved.model;
        StringBuilder buf = new StringBuilder();

        BridgeCommands.sendChatStreamWithModes(
                ui.text, ui.attachments,
                resolved.thinking, resolved.smartSearch, true,
                new StreamListener() {
                    @Override public void onChunk(String text, String type) {
                        if ("RESPONSE".equals(type)) buf.append(text);
                    }
                    @Override public void onDone() {
                        try {
                            long created = Instant.now().getEpochSecond();
                            JSONObject resp = new JSONObject();
                            resp.put("id", completionId);
                            resp.put("object", "text_completion");
                            resp.put("created", created);
                            resp.put("model", modelName);

                            JSONObject choice = new JSONObject();
                            choice.put("index", 0);
                            choice.put("text", buf.toString());
                            choice.put("finish_reason", "stop");
                            resp.put("choices", new JSONArray().put(choice));

                            JSONObject usage = new JSONObject();
                            usage.put("prompt_tokens", 0);
                            usage.put("completion_tokens", 0);
                            usage.put("total_tokens", 0);
                            resp.put("usage", usage);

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

    static void handleV1Embeddings(HttpExchange ex) throws IOException {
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
        String model = req.optString("model", MODEL_NAME);

        JSONArray data = new JSONArray();
        for (int i = 0; i < inputs.length(); i++) {
            JSONObject d = new JSONObject();
            d.put("object", "embedding");
            d.put("index", i);
            d.put("embedding", new JSONArray().put(0.0));
            data.put(d);
        }
        JSONObject usage = new JSONObject();
        usage.put("prompt_tokens", 0);
        usage.put("total_tokens", 0);

        JSONObject resp = new JSONObject();
        resp.put("object", "list");
        resp.put("data", data);
        resp.put("model", model);
        resp.put("usage", usage);
        writeJson(ex, 200, resp);
    }

    private static String generateCompletionId(String prefix,
                                               String text,
                                               String model) {
        if (Config.get().isStableCompletionIds()) {
            String key = (text == null ? "" : text) + "|" + (model == null ? "" : model);
            int h = key.hashCode();
            String suffix = Integer.toHexString(h);
            while (suffix.length() < 24) suffix = "0" + suffix;
            return prefix + "-" + suffix.substring(0, 24);
        }
        return prefix + "-" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 24);
    }
}