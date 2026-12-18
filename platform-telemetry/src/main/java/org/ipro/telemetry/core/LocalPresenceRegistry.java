package org.ipro.telemetry.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.Objects;
import org.ipro.telemetry.api.SessionTerminationService.Command;
import org.ipro.telemetry.api.SessionTerminationService.State;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Process-local presence with monotonic durations and stable database event times. */
public final class LocalPresenceRegistry {

    private static final int DISPLAY_LIMIT = 5;
    private static final int LABEL_LIMIT = 128;
    private static final Comparator<RunningOperation> DISPLAY_ORDER =
            Comparator.comparingLong(RunningOperation::elapsedNanos).reversed()
                    .thenComparing(RunningOperation::operationId);

    private final ConcurrentMap<UUID, Login> logins = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Root> roots = new ConcurrentHashMap<>();
    // One short local boundary for request admission, login/logout, revocation and its unconfirmed receipt.
    private final Object admission = new Object();
    private final Map<UUID, Termination> terminations = new LinkedHashMap<>();
    private final LongSupplier nanoTime;
    private final Supplier<DbClock.EventTime> eventTime;
    private volatile long closeWarningNanos = java.time.Duration.ofMinutes(10).toNanos();
    void closeWarning(java.time.Duration warning) { closeWarningNanos = warning.toNanos(); }

    public LocalPresenceRegistry() {
        this(System::nanoTime);
    }

    public LocalPresenceRegistry(DbClock clock) {
        this.nanoTime = clock::monotonicNanos;
        this.eventTime = clock::eventTime;
    }

    LocalPresenceRegistry(LongSupplier nanoTime) {
        this(nanoTime, Instant::now);
    }

    LocalPresenceRegistry(LongSupplier nanoTime, Supplier<Instant> wallTime) {
        this.nanoTime = nanoTime;
        this.eventTime = () -> {
            Instant wall = wallTime.get();
            return new DbClock.EventTime(nanoTime.getAsLong(), wall);
        };
    }

    void login(UUID sessionKey, String user, BooleanSupplier stillBound) {
        synchronized (admission) {
            if (terminations.values().stream().anyMatch(value -> value.command().target().sessionKey().equals(sessionKey) && value.revokedAt() != null)) return;
            logins.computeIfAbsent(sessionKey, ignored ->
                    stillBound.getAsBoolean() ? new Login(user, eventTime.get()) : null);
        }
    }

    void logout(UUID sessionKey) {
        synchronized (admission) { logins.remove(sessionKey); }
    }

    boolean admit(UUID sessionKey) {
        synchronized (admission) {
            Login login = logins.get(sessionKey);
            return login != null && login.revokedAt == null;
        }
    }

    RequestAdmission enterRequest(UUID sessionKey) {
        synchronized (admission) {
            Login login = logins.get(sessionKey);
            if (login == null || login.revokedAt != null) return null;
            login.requests++;
            return new RequestAdmission(login);
        }
    }

    final class RequestAdmission implements AutoCloseable {
        private Login login;
        private RequestAdmission(Login login) { this.login = login; }
        @Override public void close() {
            synchronized (admission) { if (login != null) { login.requests--; login = null; } }
        }
    }

    List<org.ipro.telemetry.api.SessionTerminationService.Target> closingTargets(UUID owner, UUID after, int limit) {
            var targets = logins.entrySet().stream().filter(entry -> entry.getValue().revokedAt != null)
                    .sorted(Map.Entry.comparingByKey()).toList();
            var page = targets.stream().filter(entry -> after == null || entry.getKey().compareTo(after) > 0).limit(limit).toList();
            if (page.isEmpty()) page = targets.stream().limit(limit).toList();
            return page.stream().map(entry -> new org.ipro.telemetry.api.SessionTerminationService.Target(owner, entry.getKey(), entry.getValue().user)).toList();
    }

    public boolean isClosing(org.ipro.telemetry.api.SessionTerminationService.Target target) {
        synchronized (admission) { return closingLogin(target) != null; }
    }

    public boolean readyToClose(org.ipro.telemetry.api.SessionTerminationService.Target target) {
        synchronized (admission) {
            Login login = closingLogin(target);
            return login != null && login.requests == 0 && roots.values().stream().noneMatch(root -> target.sessionKey().equals(root.sessionKey()));
        }
    }

    private Login closingLogin(org.ipro.telemetry.api.SessionTerminationService.Target target) {
        Login login = logins.get(target.sessionKey());
        return login != null && login.revokedAt != null && Objects.equals(login.user, target.userId()) ? login : null;
    }

    void closed(org.ipro.telemetry.api.SessionTerminationService.Target target) {
        synchronized (admission) { Login login = closingLogin(target); if (login != null) logins.remove(target.sessionKey(), login); }
    }

    void closeProgress(org.ipro.telemetry.api.SessionTerminationService.Target target, String state, java.time.Duration warning, String error) {
        synchronized (admission) {
            Login login = closingLogin(target);
            if (login != null) login.closure = new Closure(state, Math.max(0, nanoTime.getAsLong() - login.revokedNanos) / 1_000_000,
                    nanoTime.getAsLong() - login.revokedNanos >= warning.toNanos(), error);
        }
    }

    Termination terminate(Command command, UUID owner, DbClock clock, int maximumUnconfirmed) {
        return terminate(command, owner, clock, maximumUnconfirmed, () -> true);
    }
    Termination terminate(Command command, UUID owner, DbClock clock, int maximumUnconfirmed, java.util.function.BooleanSupplier accepting) {
        synchronized (admission) {
            if (!command.target().runId().equals(owner)) throw new IllegalArgumentException("Foreign command owner");
            var previous = terminations.get(command.commandId());
            if (previous != null) return previous;
            if (!accepting.getAsBoolean() || Thread.currentThread().isInterrupted()) return null;
            if (terminations.size() >= maximumUnconfirmed) return null;
            // The final freshness/deadline check is inside the same local step as admission exclusion.
            var reading = clock.reading();
            if (reading.quality() != DbClock.Quality.SYNCED) return null;
            State state; String code; Instant revokedAt = null;
            if (command.protocolVersion() != 1) { state = State.UNSUPPORTED; code = "PROTOCOL_VERSION"; }
            else if (!command.expiresAt().isAfter(reading.time())) { state = State.EXPIRED; code = "EXPIRED"; }
            else {
                Login login = logins.get(command.target().sessionKey());
                if (login == null) { state = State.DONE; code = "NOT_FOUND"; }
                else if (!Objects.equals(login.user, command.target().userId())) { state = State.FAILED; code = "TARGET_MISMATCH"; }
                else {
                    state = State.DONE; code = "REVOKED";
                    if (login.revokedAt == null) login.revokedNanos = nanoTime.getAsLong();
                    revokedAt = login.revokedAt == null ? reading.time().truncatedTo(java.time.temporal.ChronoUnit.MICROS) : login.revokedAt;
                    login.revokedAt = revokedAt;
                }
            }
            var result = new Termination(command, state, code, revokedAt);
            terminations.put(command.commandId(), result);
            return result;
        }
    }

    List<Termination> unconfirmedTerminations() {
        synchronized (admission) { return List.copyOf(terminations.values()); }
    }
    void confirmTermination(Termination receipt) {
        synchronized (admission) { terminations.remove(receipt.command().commandId(), receipt); }
    }
    record Termination(Command command, State state, String code, Instant revokedAt) { }

    boolean hasSession(UUID sessionKey, String user) {
        Login login = logins.get(sessionKey);
        return login != null && java.util.Objects.equals(login.user, user);
    }

    List<TraceLogin> traceLogins() {
        return logins.entrySet().stream().map(entry ->
                new TraceLogin(entry.getKey(), entry.getValue().user, entry.getValue().loginTime)).toList();
    }
    record TraceLogin(UUID sessionKey, String user, DbClock.EventTime login) { }

    public boolean openTab(UUID sessionKey, UUID tabId) {
        Login login = logins.get(sessionKey);
        return login != null && login.openTab(tabId, eventTime);
    }

    public void browserReply(UUID sessionKey, UUID tabId) {
        Login login = logins.get(sessionKey);
        if (login != null) login.browserReply(tabId, eventTime);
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
        if (login != null) login.observedAction(tabId, eventTime);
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
            login.complete(root, elapsedNanos, slow, unexpectedOccurrence, eventTime);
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
        List<PublishedSession> sessions = new ArrayList<>(page.size());
        boolean measured = TelemetryGuard.isEnabled();
        for (UUID key : page) {
            Login login = logins.get(key);
            if (login != null) {
                sessions.add(login.publication(key, displays.get(key).snapshot(), measured, nanoTime, closeWarningNanos));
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

    record Publication(Set<UUID> liveKeys, List<PublishedSession> sessions, UUID nextAfter,
                       ActiveOperations instanceOperations) { }

    record PublishedSession(Session session, DbClock.EventTime login, DbClock.EventTime browser,
                            DbClock.EventTime action, DbClock.EventTime completed, boolean closing, Closure closure) {
        PublishedSession(Session session, DbClock.EventTime login, DbClock.EventTime browser,
                         DbClock.EventTime action, DbClock.EventTime completed, boolean closing) {
            this(session, login, browser, action, completed, closing, null);
        }
        PublishedSession(Session session, DbClock.EventTime login, DbClock.EventTime browser,
                         DbClock.EventTime action, DbClock.EventTime completed) {
            this(session, login, browser, action, completed, false);
        }
    }

    record Closure(String state, long waitMillis, boolean delayed, String error) { }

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
        private final DbClock.EventTime loginTime;
        private final Map<UUID, Tab> tabs = new HashMap<>();
        private Long lastBrowser;
        private Long lastAction;
        private UUID activeTab;
        private String activeForm;
        private CompletedOperation completed;
        private PresenceCounters counts;
        private DbClock.EventTime browserTime;
        private DbClock.EventTime actionTime;
        private DbClock.EventTime completedTime;
        private volatile Instant revokedAt;
        private long revokedNanos;
        private int requests;
        private volatile Closure closure;

        private Login(String user, DbClock.EventTime started) {
            this.user = user;
            this.started = started.nanos();
            this.loginTime = started;
        }

        synchronized boolean openTab(UUID id, Supplier<DbClock.EventTime> clock) {
            if (tabs.containsKey(id)) return false;
            browserTime = clock.get();
            lastBrowser = browserTime.nanos();
            tabs.put(id, new Tab(id, lastBrowser));
            return true;
        }

        synchronized void browserReply(UUID id, Supplier<DbClock.EventTime> clock) {
            Tab tab = tabs.get(id);
            if (tab == null) return;
            browserTime = clock.get();
            lastBrowser = browserTime.nanos();
            tabs.put(id, new Tab(id, lastBrowser, tab.lastActionNanos(), tab.activeForm()));
        }

        synchronized void formChanged(UUID id, String form) {
            Tab tab = tabs.get(id);
            if (tab == null) return;
            tabs.put(id, new Tab(id, tab.lastBrowserNanos(), tab.lastActionNanos(), form));
            if (activeTab == null && form != null) activeTab = id;
            if (id.equals(activeTab) && form != null) activeForm = form;
        }

        synchronized void observedAction(UUID id, Supplier<DbClock.EventTime> clock) {
            Tab tab = tabs.get(id);
            if (tab == null) return;
            actionTime = clock.get();
            browserTime = actionTime;
            lastAction = actionTime.nanos();
            lastBrowser = lastAction;
            activeTab = id;
            if (tab.activeForm() != null) activeForm = tab.activeForm();
            tabs.put(id, new Tab(id, lastBrowser, lastAction, tab.activeForm()));
        }

        synchronized void closeTab(UUID id) {
            tabs.remove(id);
        }

        synchronized void complete(Root root, long elapsed, boolean slow, String unexpected,
                                   Supplier<DbClock.EventTime> clock) {
            completedTime = clock.get();
            long now = completedTime.nanos();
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

        synchronized PublishedSession publication(UUID key, ActiveOperations running, boolean measured, LongSupplier clock, long warningNanos) {
            boolean closing = revokedAt != null;
            long waitNanos = Math.max(0, clock.getAsLong() - revokedNanos);
            Closure progress = !closing ? null : new Closure(closure == null ? "QUEUED" : closure.state(), waitNanos / 1_000_000,
                    waitNanos >= warningNanos, closure == null ? null : closure.error());
            return new PublishedSession(snapshot(key, running, measured, clock, false),
                    loginTime, browserTime, actionTime, completedTime, closing, progress);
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
