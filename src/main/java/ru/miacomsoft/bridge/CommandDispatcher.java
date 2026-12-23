package ru.miacomsoft.bridge;

import org.json.JSONObject;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Очередь команд + жизненный цикл активного стрима + роутинг чанков.
 *
 * ─── ИСПРАВЛЕНИЕ (проект 6) ─────────────────────────────────────
 *  Убраны все вызовы BlitzAccountManager — в проекте 6 блиц-менеджера нет.
 *
 *    • onBrowserFailedForAccount: логирует, но не запускает новый аккаунт.
 *    • watchdogTick, секция «нет вкладки > NO_TAB_TIMEOUT_MS»:
 *      логирует, но не запускает новый аккаунт.
 *    • onTokenLimit: только сдвигает retry (scheduleRetry), не дёргает
 *      Blitz.onLimitReached.
 *    • onBye: не дёргает Blitz.onTabClosed.
 *
 *  Всё остальное (enqueue / trySendNext / onStreamChunk / onStreamDone /
 *  onResult / onError / clearServingTabIf) — как в проекте 4.
 * ────────────────────────────────────────────────────────────────
 */
public final class CommandDispatcher {

    private static final BlockingDeque<PendingCommand> commandQueue = new LinkedBlockingDeque<>();
    private static final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(1, r -> {
                Thread t = new Thread(r, "vd-dispatcher");
                t.setDaemon(true);
                return t;
            });

    /** До какого времени мы готовы ждать появления новой вкладки (10 минут). */
    private static volatile long retryDeadline = 0;
    private static final long MAX_WAIT_MS = 600_000L;

    /** Если команда ждёт > NO_TAB_TIMEOUT_MS, но вкладки нет — логируем. */
    private static final long NO_TAB_TIMEOUT_MS = 20_000L;
    private static volatile long lastNoTabRetryAt = 0;

    private static volatile String  activeStreamId      = null;
    private static volatile String  activeStreamType    = null;
    private static volatile StreamListener activeListener = null;
    private static volatile boolean activeFromStdin     = false;
    private static volatile boolean activeIsChatCommand = false;
    private static volatile boolean awaitingResponse    = false;
    private static volatile long    lastActivityAt      = System.currentTimeMillis();

    private static volatile String activeServingTabId = null;
    private static volatile String activeCommandType  = null;
    private static volatile PendingCommand activePendingCommand = null;

    private static final Object streamLock = new Object();
    private static final Set<String> rejectedStreams =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    private CommandDispatcher() {}

    // ============================================================
    //  Управление задержкой
    // ============================================================
    public static synchronized void scheduleRetry(long delayMs) {
        retryDeadline = System.currentTimeMillis() + MAX_WAIT_MS;

        scheduler.schedule(() -> {
            ConsoleWriter.get().ensureNewline();
            System.out.println("[DISPATCHER] ⏳ " + (delayMs / 1000)
                    + " сек прошло, ищем активную вкладку…");
            System.out.print("> "); System.out.flush();
            trySendNext();
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    // ============================================================
    //  enqueue / dispatch
    // ============================================================
    public static synchronized void enqueue(PendingCommand cmd) {
        commandQueue.offer(cmd);
        if (retryDeadline == 0) {
            retryDeadline = System.currentTimeMillis() + MAX_WAIT_MS;
        }
        trySendNext();
    }

    static synchronized void trySendNext() {
        if (awaitingResponse) return;

        BrowserTab c = TabRegistry.pickActiveForDispatch();
        if (c == null) {
            if (retryDeadline > 0) {
                if (System.currentTimeMillis() > retryDeadline) {
                    retryDeadline = 0;
                    StreamListener l = activeListener;
                    activeListener = null;
                    activePendingCommand = null;
                    if (l != null) {
                        try {
                            l.onError("timeout: no active browser after 10 minutes");
                        } catch (Exception ignored) {}
                    }
                } else {
                    scheduler.schedule(CommandDispatcher::trySendNext,
                            1500, TimeUnit.MILLISECONDS);
                }
            }
            return;
        }

        retryDeadline = 0;

        PendingCommand cmd = commandQueue.poll();
        if (cmd == null) return;

        awaitingResponse = true;
        activeListener = cmd.listener;
        activeFromStdin = cmd.fromStdin;
        activeIsChatCommand = cmd.isChatCommand;
        activeServingTabId = c.tabId;
        activePendingCommand = cmd;
        lastActivityAt = System.currentTimeMillis();

        try {
            activeCommandType = new JSONObject(cmd.json).optString("type", "");
        } catch (Exception e) {
            activeCommandType = null;
        }

        c.queue.offer(cmd.json);
    }

    public static void touchActivity() {
        lastActivityAt = System.currentTimeMillis();
    }

    // ============================================================
    //  НОВОЕ (проект 6): браузер не поднялся / плагин не подключился
    //  (без BlitzAccountManager — только логируем)
    // ============================================================
    public static synchronized void onBrowserFailedForAccount(String accountId,
                                                              String reason) {
        if (accountId == null) return;

        boolean hasWaitingWork = awaitingResponse
                || !commandQueue.isEmpty()
                || activePendingCommand != null;

        ConsoleWriter.get().ensureNewline();
        System.out.println("[DISPATCHER] onBrowserFailedForAccount: account="
                + accountId + " reason=" + (reason == null ? "?" : reason)
                + " hasWaitingWork=" + hasWaitingWork);
        System.out.print("> "); System.out.flush();

        if (!hasWaitingWork) return;

        PendingCommand retryCmd = null;
        StreamListener oldListener = null;

        synchronized (streamLock) {
            if (awaitingResponse && activePendingCommand != null) {
                retryCmd = activePendingCommand;
                oldListener = activeListener;
            }
            activeListener = null;
            awaitingResponse = false;
            activeFromStdin = false;
            activeIsChatCommand = false;
            activeServingTabId = null;
            activeStreamId = null;
            activeStreamType = null;
            activeCommandType = null;
            activePendingCommand = null;
        }

        if (retryCmd != null) {
            commandQueue.offerFirst(retryCmd);
            System.out.println("[DISPATCHER] команда возвращена в очередь (account="
                    + accountId + ")");
            System.out.print("> "); System.out.flush();
        } else if (oldListener != null) {
            try {
                oldListener.onError("browser failed: " + reason);
            } catch (Exception ignored) {}
        }

        // В проекте 6 нет Blitz — не запускаем новый аккаунт автоматически.
        // Пользователь должен сам открыть Chrome с плагином.
        scheduleRetry(3000);
    }

    // ============================================================
    //  watchdog
    // ============================================================
    public static void watchdogTick() {
        // ---- 1) Классический watchdog: стрим не приходит слишком долго ----
        if (awaitingResponse
                && System.currentTimeMillis() - lastActivityAt
                > BridgeConstants.WATCHDOG_TIMEOUT_MS) {

            StreamListener l;
            boolean wasStdin;

            synchronized (streamLock) {
                l = activeListener;
                wasStdin = activeFromStdin;
                activeListener = null;
                awaitingResponse = false;
                activeFromStdin = false;
                activeIsChatCommand = false;
                activeServingTabId = null;
                activeStreamId   = null;
                activeStreamType = null;
                activeCommandType = null;
                activePendingCommand = null;
            }

            if (l != null) {
                try { l.onError("watchdog timeout"); } catch (Exception ignored) {}
            } else if (wasStdin) {
                ConsoleWriter.get().ensureNewline();
                System.out.println("[!] watchdog timeout");
                System.out.print("> "); System.out.flush();
            }
            trySendNext();
            return;
        }

        // ---- 2) Ждём вкладку слишком долго, но её всё нет ----
        if (!awaitingResponse
                && retryDeadline > 0
                && !commandQueue.isEmpty()
                && TabRegistry.pickActiveForDispatch() == null) {

            long now = System.currentTimeMillis();
            if (now - lastNoTabRetryAt > NO_TAB_TIMEOUT_MS) {
                lastNoTabRetryAt = now;

                ConsoleWriter.get().ensureNewline();
                System.out.println("[DISPATCHER] нет вкладки "
                        + (NO_TAB_TIMEOUT_MS / 1000) + " сек, а в очереди "
                        + commandQueue.size() + " команд — "
                        + "откройте Chrome с плагином на chat.deepseek.com");
                System.out.print("> "); System.out.flush();
            }
        }
    }

    // ============================================================
    //  /log: stream chunks
    // ============================================================
    public static void onStreamChunk(String sid, String text, String sType) {
        if (sid.isEmpty()) return;

        ConsoleWriter cw = ConsoleWriter.get();
        StreamListener l;

        synchronized (streamLock) {
            if (rejectedStreams.contains(sid)) return;

            if (activeStreamId == null) {
                activeStreamId = sid;
                activeStreamType = null;
            } else if (!activeStreamId.equals(sid)) {
                rejectedStreams.add(sid);
                return;
            }

            if (!sType.equals(activeStreamType)) {
                if (activeStreamType != null) cw.finishStream();
                cw.printTag("THINK".equals(sType) ? "[THINK] " : "[DEEPSEEK] ");
                activeStreamType = sType;
            }
            cw.appendStreamText(text);

            l = activeListener;
        }

        if (l != null) {
            try {
                l.onChunk(text, sType);
            } catch (Exception e) {
                System.err.println("[DISPATCHER] listener.onChunk failed: " + e.getMessage());
            }
        }
    }

    public static void onStreamDone(String sid) {
        if (sid.isEmpty()) return;
        StreamListener l = null;
        boolean wasStdin = false;

        synchronized (streamLock) {
            if (rejectedStreams.remove(sid)) return;
            boolean wasActive = sid.equals(activeStreamId);
            boolean orphan = (activeStreamId == null && awaitingResponse);

            if (wasActive || orphan) {
                if (wasActive && activeStreamType != null) {
                    ConsoleWriter.get().finishStream();
                }
                activeStreamId = null;
                activeStreamType = null;
                activeServingTabId = null;
                l = activeListener;
                wasStdin = activeFromStdin;
                activeListener = null;
                awaitingResponse = false;
                activeFromStdin = false;
                activeIsChatCommand = false;
                activeCommandType = null;
                activePendingCommand = null;
            }
        }

        if (l != null) {
            try { l.onDone(); } catch (Exception e) {
                System.err.println("[DISPATCHER] listener.onDone failed: " + e.getMessage());
            }
        }

        trySendNext();

        if (wasStdin) {
            System.out.print("> ");
            System.out.flush();
        }
    }

    // ============================================================
    //  /log: result
    // ============================================================
    public static void onResult(String text) {
        if (text == null) text = "";
        if (text.startsWith("sent:")) return;
        if ("send".equals(activeCommandType)) return;

        StreamListener l;
        synchronized (streamLock) {
            l = activeListener;
            activeListener = null;
            awaitingResponse = false;
            activeFromStdin = false;
            activeIsChatCommand = false;
            activeServingTabId = null;
            activeStreamId   = null;
            activeStreamType = null;
            activeCommandType = null;
            activePendingCommand = null;
        }

        ConsoleWriter.get().ensureNewline();

        if (l != null) {
            try { l.onDone(); } catch (Exception e) {
                System.err.println("[DISPATCHER] listener.onDone failed: " + e.getMessage());
            }
        } else {
            System.out.println("✓ " + text);
            System.out.print("> ");
            System.out.flush();
        }

        trySendNext();
    }

    // ============================================================
    //  /log: error
    // ============================================================
    public static void onError(String text) {
        StreamListener l;
        synchronized (streamLock) {
            l = activeListener;
            activeListener = null;
            awaitingResponse = false;
            activeFromStdin = false;
            activeIsChatCommand = false;
            activeServingTabId = null;
            activeStreamId   = null;
            activeStreamType = null;
            activeCommandType = null;
            activePendingCommand = null;
        }

        ConsoleWriter.get().ensureNewline();

        if (text != null && !text.isEmpty()) {
            System.out.println("[!] " + text);
        }
        System.out.print("> ");
        System.out.flush();

        if (l != null) {
            try { l.onError(text); } catch (Exception e) {
                System.err.println("[DISPATCHER] listener.onError failed: " + e.getMessage());
            }
        }
        trySendNext();
    }

    // ============================================================
    //  /log: bye
    // ============================================================
    public static void onBye(String tabId, String reason) {
        if (tabId == null || tabId.isEmpty()) return;

        BrowserTab c = TabRegistry.findClient(tabId);
        if (c != null) {
            c.closeReason = reason == null ? "" : reason;
            c.active = false;
            c.queue.offer("__close__");
            TabRegistry.removeClient(c);
        }

        TabRegistry.clearSelectedIf(tabId);

        boolean wasServing = tabId.equals(activeServingTabId);
        boolean skipTrySendNext = false;

        if (wasServing) {
            StreamListener l;
            boolean wasStdin;
            PendingCommand retryCmd = null;

            synchronized (streamLock) {
                l = activeListener;
                wasStdin = activeFromStdin;

                boolean isLimit = reason != null
                        && (reason.contains("token-limit")
                        || reason.contains("pagehide"));
                if (activeIsChatCommand && isLimit && activePendingCommand != null) {
                    retryCmd = activePendingCommand;
                    activeListener = null;
                } else {
                    activeListener = null;
                }

                awaitingResponse = false;
                activeFromStdin = false;
                activeIsChatCommand = false;
                activeServingTabId = null;
                activeStreamId = null;
                activeStreamType = null;
                activeCommandType = null;
                activePendingCommand = null;
            }

            if (retryCmd != null) {
                ConsoleWriter.get().ensureNewline();
                System.out.println("[DISPATCHER] вкладка закрыта, "
                        + "возвращаем команду в очередь…");
                System.out.print("> "); System.out.flush();
                commandQueue.offerFirst(retryCmd);
                scheduleRetry(5000);
                skipTrySendNext = true;
            } else if (l != null) {
                try {
                    l.onError("tab closed: " + BridgeUtils.shortId(tabId));
                } catch (Exception ignored) {}
            } else if (wasStdin) {
                ConsoleWriter.get().ensureNewline();
                System.out.println("[!] tab closed: " + BridgeUtils.shortId(tabId));
                System.out.print("> ");
                System.out.flush();
            }
        }

        ConsoleWriter.get().ensureNewline();
        System.out.println("[BYE] tab " + BridgeUtils.shortId(tabId)
                + " closed"
                + (reason != null && !reason.isEmpty() ? " (" + reason + ")" : ""));
        System.out.print("> ");
        System.out.flush();

        if (!skipTrySendNext) {
            trySendNext();
        }
    }

    // ============================================================
    //  /log: token-limit
    // ============================================================
    public static void onTokenLimit(String tabId, String resetOn) {
        BrowserTab c = TabRegistry.findClient(tabId);
        if (c == null) return;
        boolean wasFirstTime = !c.tokenExhausted;
        c.tokenExhausted = true;

        boolean wasServing = tabId.equals(activeServingTabId) && awaitingResponse;
        StreamListener l = null;
        boolean wasStdin = false;
        PendingCommand retryCmd = null;

        if (wasServing) {
            synchronized (streamLock) {
                l = activeListener;
                wasStdin = activeFromStdin;

                if (activeIsChatCommand && activePendingCommand != null) {
                    retryCmd = activePendingCommand;
                    activeListener = null;
                } else {
                    activeListener = null;
                }

                awaitingResponse = false;
                activeFromStdin = false;
                activeIsChatCommand = false;
                activeServingTabId = null;
                activeStreamId = null;
                activeStreamType = null;
                activeCommandType = null;
                activePendingCommand = null;
            }
        }

        if (wasFirstTime) {
            ConsoleWriter.get().ensureNewline();
            System.out.println("[LIMIT] tab " + BridgeUtils.shortId(tabId)
                    + " hit usage limit. Reset: "
                    + (resetOn.isEmpty() ? "?" : resetOn));
            System.out.print("> ");
            System.out.flush();
        }

        if (wasServing) {
            TabRegistry.clearSelectedIf(tabId);
            if (retryCmd != null) {
                System.out.println("[DISPATCHER] лимит, возвращаем команду в очередь "
                        + "и продлеваем ожидание…");
                System.out.print("> "); System.out.flush();
                commandQueue.offerFirst(retryCmd);
                scheduleRetry(5000);
            } else if (l != null) {
                try {
                    l.onError("usage limit reached: " + resetOn);
                } catch (Exception ignored) {}
                trySendNext();
            } else if (wasStdin) {
                ConsoleWriter.get().ensureNewline();
                System.out.println("[!] usage limit reached: " + resetOn);
                System.out.print("> ");
                System.out.flush();
                trySendNext();
            }
        }
    }

    // ============================================================
    //  SSE disconnect
    // ============================================================
    public static synchronized void clearServingTabIf(String tabId) {
        if (tabId != null && tabId.equals(activeServingTabId)) {
            activeServingTabId = null;
        }
    }
}