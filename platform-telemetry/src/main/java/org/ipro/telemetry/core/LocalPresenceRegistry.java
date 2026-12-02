package org.ipro.telemetry.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Process-local presence. All timestamps are on the JVM's monotonic time axis. */
public final class LocalPresenceRegistry {

    private static final int DISPLAY_LIMIT = 5;
    private static final int LABEL_LIMIT = 128;
    private static final Comparator<RunningOperation> DISPLAY_ORDER =
            Comparator.comparingLong(RunningOperation::elapsedNanos).reversed()
                    .thenComparing(RunningOperation::operationId);

    private final ConcurrentMap<UUID, Login> logins = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Root> roots = new ConcurrentHashMap<>();
    private final LongSupplier nanoTime;

    public LocalPresenceRegistry() {
        this(System::nanoTime);
    }

    LocalPresenceRegistry(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    void login(UUID sessionKey, String user, BooleanSupplier stillBound) {
        logins.computeIfAbsent(sessionKey, ignored ->
                stillBound.getAsBoolean() ? new Login(user, nanoTime.getAsLong()) : null);
    }

    void logout(UUID sessionKey) {
        logins.remove(sessionKey);
    }

    public boolean openTab(UUID sessionKey, UUID tabId) {
        Login login = logins.get(sessionKey);
        return login != null && login.openTab(tabId, nanoTime);
    }

    public void browserReply(UUID sessionKey, UUID tabId) {
        Login login = logins.get(sessionKey);
        if (login != null) login.browserReply(tabId, nanoTime);
    }

    public void closeTab(UUID sessionKey, UUID tabId) {
        Login login = logins.get(sessionKey);
        if (login != null) login.closeTab(tabId);
    }

    /** The label is built from declared form types, independent of record IDs and routes. */
    public void formChanged(UUID sessionKey, UUID tabId, String declaredForm) {
        Login login = logins.get(sessionKey);
        if (login != null) login.formChanged(tabId, declaredForm == null ? null : operationLabel(declaredForm));
    }

    public void observedAction(UUID sessionKey, UUID tabId) {
        Login login = logins.get(sessionKey);
        if (login != null) login.observedAction(tabId, nanoTime);
    }

    public void unexpectedError(UUID sessionKey, String occurrenceId) {
        if (sessionKey == null || occurrenceId == null || occurrenceId.length() != 36 || !TelemetryGuard.isEnabled()) return;
        Login login = logins.get(sessionKey);
        if (login != null) login.unexpectedError(occurrenceId, nanoTime);
    }

    void rootStarted(UUID sessionKey, String operationId, String name, long startedNanos) {
        UUID owner = sessionKey != null && logins.containsKey(sessionKey) ? sessionKey : null;
        roots.put(operationId, new Root(owner, operationId, operationLabel(name), startedNanos));
    }

    void rootFinished(String operationId, long elapsedNanos, boolean slow, String unexpectedOccurrence) {
        Root root = roots.remove(operationId);
        if (root == null || root.sessionKey() == null) return;
        Login login = logins.get(root.sessionKey());
        if (login != null) {
            login.complete(root, elapsedNanos, slow, unexpectedOccurrence, nanoTime);
        }
    }

    public Snapshot snapshot() {
        long now = nanoTime.getAsLong();
        Map<UUID, Display> displays = new HashMap<>();
        Display instance = new Display();
        roots.forEach((id, root) -> {
            UUID key = root.sessionKey();
            Display display = key == null ? instance : displays.computeIfAbsent(key, ignored -> new Display());
            display.add(new RunningOperation(id, root.label(), Math.max(0, now - root.startedNanos())));
        });
        List<Session> sessions = new ArrayList<>();
        boolean measured = TelemetryGuard.isEnabled();
        logins.forEach((key, login) -> {
            Display display = displays.remove(key);
            sessions.add(login.snapshot(key, display == null ? ActiveOperations.EMPTY : display.snapshot(),
                    measured, nanoTime, true));
        });
        // A root can outlive its login. It remains visible as work of this JVM.
        displays.values().forEach(instance::merge);
        sessions.sort(Comparator.comparing(Session::sessionKey));
        return new Snapshot(now, List.copyOf(sessions), instance.snapshot());
    }

    Publication snapshotForPublication(UUID after, int limit) {
        long now = nanoTime.getAsLong();
        List<UUID> keys = logins.keySet().stream().sorted().toList();
        int start = 0;
        if (after != null) {
            int index = Collections.binarySearch(keys, after);
            start = index < 0 ? -index - 1 : index + 1;
            if (start == keys.size()) start = 0;
        }
        int end = start + Math.min(limit, keys.size() - start);
        List<UUID> page = keys.subList(start, end);
        Set<UUID> liveKeys = Set.copyOf(keys);
        Display instance = new Display();
        Map<UUID, Display> displays = new HashMap<>();
        page.forEach(key -> displays.put(key, new Display()));
        roots.forEach((id, root) -> {
            UUID key = root.sessionKey();
            Display display = key == null || !liveKeys.contains(key) ? instance : displays.get(key);
            if (display != null) {
                display.add(new RunningOperation(id, root.label(), Math.max(0, now - root.startedNanos())));
            }
        });
        List<Session> sessions = new ArrayList<>(page.size());
        boolean measured = TelemetryGuard.isEnabled();
        for (UUID key : page) {
            Login login = logins.get(key);
            if (login != null) {
                sessions.add(login.snapshot(key, displays.get(key).snapshot(), measured, nanoTime, false));
            }
        }
        return new Publication(liveKeys, List.copyOf(sessions), end < keys.size() ? page.getLast() : null,
                instance.snapshot());
    }

    private static String operationLabel(String name) {
        if (name == null || name.isEmpty()) return "operation";
        // Stable code labels only. Query strings, control characters and free text are excluded.
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (!(Character.isLetterOrDigit(ch) || ":._$()<>-".indexOf(ch) >= 0)) return "operation";
        }
        return name.substring(0, Math.min(name.length(), LABEL_LIMIT));
    }

    public record Snapshot(long capturedNanos, List<Session> sessions, ActiveOperations instanceOperations) { }

    record Publication(Set<UUID> liveKeys, List<Session> sessions, UUID nextAfter, ActiveOperations instanceOperations) { }

    public record Session(UUID sessionKey, String user, long loginNanos, Long lastBrowserNanos,
                          List<Tab> tabs, ActiveOperations running, CompletedOperation lastCompleted,
                          Long lastActionNanos, String activeForm, Counters counters) {
        public Session(UUID sessionKey, String user, long loginNanos, Long lastBrowserNanos,
                       List<Tab> tabs, ActiveOperations running, CompletedOperation lastCompleted) {
            this(sessionKey, user, loginNanos, lastBrowserNanos, tabs, running, lastCompleted,
                    null, null, Counters.UNKNOWN);
        }
    }

    public record Tab(UUID tabId, long lastBrowserNanos, Long lastActionNanos, String activeForm) {
        public Tab(UUID tabId, long lastBrowserNanos) {
            this(tabId, lastBrowserNanos, null, null);
        }
    }

    public record Counters(Long slowCount15m, Long errorCount15m, boolean errorsLimited) {
        private static final Counters UNKNOWN = new Counters(null, null, false);
        private static final Counters ZERO = new Counters(0L, 0L, false);
    }

    public record ActiveOperations(int total, List<RunningOperation> items) {
        private static final ActiveOperations EMPTY = new ActiveOperations(0, List.of());
    }

    public record RunningOperation(String operationId, String label, long elapsedNanos) { }

    public record CompletedOperation(String operationId, String label, long elapsedNanos, long completedNanos) { }

    private record Root(UUID sessionKey, String operationId, String label, long startedNanos) { }

    private static final class Login {
        private final String user;
        private final long started;
        private final Map<UUID, Tab> tabs = new HashMap<>();
        private Long lastBrowser;
        private Long lastAction;
        private UUID activeTab;
        private String activeForm;
        private CompletedOperation completed;
        private PresenceCounters counts;

        private Login(String user, long started) {
            this.user = user;
            this.started = started;
        }

        synchronized boolean openTab(UUID id, LongSupplier clock) {
            if (tabs.containsKey(id)) return false;
            lastBrowser = clock.getAsLong();
            tabs.put(id, new Tab(id, lastBrowser));
            return true;
        }

        synchronized void browserReply(UUID id, LongSupplier clock) {
            Tab tab = tabs.get(id);
            if (tab == null) return;
            lastBrowser = clock.getAsLong();
            tabs.put(id, new Tab(id, lastBrowser, tab.lastActionNanos(), tab.activeForm()));
        }

        synchronized void formChanged(UUID id, String form) {
            Tab tab = tabs.get(id);
            if (tab == null) return;
            tabs.put(id, new Tab(id, tab.lastBrowserNanos(), tab.lastActionNanos(), form));
            if (activeTab == null && form != null) activeTab = id;
            if (id.equals(activeTab) && form != null) activeForm = form;
        }

        synchronized void observedAction(UUID id, LongSupplier clock) {
            Tab tab = tabs.get(id);
            if (tab == null) return;
            lastAction = clock.getAsLong();
            lastBrowser = lastAction;
            activeTab = id;
            if (tab.activeForm() != null) activeForm = tab.activeForm();
            tabs.put(id, new Tab(id, lastBrowser, lastAction, tab.activeForm()));
        }

        synchronized void closeTab(UUID id) {
            tabs.remove(id);
        }

        synchronized void complete(Root root, long elapsed, boolean slow, String unexpected, LongSupplier clock) {
            long now = clock.getAsLong();
            completed = new CompletedOperation(root.operationId(), root.label(), elapsed, now);
            if (slow) counters().slow(now);
            if (unexpected != null) counters().error(now, unexpected);
        }

        synchronized void unexpectedError(String occurrence, LongSupplier clock) {
            counters().error(clock.getAsLong(), occurrence);
        }

        private PresenceCounters counters() {
            if (counts == null) counts = new PresenceCounters();
            return counts;
        }

        synchronized Session snapshot(UUID key, ActiveOperations running, boolean measured, LongSupplier clock,
                                      boolean includeTabs) {
            List<Tab> tabStates = includeTabs
                    ? tabs.values().stream().sorted(Comparator.comparing(Tab::tabId)).toList() : List.of();
            Counters report = !measured ? Counters.UNKNOWN
                    : counts == null ? Counters.ZERO : counts.snapshot(clock.getAsLong());
            return new Session(key, user, started, lastBrowser, tabStates, running, completed,
                    lastAction, activeForm, report);
        }
    }

    private static final class Display {
        private int total;
        private final List<RunningOperation> items = new ArrayList<>(DISPLAY_LIMIT);

        void add(RunningOperation operation) {
            total++;
            offer(operation);
        }

        void merge(Display display) {
            total += display.total;
            display.items.forEach(this::offer);
        }

        private void offer(RunningOperation operation) {
            int index = 0;
            while (index < items.size() && DISPLAY_ORDER.compare(items.get(index), operation) <= 0) index++;
            if (index == DISPLAY_LIMIT) return;
            if (items.size() == DISPLAY_LIMIT) items.removeLast();
            items.add(index, operation);
        }

        ActiveOperations snapshot() {
            return total == 0 ? ActiveOperations.EMPTY : new ActiveOperations(total, List.copyOf(items));
        }
    }
}
