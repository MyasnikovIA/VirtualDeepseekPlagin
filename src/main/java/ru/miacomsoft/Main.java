package ru.miacomsoft;

import com.sun.net.httpserver.HttpServer;
import ru.miacomsoft.bridge.BridgeCommands;
import ru.miacomsoft.bridge.BridgeRouter;
import ru.miacomsoft.config.Config;
import ru.miacomsoft.ollama.OllamaConstants;
import ru.miacomsoft.ollama.OllamaRouter;
import ru.miacomsoft.server.PluginServer;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Точка входа.
 *
 * Поднимает ДВА HTTP-сервера:
 *   • PORT         (по умолчанию 11434) — Ollama/OpenAI API + Bridge (SSE, /log)
 *   • PLUGIN_PORT  (по умолчанию 11435) — регистрация/сердцебиение Chrome-плагина
 *
 * Вся настройка читается из config.json рядом с jar-файлом (или в CWD).
 * Файл отслеживается через WatchService — изменения подхватываются на лету.
 */
public class Main {

    private static final String CONFIG_FILE_NAME = "config.json";

    public static void main(String[] args) {
        System.out.println("==================================================");
        System.out.println("  VirtualDeepseekPlagin — эмулятор DeepSeek API");
        System.out.println("==================================================");

        // ------------------------------------------------------------
        //  1) Конфигурация
        // ------------------------------------------------------------
        File configFile = new File(CONFIG_FILE_NAME);
        try {
            Config.load(configFile);
        } catch (IOException e) {
            System.err.println("[MAIN] Ошибка загрузки конфига: " + e.getMessage());
            System.exit(1);
            return;
        }

        Config cfg = Config.get();
        System.out.println("[MAIN] config.json : " + configFile.getAbsolutePath());
        System.out.println("[MAIN]   port       : " + cfg.getPort());
        System.out.println("[MAIN]   pluginPort : " + cfg.getPluginPort());
        System.out.println("[MAIN]   watchdog   : " + cfg.getWatchdogTimeoutMs() + " ms");
        System.out.println("[MAIN]   models     : " + cfg.getModels().size());

        // ------------------------------------------------------------
        //  2) Сервер 1: Ollama API + Bridge (порт 11434)
        // ------------------------------------------------------------
        try {
            HttpServer ollamaServer = HttpServer.create(
                    new InetSocketAddress(cfg.getPort()), 0);
            ollamaServer.setExecutor(Executors.newCachedThreadPool());

            // Bridge-контексты (/events, /log, /tabs, /api/command, /api/ajax)
            // регистрируются первыми, чтобы catch-all "/" в OllamaNativeApi
            // их не перехватил.
            BridgeRouter.register(ollamaServer);
            OllamaRouter.register(ollamaServer);

            ollamaServer.start();

            System.out.println();
            System.out.println("[MAIN] Ollama API + Bridge : http://127.0.0.1:" + cfg.getPort());
            System.out.println("[MAIN]   GET  /api/tags              — список моделей (Ollama)");
            System.out.println("[MAIN]   POST /api/chat              — чат (Ollama)");
            System.out.println("[MAIN]   POST /api/generate          — генерация (Ollama)");
            System.out.println("[MAIN]   GET  /v1/models             — список моделей (OpenAI)");
            System.out.println("[MAIN]   POST /v1/chat/completions   — чат (OpenAI)");
            System.out.println("[MAIN]   POST /v1/completions        — completions (OpenAI)");
            System.out.println("[MAIN]   GET  /events?tabId=…        — SSE для плагина");
            System.out.println("[MAIN]   POST /log                   — приём логов/стримов от плагина");
            System.out.println("[MAIN]   POST /api/command           — ручное управление");
        } catch (IOException ioe) {
            System.err.println("[MAIN] Не удалось запустить Ollama-сервер на порту "
                    + cfg.getPort() + ": " + ioe.getMessage());
            System.err.println("       Задайте другой порт через config.json → \"port\"");
            System.exit(1);
        }

        // ------------------------------------------------------------
        //  3) Сервер 2: Plugin (порт 11435)
        // ------------------------------------------------------------
        try {
            HttpServer pluginServer = HttpServer.create(
                    new InetSocketAddress(cfg.getPluginPort()), 0);
            pluginServer.setExecutor(Executors.newCachedThreadPool());
            PluginServer.register(pluginServer);
            pluginServer.start();

            System.out.println();
            System.out.println("[MAIN] Plugin server       : http://127.0.0.1:"
                    + cfg.getPluginPort());
            System.out.println("[MAIN]   POST /api/plugin/register  — регистрация вкладки");
            System.out.println("[MAIN]   POST /api/plugin/heartbeat — сердцебиение");
            System.out.println("[MAIN]   GET  /api/plugin/events    — SSE (служебный)");
        } catch (IOException ioe) {
            System.err.println("[MAIN] Не удалось запустить Plugin-сервер на порту "
                    + cfg.getPluginPort() + ": " + ioe.getMessage());
            System.err.println("       Задайте другой порт через config.json → \"pluginPort\"");
            // Не exit: Ollama-сервер уже работает, плагин может не регистрироваться,
            // но команды всё равно будут работать через /events на 11434.
        }

        // ------------------------------------------------------------
        //  4) Watchdog: таймаут ответа от плагина
        // ------------------------------------------------------------
        ScheduledExecutorService sched =
                Executors.newScheduledThreadPool(2, r -> {
                    Thread t = new Thread(r, "vd-watchdog");
                    t.setDaemon(true);
                    return t;
                });

        sched.scheduleAtFixedRate(BridgeCommands::watchdogTick,
                10, 10, TimeUnit.SECONDS);

        // ------------------------------------------------------------
        //  5) Живая перезагрузка config.json
        // ------------------------------------------------------------
        Config.startWatcher();

        // После каждой перезагрузки config.json перечитываем
        // «горячие» константы (DEBUG, MODEL_NAME, PORT, PLUGIN_PORT).
        Config.addReloadListener(OllamaConstants::applyFromConfig);

        // ------------------------------------------------------------
        //  6) Хук корректной остановки
        // ------------------------------------------------------------
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println();
            System.out.println("[MAIN] Остановка…");
            sched.shutdownNow();
            Config.stopWatcher();
        }, "vd-shutdown"));

        System.out.println();
        System.out.println("--------------------------------------------------");
        System.out.println("  Готов к работе.");
        System.out.println("  1) Откройте Chrome с установленным плагином");
        System.out.println("     (project 5) и зайдите на chat.deepseek.com");
        System.out.println("  2) Плагин зарегистрируется через /events на "
                + cfg.getPort());
        System.out.println("  3) Клиент DSH Desktop Beta → http://127.0.0.1:"
                + cfg.getPort());
        System.out.println("--------------------------------------------------");
        System.out.println();
    }
}