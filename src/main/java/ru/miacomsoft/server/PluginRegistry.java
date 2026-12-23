package ru.miacomsoft.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Реестр подключённых вкладок плагина + очередь исходящих команд.
 *
 * Одна вкладка = один tabId (UUID из плагина). Вкладка жива, пока не истечёт
 * heartbeat (см. PluginConstants.HEARTBEAT_TTL_MS).
 *
 * ВАЖНО: в проекте 6 нет аккаунтов — accountId и email просто хранятся,
 * но не используются для ротации. Всегда «одна активная вкладка» —
 * та, что первой зарегистрировалась.
 */
public final class PluginRegistry {

    public static final class TabEntry {
        public final String tabId;
        public volatile String accountId;
        public volatile String email;
        public volatile String url;
        public volatile String userAgent;
        public volatile boolean loggedIn;
        public volatile long lastSeenAt = System.currentTimeMillis();
        public final BlockingQueue<String> outbound = new LinkedBlockingQueue<>();

        TabEntry(String tabId) { this.tabId = tabId; }

        public boolean isAlive() {
            return System.currentTimeMillis() - lastSeenAt
                    < PluginConstants.HEARTBEAT_TTL_MS;
        }
    }

    private static final Map<String, TabEntry> tabsById = new ConcurrentHashMap<>();

    private PluginRegistry() {}

    // ---------- регистрация ----------
    public static TabEntry register(String tabId, String accountId, String email,
                                    String url, String userAgent) {
        TabEntry t = tabsById.computeIfAbsent(tabId, TabEntry::new);
        t.accountId  = accountId;
        t.email      = email;
        t.url        = url;
        t.userAgent  = userAgent;
        t.lastSeenAt = System.currentTimeMillis();
        return t;
    }

    public static void heartbeat(String tabId) {
        TabEntry t = tabsById.get(tabId);
        if (t != null) t.lastSeenAt = System.currentTimeMillis();
    }

    public static TabEntry get(String tabId) {
        return tabId == null ? null : tabsById.get(tabId);
    }

    public static void unregister(String tabId) {
        tabsById.remove(tabId);
    }

    // ---------- готовность ----------
    /**
     * Есть ли хотя бы одна живая вкладка с loggedIn=true.
     * Используется PluginServer.ensureStarted() — no-op в проекте 6,
     * но интерфейс сохранён для совместимости.
     */
    public static boolean hasReadyTab() {
        for (TabEntry t : tabsById.values()) {
            if (t.isAlive() && t.loggedIn) return true;
        }
        return false;
    }

    public static List<TabEntry> snapshot() {
        return new ArrayList<>(tabsById.values());
    }

    // ---------- исходящие команды ----------
    public static boolean send(String tabId, String json) {
        TabEntry t = tabsById.get(tabId);
        if (t == null) return false;
        t.outbound.offer(json);
        return true;
    }

    public static void broadcast(String json) {
        for (TabEntry t : tabsById.values()) {
            if (t.isAlive()) t.outbound.offer(json);
        }
    }
}