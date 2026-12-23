package ru.miacomsoft.config;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Загрузчик config.json с живой перезагрузкой.
 *
 * Добавлена поддержка API-ключей:
 *   • apiKeys          — List<String> допустимых ключей (0, 1 или несколько);
 *   • allowEmptyApiKey — разрешать ли запросы без ключа.
 */
public final class Config {
    
    public static final int     DEFAULT_PORT        = 11434;
    public static final int     DEFAULT_PLUGIN_PORT = 11435;
    public static final long    DEFAULT_WATCHDOG_MS = 120_000L;
    public static final long    DEFAULT_MAX_FILE    = 20L * 1024 * 1024;
    public static final long    DEFAULT_MAX_TOTAL   = 50L * 1024 * 1024;
    public static final int     DEFAULT_CONSOLE_W   = 120;
    public static final boolean DEFAULT_DEBUG       = false;
    public static final boolean DEFAULT_ALLOW_EMPTY_API_KEY = true;

    private static volatile Config INSTANCE = null;
    private static volatile File   configFile = null;
    private static volatile WatchService watchService = null;
    private static volatile Thread watcherThread = null;

    private static final List<Runnable> reloadListeners = new CopyOnWriteArrayList<>();

    private static final String DEFAULT_CONFIG_TEMPLATE = """
{
    // ─────────────── HTTP-серверы ───────────────
    // Порт основного API (Ollama + OpenAI-совместимый + Bridge SSE).
    "port": 11434,

    // Порт сервера регистрации Chrome-плагина.
    "pluginPort": 11435,

    // ─────────────── Таймауты и лимиты ───────────────
    "watchdogTimeoutMs": 120000,
    "maxFileBytes": 20971520,
    "maxTotalBytes": 52428800,

    // ─────────────── Консоль и отладка ───────────────
    "consoleWidth": 120,
    "debug": false,

    // ─────────────── Модели ───────────────
    "modelName": "VirtualDeepseek",
    "models": [
        {
            "model":       "VirtualDeepseekThink",
            "thinking":    true,
            "smartSearch": false,
            "description": "Рассуждающая модель DeepSeek (Deep Think)"
        },
        {
            "model":       "VirtualDeepseek",
            "thinking":    false,
            "smartSearch": false,
            "description": "Обычная модель DeepSeek (без рассуждения)"
        },
        {
            "model":       "VirtualDeepseekThinkSearch",
            "thinking":    true,
            "smartSearch": true,
            "description": "Рассуждающая модель DeepSeek + поиск в интернете"
        },
        {
            "model":       "VirtualDeepseekSearch",
            "thinking":    false,
            "smartSearch": true,
            "description": "Обычная модель DeepSeek + поиск в интернете"
        }
    ],

    // ─────────────── Прочее ───────────────
    "deepseekUrl": "https://chat.deepseek.com/",
    "stableCompletionIds": false,

    // ─────────────── API-ключи ───────────────
    // Список допустимых ключей (Bearer / x-api-key / api-key).
    // [] — принимать любой непустой ключ (если allowEmptyApiKey=true);
    // ["sk-virtual-1"] — один ключ;
    // ["sk-1", "sk-2"] — несколько ключей.
    "apiKeys": [],

    // Разрешать запросы без API-ключа (true = локальный режим).
    "allowEmptyApiKey": true
}
""";

    // ---------- поля конфигурации ----------
    private int     port              = DEFAULT_PORT;
    private int     pluginPort        = DEFAULT_PLUGIN_PORT;
    private long    watchdogTimeoutMs = DEFAULT_WATCHDOG_MS;
    private long    maxFileBytes      = DEFAULT_MAX_FILE;
    private long    maxTotalBytes     = DEFAULT_MAX_TOTAL;
    private int     consoleWidth      = DEFAULT_CONSOLE_W;
    private boolean debug             = DEFAULT_DEBUG;
    private String  modelName         = "VirtualDeepseek";
    private String  deepseekUrl       = "https://chat.deepseek.com/";
    private boolean stableCompletionIds = false;

    private List<ModelSpec> models = new ArrayList<>();

    /** Допустимые API-ключи (пустой список — «не заданы»). */
    private List<String> apiKeys = Collections.emptyList();

    /** Разрешать запросы без ключа. */
    private boolean allowEmptyApiKey = DEFAULT_ALLOW_EMPTY_API_KEY;

    private Config() {}

    public static Config get() {
        if (INSTANCE == null) {
            synchronized (Config.class) {
                if (INSTANCE == null) INSTANCE = new Config();
            }
        }
        return INSTANCE;
    }

    public static File getConfigFile() { return configFile; }

    public static void addReloadListener(Runnable r) {
        if (r != null) reloadListeners.add(r);
    }

    // ============================================================
    //  Загрузка
    // ============================================================
    public static synchronized void load(File file) throws IOException {
        Config c = new Config();

        if (file == null) {
            synchronized (Config.class) {
                INSTANCE = c;
                configFile = null;
            }
            return;
        }

        boolean created = false;
        if (!file.isFile()) {
            writeDefaultConfig(file);
            created = true;
            System.out.println("[CONFIG] создан: " + file.getAbsolutePath());
        }

        String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            writeDefaultConfig(file);
            raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            created = true;
            System.out.println("[CONFIG] пустой файл → записан шаблон: " + file.getAbsolutePath());
        }

        String json = stripJsonComments(raw);

        JSONObject obj;
        try {
            obj = new JSONObject(json);
        } catch (JSONException e) {
            printJsonError(json, e);
            throw e;
        }

        c.parseFromJson(obj);

        synchronized (Config.class) {
            INSTANCE = c;
            configFile = file;
        }

        if (!created) {
            System.out.println("[CONFIG] загружен: " + file.getAbsolutePath());
        }
    }

    // ============================================================
    //  Живая перезагрузка
    // ============================================================
    public static synchronized void startWatcher() {
        if (watchService != null) return;

        File f = configFile;
        if (f == null) {
            System.err.println("[CONFIG] watcher: configFile == null — пропуск");
            return;
        }

        final File dir = f.getAbsoluteFile().getParentFile();
        final File target = f.getAbsoluteFile();
        if (dir == null || !dir.isDirectory()) {
            System.err.println("[CONFIG] watcher: директория не найдена: " + dir);
            return;
        }

        try {
            final WatchService ws = FileSystems.getDefault().newWatchService();
            dir.toPath().register(ws,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);

            watchService = ws;

            Thread t = new Thread(() -> {
                System.out.println("[CONFIG] watcher запущен: " + dir.getAbsolutePath());
                while (true) {
                    WatchKey key;
                    try {
                        key = ws.take();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (ClosedWatchServiceException cwse) {
                        return;
                    }

                    boolean touched = false;
                    for (WatchEvent<?> ev : key.pollEvents()) {
                        Object ctx = ev.context();
                        if (ctx == null) continue;
                        String name = ctx.toString();
                        if (target.getName().equals(name)) touched = true;
                    }
                    key.reset();

                    if (touched) {
                        try { Thread.sleep(150); } catch (InterruptedException ignore) { return; }
                        reloadConfig();
                    }
                }
            }, "vd-config-watcher");
            t.setDaemon(true);
            t.start();
            watcherThread = t;

        } catch (IOException ioe) {
            System.err.println("[CONFIG] watcher: не удалось создать WatchService: "
                    + ioe.getMessage());
        }
    }

    public static synchronized void stopWatcher() {
        WatchService ws = watchService;
        watchService = null;
        if (ws != null) {
            try { ws.close(); } catch (IOException ignore) {}
        }
        Thread t = watcherThread;
        watcherThread = null;
        if (t != null) t.interrupt();
    }

    private static synchronized void reloadConfig() {
        File f = configFile;
        if (f == null || !f.isFile()) {
            System.err.println("[CONFIG] reload: файл исчез — оставляем старые значения");
            return;
        }

        String raw;
        try {
            raw = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[CONFIG] reload: чтение не удалось: " + e.getMessage());
            return;
        }

        String json = stripJsonComments(raw);
        JSONObject obj;
        try {
            obj = new JSONObject(json);
        } catch (JSONException e) {
            System.err.println("[CONFIG] reload: ошибка парсинга JSON — "
                    + "оставляем старые значения");
            printJsonError(json, e);
            return;
        }

        Config current = get();
        Config fresh = new Config();
        fresh.parseFromJson(obj);

        current.port                 = fresh.port;
        current.pluginPort           = fresh.pluginPort;
        current.watchdogTimeoutMs    = fresh.watchdogTimeoutMs;
        current.maxFileBytes         = fresh.maxFileBytes;
        current.maxTotalBytes        = fresh.maxTotalBytes;
        current.consoleWidth         = fresh.consoleWidth;
        current.debug                = fresh.debug;
        current.modelName            = fresh.modelName;
        current.deepseekUrl          = fresh.deepseekUrl;
        current.stableCompletionIds  = fresh.stableCompletionIds;
        current.models               = fresh.models;
        current.apiKeys              = fresh.apiKeys;
        current.allowEmptyApiKey     = fresh.allowEmptyApiKey;

        System.out.println("[CONFIG] 🔄 перезагружен: port=" + current.port
                + ", pluginPort=" + current.pluginPort
                + ", watchdog=" + current.watchdogTimeoutMs
                + ", debug=" + current.debug
                + ", models=" + current.models.size()
                + ", apiKeys=" + current.apiKeys.size()
                + ", allowEmptyApiKey=" + current.allowEmptyApiKey);

        for (Runnable r : reloadListeners) {
            try { r.run(); }
            catch (Exception ex) {
                System.err.println("[CONFIG] reload listener error: " + ex.getMessage());
            }
        }
    }

    // ============================================================
    //  Парсинг JSON
    // ============================================================
    private void parseFromJson(JSONObject obj) {
        this.port              = obj.optInt("port", DEFAULT_PORT);
        this.pluginPort        = obj.optInt("pluginPort", DEFAULT_PLUGIN_PORT);
        this.watchdogTimeoutMs = obj.optLong("watchdogTimeoutMs", DEFAULT_WATCHDOG_MS);
        this.maxFileBytes      = obj.optLong("maxFileBytes", DEFAULT_MAX_FILE);
        this.maxTotalBytes     = obj.optLong("maxTotalBytes", DEFAULT_MAX_TOTAL);
        this.consoleWidth      = obj.optInt("consoleWidth", DEFAULT_CONSOLE_W);
        this.debug             = obj.optBoolean("debug", DEFAULT_DEBUG);
        this.modelName         = obj.optString("modelName", "VirtualDeepseek");
        this.deepseekUrl       = obj.optString("deepseekUrl", "https://chat.deepseek.com/");
        this.stableCompletionIds = obj.optBoolean("stableCompletionIds", false);

        this.models = parseModels(obj);
        this.apiKeys = parseApiKeys(obj);
        this.allowEmptyApiKey = obj.optBoolean("allowEmptyApiKey", DEFAULT_ALLOW_EMPTY_API_KEY);
    }

    private static List<String> parseApiKeys(JSONObject obj) {
        List<String> out = new ArrayList<>();

        if (obj.has("apiKeys") && !obj.isNull("apiKeys")) {
            Object v = obj.opt("apiKeys");
            if (v instanceof JSONArray) {
                JSONArray arr = (JSONArray) v;
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i, "");
                    if (s != null) {
                        s = s.trim();
                        if (!s.isEmpty()) out.add(s);
                    }
                }
            } else if (v instanceof String) {
                String s = ((String) v).trim();
                if (!s.isEmpty()) out.add(s);
            }
        } else if (obj.has("apiKey") && !obj.isNull("apiKey")) {
            // Обратная совместимость: одиночное поле "apiKey"
            String s = obj.optString("apiKey", "").trim();
            if (!s.isEmpty()) out.add(s);
        }

        return out.isEmpty() ? Collections.emptyList() : out;
    }

    private static List<ModelSpec> parseModels(JSONObject obj) {
        List<ModelSpec> out = new ArrayList<>();
        JSONArray arr = obj.optJSONArray("models");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                Object o = arr.opt(i);
                if (!(o instanceof JSONObject)) continue;
                JSONObject mo = (JSONObject) o;
                String name = mo.optString("model", "").trim();
                if (name.isEmpty()) continue;
                ModelSpec m = new ModelSpec();
                m.model       = name;
                m.thinking    = mo.optBoolean("thinking", false);
                m.smartSearch = mo.optBoolean("smartSearch", false);
                m.description = mo.optString("description", "");
                out.add(m);
            }
        }
        if (out.isEmpty()) {
            out.add(ModelSpec.of("VirtualDeepseekThink",       true,  false,
                    "Рассуждающая модель DeepSeek (Deep Think)"));
            out.add(ModelSpec.of("VirtualDeepseek",            false, false,
                    "Обычная модель DeepSeek"));
            out.add(ModelSpec.of("VirtualDeepseekThinkSearch", true,  true,
                    "Рассуждающая модель + поиск в интернете"));
            out.add(ModelSpec.of("VirtualDeepseekSearch",      false, true,
                    "Обычная модель + поиск в интернете"));
        }
        return out;
    }

    // ============================================================
    //  Сброс комментариев JSON
    // ============================================================
    static String stripJsonComments(String src) {
        if (src == null || src.isEmpty()) return src;

        StringBuilder out = new StringBuilder(src.length());
        int i = 0, n = src.length();
        boolean inString = false;

        while (i < n) {
            char c = src.charAt(i);

            if (inString) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(src.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == '"') inString = false;
                i++;
                continue;
            }

            if (c == '"') {
                inString = true;
                out.append(c);
                i++;
                continue;
            }

            if (c == '/' && i + 1 < n) {
                char c2 = src.charAt(i + 1);
                if (c2 == '/') {
                    i += 2;
                    while (i < n && src.charAt(i) != '\n') i++;
                    continue;
                }
                if (c2 == '*') {
                    i += 2;
                    while (i + 1 < n
                            && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                        if (src.charAt(i) == '\n') out.append('\n');
                        i++;
                    }
                    i = Math.min(i + 2, n);
                    continue;
                }
            }

            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static void printJsonError(String json, JSONException e) {
        int line = 1, col = 1;
        String msg = String.valueOf(e.getMessage());
        try {
            int at = msg.indexOf(" at ");
            if (at > 0) {
                int pos = Integer.parseInt(
                        msg.substring(at + 4).replaceAll("[^0-9].*$", ""));
                for (int k = 0; k < Math.min(pos, json.length()); k++) {
                    if (json.charAt(k) == '\n') { line++; col = 1; }
                    else col++;
                }
            }
        } catch (Exception ignored) {}
        System.err.println("[CONFIG] JSON parse error at line " + line
                + ", col " + col + ": " + e.getMessage());
    }

    private static void writeDefaultConfig(File file) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        Files.write(file.toPath(),
                DEFAULT_CONFIG_TEMPLATE.getBytes(StandardCharsets.UTF_8));
    }

    // ============================================================
    //  Геттеры
    // ============================================================
    public int     getPort()              { return port; }
    public int     getPluginPort()        { return pluginPort; }
    public long    getWatchdogTimeoutMs() { return watchdogTimeoutMs; }
    public long    getMaxFileBytes()      { return maxFileBytes; }
    public long    getMaxTotalBytes()     { return maxTotalBytes; }
    public int     getConsoleWidth()      { return consoleWidth; }
    public boolean isDebug()              { return debug; }
    public String  getModelName()         { return modelName; }
    public String  getDeepseekUrl()       { return deepseekUrl; }
    public boolean isStableCompletionIds(){ return stableCompletionIds; }

    public List<ModelSpec> getModels() {
        return models == null ? Collections.emptyList()
                : Collections.unmodifiableList(models);
    }

    public ModelSpec findModel(String name) {
        if (name == null) return null;
        String n = name.trim();
        for (ModelSpec m : getModels()) {
            if (m.model.equalsIgnoreCase(n)) return m;
        }
        return null;
    }

    /** Список допустимых API-ключей (никогда не null). */
    public List<String> getApiKeys() {
        return apiKeys == null ? Collections.emptyList()
                : Collections.unmodifiableList(apiKeys);
    }

    /** Разрешать ли запросы без API-ключа. */
    public boolean isAllowEmptyApiKey() {
        return allowEmptyApiKey;
    }

    // ============================================================
    //  Модель
    // ============================================================
    public static final class ModelSpec {
        public String  model       = "";
        public boolean thinking    = false;
        public boolean smartSearch = false;
        public String  description = "";

        public static ModelSpec of(String name, boolean th, boolean ss, String desc) {
            ModelSpec m = new ModelSpec();
            m.model = name;
            m.thinking = th;
            m.smartSearch = ss;
            m.description = desc;
            return m;
        }
    }
}