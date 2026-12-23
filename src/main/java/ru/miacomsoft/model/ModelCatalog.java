package ru.miacomsoft.model;

import ru.miacomsoft.config.Config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Каталог моделей, которые видит клиент DSH Desktop Beta.
 *
 * Модели хранятся в config.json (раздел "models") и перечитываются
 * при горячей перезагрузке. Этот класс — обёртка над Config.getModels().
 *
 * По имени модели определяется набор режимов DeepSeek:
 *   VirtualDeepseekThink       → thinking=true,  smartSearch=false
 *   VirtualDeepseek            → thinking=false, smartSearch=false
 *   VirtualDeepseekThinkSearch → thinking=true,  smartSearch=true
 *   VirtualDeepseekSearch      → thinking=false, smartSearch=true
 *
 * Если клиент пришлёт модель, которой нет в списке — используется
 * первая модель из списка (или "VirtualDeepseek" по умолчанию),
 * и в лог пишется предупреждение.
 */
public final class ModelCatalog {

    /** Имя модели по умолчанию (если клиент не указал или указал неизвестную). */
    public static final String FALLBACK_MODEL = "VirtualDeepseek";

    private ModelCatalog() {}

    // ============================================================
    //  Список моделей
    // ============================================================
    /**
     * Возвращает актуальный список моделей из конфига.
     * Никогда не null. Если в конфиге пусто — вернёт 4 стандартные.
     */
    public static List<Config.ModelSpec> models() {
        List<Config.ModelSpec> list = Config.get().getModels();
        if (list != null && !list.isEmpty()) return list;

        // Страховка: если по какой-то причине models пуст
        List<Config.ModelSpec> fallback = new ArrayList<>();
        fallback.add(Config.ModelSpec.of(FALLBACK_MODEL, false, false, ""));
        return Collections.unmodifiableList(fallback);
    }

    /** Только имена моделей (для /api/tags и /v1/models). */
    public static List<String> names() {
        List<String> out = new ArrayList<>();
        for (Config.ModelSpec m : models()) out.add(m.model);
        return out;
    }

    /** Первая модель — используется как «главная» для /api/tags если клиент не указал. */
    public static String firstModelName() {
        List<Config.ModelSpec> list = models();
        return list.isEmpty() ? FALLBACK_MODEL : list.get(0).model;
    }

    // ============================================================
    //  Разбор имени → режимы
    // ============================================================
    /**
     * Найти спецификацию модели по имени.
     * Если не найдено — вернуть null.
     */
    public static Config.ModelSpec find(String modelName) {
        if (modelName == null) return null;
        String n = modelName.trim();
        for (Config.ModelSpec m : models()) {
            if (m.model.equalsIgnoreCase(n)) return m;
        }
        return null;
    }

    /**
     * Разрешить запрошенное имя модели в {model, thinking, smartSearch}.
     *
     *   • если модель найдена — берём её флаги;
     *   • если не найдена — берём FALLBACK_MODEL с thinking=false / smartSearch=false
     *     (и печатаем предупреждение).
     *
     * Возвращает всегда не-null. В nameResolved — реальное имя модели.
     */
    public static Resolved resolve(String requestedName) {
        Config.ModelSpec spec = find(requestedName);
        if (spec != null) {
            return new Resolved(spec.model, spec.thinking, spec.smartSearch, false);
        }

        // неизвестная модель — fallback
        Config.ModelSpec fb = find(FALLBACK_MODEL);
        if (fb == null) {
            // в конфиге даже fallback отсутствует — берём первую
            List<Config.ModelSpec> list = models();
            fb = list.isEmpty()
                    ? Config.ModelSpec.of(FALLBACK_MODEL, false, false, "")
                    : list.get(0);
        }
        if (requestedName != null && !requestedName.isBlank()) {
            System.out.println("[MODEL] ⚠ неизвестная модель \"" + requestedName
                    + "\" → используется fallback \"" + fb.model + "\"");
        }
        return new Resolved(fb.model, fb.thinking, fb.smartSearch, true);
    }

    /**
     * Результат resolve():
     *   model        — каноническое имя модели (как в конфиге);
     *   thinking     — включить Deep Think;
     *   smartSearch  — включить поиск в интернете;
     *   usedFallback — true, если запрошенная модель не найдена.
     */
    public static final class Resolved {
        public final String  model;
        public final boolean thinking;
        public final boolean smartSearch;
        public final boolean usedFallback;

        public Resolved(String model, boolean thinking,
                        boolean smartSearch, boolean usedFallback) {
            this.model = model;
            this.thinking = thinking;
            this.smartSearch = smartSearch;
            this.usedFallback = usedFallback;
        }

        /** Строка для лога. */
        public String describe() {
            return model
                    + " [thinking=" + thinking
                    + ", smartSearch=" + smartSearch
                    + (usedFallback ? ", FALLBACK" : "") + "]";
        }
    }

    // ============================================================
    //  Для /api/tags и /v1/models: объект «model»
    // ============================================================
    /**
     * Собрать JSON-подобное описание (в виде Map) — удобно для сериализации
     * в Ollama-формате и в OpenAI-формате.
     */
    public static Map<String, Object> asMap(Config.ModelSpec m) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("name", m.model);
        o.put("model", m.model);
        o.put("description", m.description == null ? "" : m.description);
        o.put("thinking", m.thinking);
        o.put("smartSearch", m.smartSearch);
        return o;
    }
}