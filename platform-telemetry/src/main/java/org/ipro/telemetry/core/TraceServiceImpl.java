package org.ipro.telemetry.core;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Реализация {@link TraceService}: окна в trace_settings (JdbcTemplate),
 * кэш активных окон в памяти (проверка при каждом запросе не ходит в БД).
 * Истёкшие окна исключаются при чтении.
 */
public final class TraceServiceImpl implements TraceService {

    private static final Logger log = LoggerFactory.getLogger("ipro.telemetry.trace");

    private static final String SELECT_SQL =
            "SELECT user_id, trace_until FROM trace_settings";
    private static final String INSERT_SQL =
            "INSERT INTO trace_settings (user_id, trace_until, created_at, created_by) VALUES (?, ?, ?, ?)";
    private static final String DELETE_SQL =
            "DELETE FROM trace_settings WHERE user_id = ?";

    private final JdbcTemplate jdbc;
    private final Supplier<EventSink> eventSink;
    private final boolean databaseJournalEnabled;
    private final DbClock clock;
    private final boolean registrySync;
    private final AddressedTraceWindows addressed;
    private final AtomicReference<WindowCache> active = new AtomicReference<>(new WindowCache(Map.of(), 0));
    private volatile boolean restorePending;
    private TransactionTemplate transaction;
    private java.time.Duration targetStaleAfter = java.time.Duration.ofSeconds(60);

    /** Uses the same freshness limit as registry display/publication. */
    public void setTargetStaleAfter(java.time.Duration value) {
        if (value == null || value.isNegative() || value.isZero()) throw new IllegalArgumentException("Invalid TRACE target freshness");
        targetStaleAfter = value;
    }

    @Value("${ipro.telemetry.db-clock.enabled:false}")
    private boolean sampleWithoutWindows;

    public TraceServiceImpl(JdbcTemplate jdbc) {
        this(jdbc, TelemetryBridge::getSink, true);
    }

    public TraceServiceImpl(JdbcTemplate jdbc, Supplier<EventSink> eventSink, boolean databaseJournalEnabled) {
        this(jdbc, eventSink, databaseJournalEnabled, new DbClock(jdbc));
    }

    public TraceServiceImpl(JdbcTemplate jdbc, Supplier<EventSink> eventSink, boolean databaseJournalEnabled,
                            DbClock clock) {
        this(jdbc, eventSink, databaseJournalEnabled, clock, false);
    }

    public TraceServiceImpl(JdbcTemplate jdbc, Supplier<EventSink> eventSink, boolean databaseJournalEnabled,
                            DbClock clock, boolean registrySync) {
        this(jdbc, eventSink, databaseJournalEnabled, clock, registrySync, false, null);
    }

    public TraceServiceImpl(JdbcTemplate jdbc, Supplier<EventSink> eventSink, boolean databaseJournalEnabled,
                            DbClock clock, boolean registrySync, boolean sessionTrace, LocalPresenceRegistry presence) {
        this.jdbc = jdbc;
        this.eventSink = eventSink;
        this.databaseJournalEnabled = databaseJournalEnabled;
        this.clock = clock;
        this.registrySync = registrySync;
        if (sessionTrace && !registrySync) throw new IllegalArgumentException("SESSION TRACE requires enabled registry/trace-sync");
        this.addressed = sessionTrace ? new AddressedTraceWindows(jdbc, clock, presence) : null;
    }

    @Override public boolean addressedTracingEnabled() { return addressed != null; }
    @Override public List<Window> requestedWindows() {
        requireAdmin(); return addressed == null ? List.of() : addressed.requestedWindows();
    }
    @Override public synchronized Window startWindow(Scope scope, int minutes) {
        requireAdmin(); requireRecording(); return addressed().start(Objects.requireNonNull(scope), null, minutes);
    }
    @Override public synchronized Window replaceWindow(Scope scope, UUID expectedWindowId, int minutes) {
        requireAdmin(); requireRecording();
        return addressed().start(Objects.requireNonNull(scope), Objects.requireNonNull(expectedWindowId), minutes);
    }
    @Override public synchronized void stopWindow(Scope scope, UUID expectedWindowId) {
        requireAdmin(); addressed().stop(Objects.requireNonNull(scope), expectedWindowId);
    }
    @Override public synchronized WindowChange changeWindow(Scope scope, UUID expected, Integer minutes, String reason) {
        requireAdmin(); addressed(); Objects.requireNonNull(scope);
        if (reason == null || reason.isBlank() || reason.length() > 500) throw new IllegalArgumentException("TRACE requires a reason of 1..500 characters");
        if (minutes == null && expected == null || minutes != null && (minutes < 1 || minutes > 60))
            throw new IllegalArgumentException("Invalid TRACE command or duration");
        if (minutes != null) requireRecording();
        if (!clock.refresh()) throw timeUnavailable();
        var audit = new TraceControlAudit(UserContext.defaultInstance().currentUsername(),scope,expected,minutes,reason.strip());
        var sink = eventSink.get();
        boolean requestConfirmed=audit.write(sink,clock.reading().time(),"REQUESTED",null);
        if (!requestConfirmed && minutes != null) throw new AuditUnavailableException();
        Window changed;
        try {
            addressed().requireLiveTarget(scope,clock.reading().time(),targetStaleAfter);
            if (minutes == null) { stopWindow(scope,expected); changed=null; }
            else { requireRecording(); changed = addressed().start(scope,expected,minutes,audit.windowId()); }
        } catch (RuntimeException failure) {
            audit.write(sink,clock.reading().time(),failure instanceof WindowConflictException || failure instanceof IllegalArgumentException
                    || failure instanceof AccessDeniedException ? "REJECTED" : "UNCONFIRMED",null);
            throw failure;
        }
        boolean resultConfirmed = audit.write(sink,clock.reading().time(),minutes == null ? "STOPPED" : "STARTED",changed);
        boolean confirmed = requestConfirmed && resultConfirmed;
        if (!confirmed) log.error("TRACE window changed but command audit is incomplete: requestId={} scope={}",audit.requestId(),scope.key());
        return new WindowChange(audit.requestId(),changed,confirmed);
    }
    @Override public Window effectiveWindow(String userId, UUID runId, UUID sessionKey) {
        return addressed == null ? null : addressed.effective(userId, runId, sessionKey);
    }
    private AddressedTraceWindows addressed() {
        if (addressed == null) throw new UnsupportedOperationException("Addressed TRACE is disabled");
        return addressed;
    }
    private static void requireAdmin() {
        requireControl(ALL_USERS);
    }

    List<Window> readAddressedWindows(java.sql.Connection connection, int timeout, Instant now, UUID run) throws java.sql.SQLException {
        var sql = clock.dialect(connection).requireTraceWindows();
        sql.removeEnded(connection, timeout, run);
        return sql.read(connection, timeout, now);
    }
    void applyAddressedWindows(List<Window> windows, DbClock.Anchor anchor, long revision) {
        addressed().apply(windows, anchor, revision);
    }
    Map<UUID, AddressedTraceWindows.AppliedTrace> traceApplications(UUID run) {
        return addressed().applications(run);
    }
    void removeEndedWindows(java.sql.Connection connection, int timeout, UUID run) throws java.sql.SQLException {
        clock.dialect(connection).requireTraceWindows().removeEnded(connection, timeout, run);
    }

    boolean usesRegistrySync() {
        return registrySync;
    }

    /** Загрузить пережившие рестарт окна (до runner'ов приложения). */
    @EventListener
    public synchronized void loadFromDatabase(ContextRefreshedEvent event) {
        if (registrySync) {
            return;
        }
        try {
            Calendar utc = utcCalendar();
            List<TraceWindow> persisted = jdbc.query(SELECT_SQL, (row, index) -> {
                Timestamp until = row.getTimestamp("trace_until", utc);
                return new TraceWindow(row.getString("user_id"), until == null ? null : until.toInstant());
            });
            if (!persisted.isEmpty()) {
                if (!clock.refresh()) {
                    restoreLater(clock.reading().lastError());
                    return;
                }
                DbClock.Anchor anchor = clock.lastAnchor();
                restoreWindows(persisted, anchor);
                reconcile(anchor);
            }
            restorePending = false;
        } catch (DataAccessException failure) {
            restoreLater(failure.getClass().getSimpleName());
        }
        if (!active.get().windows().isEmpty()) {
            log.info("loaded {} active trace window(s) from database", active.get().windows().size());
        }
    }

    private void restoreWindows(List<TraceWindow> persisted, DbClock.Anchor anchor) {
        Instant databaseNow = anchor.at(clock.monotonicNanos());
        Map<String, Instant> live = new HashMap<>();
        for (TraceWindow row : persisted) {
            Instant until = row.traceUntil();
            if (row.userId() != null && until != null && until.isAfter(databaseNow)) {
                live.merge(row.userId(), until, (first, second) -> {
                    log.warn("Multiple live local TRACE windows for '{}'; restoring the earliest deadline", row.userId());
                    return first.isBefore(second) ? first : second;
                });
            }
        }
        active.updateAndGet(previous -> {
            var windows = new HashMap<>(previous.windows());
            live.forEach((user, until) -> windows.putIfAbsent(user, new LocalWindow(until, anchor)));
            return new WindowCache(Map.copyOf(windows), previous.localRevision());
        });
    }

    private void restoreLater(String reason) {
        if (!restorePending) {
            log.warn("Could not restore local TRACE windows; will retry ({})", reason);
        }
        restorePending = true;
    }

    @Scheduled(fixedDelayString = "${ipro.telemetry.db-clock.poll-interval:15s}")
    void refreshTraceClock() {
        if (registrySync) {
            return;
        }
        if (restorePending) {
            loadFromDatabase(null);
            return;
        }
        if (!sampleWithoutWindows) {
            var windows = active.get().windows();
            if (windows.isEmpty()) {
                return;
            }
            long now = clock.monotonicNanos();
            if (windows.values().stream().noneMatch(window -> window.isActive(now))) {
                reconcile(null);
                return;
            }
        }
        if (clock.refresh()) {
            reconcile(clock.lastAnchor());
        }
    }

    @Override
    public synchronized void startTrace(String userId, int minutes) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId is required");
        }
        requireControl(userId);
        if (addressed != null) {
            requireRecording(); addressed.legacyStart(legacyScope(userId), minutes); return;
        }
        if (minutes < 1 || minutes > 60) throw new IllegalArgumentException("TRACE window must be between 1 and 60 minutes");
        requireRecording();
        DbClock.WindowTime time;
        try {
            time = transaction().execute(status -> replaceWindow(userId, minutes));
        } catch (CannotCreateTransactionException failure) {
            throw timeUnavailable();
        }
        changeLocalWindow(userId, new LocalWindow(time.until(), time.anchor()));
        reconcile(time.anchor());
        log.info("trace window started for '{}' until {}", userId, time.until());
    }

    private DbClock.WindowTime replaceWindow(String userId, int minutes) {
        // First SQL in this transaction. On H2 the clock value is anchored to the transaction.
        DbClock.WindowTime window = clock.windowTime(minutes);
        if (window == null) {
            throw timeUnavailable();
        }
        jdbc.update(DELETE_SQL, userId);
        String author = UserContext.defaultInstance().currentUsername();
        jdbc.update(connection -> {
            var insert = connection.prepareStatement(INSERT_SQL);
            insert.setString(1, userId);
            insert.setObject(2, window.until().atOffset(ZoneOffset.UTC));
            insert.setObject(3, window.anchor().time().atOffset(ZoneOffset.UTC));
            insert.setString(4, author);
            return insert;
        });
        return window;
    }

    private static StartUnavailableException timeUnavailable() {
        return new StartUnavailableException(StartAvailability.DATABASE_TIME_UNAVAILABLE,
                "Full tracing requires a current sample of database time");
    }

    private TransactionTemplate transaction() {
        if (transaction == null) {
            transaction = new TransactionTemplate(new JdbcTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
            transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
        return transaction;
    }

    private static Calendar utcCalendar() {
        return Calendar.getInstance(TimeZone.getTimeZone("UTC"));
    }

    @Override
    public StartAvailability startAvailability() {
        if (!databaseJournalEnabled) {
            return StartAvailability.DATABASE_JOURNAL_DISABLED;
        }
        EventSink sink = eventSink.get();
        return sink == null || sink.isNoop() ? StartAvailability.EVENT_SINK_UNAVAILABLE : StartAvailability.AVAILABLE;
    }

    private void requireRecording() {
        switch (startAvailability()) {
            case DATABASE_JOURNAL_DISABLED -> throw new StartUnavailableException(
                    StartAvailability.DATABASE_JOURNAL_DISABLED,
                    "Full tracing requires the database journal (ipro.telemetry.db-journal=true)");
            case EVENT_SINK_UNAVAILABLE -> throw new StartUnavailableException(
                    StartAvailability.EVENT_SINK_UNAVAILABLE, "Full tracing requires an active event sink");
            case DATABASE_TIME_UNAVAILABLE -> throw timeUnavailable();
            case AVAILABLE -> { }
        }
    }

    @Override
    public void startTraceForAll(int minutes) {
        startTrace(ALL_USERS, minutes);
    }

    @Override
    public synchronized void stopTrace(String userId) {
        if (userId == null) {
            return;
        }
        requireControl(userId);
        if (addressed != null) { addressed.legacyStop(legacyScope(userId)); return; }
        jdbc.update(DELETE_SQL, userId);
        changeLocalWindow(userId, null);
        log.info("trace window stopped for '{}'", userId);
    }

    @Override
    public synchronized void stopAllTraces() {
        requireControl(ALL_USERS);
        if (addressed != null) { addressed.legacyStopAll(); return; }
        jdbc.update("DELETE FROM trace_settings");
        active.updateAndGet(previous -> new WindowCache(Map.of(), previous.localRevision() + 1));
        log.info("all trace windows stopped");
    }

    @Override
    public boolean isTraceActive(String userId) {
        if (addressed != null) return addressed.effective(userId, null, null) != null;
        Map<String, LocalWindow> windows = active.get().windows();
        long now = clock.monotonicNanos();
        LocalWindow personal = userId == null ? null : windows.get(userId);
        LocalWindow global = windows.get(ALL_USERS);
        return (personal != null && personal.isActive(now)) || (global != null && global.isActive(now));
    }

    private static void requireControl(String userId) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        boolean authenticated = auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)
                && !"anonymousUser".equals(auth.getPrincipal());
        boolean admin = authenticated && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        if (!authenticated || (!admin && (ALL_USERS.equals(userId) || !auth.getName().equals(userId))))
            throw new AccessDeniedException("TRACE control requires the current user or ROLE_ADMIN for other/all users");
    }

    private void changeLocalWindow(String userId, LocalWindow window) {
        active.updateAndGet(previous -> {
            var windows = new HashMap<>(previous.windows());
            if (window == null) {
                windows.remove(userId);
            } else {
                windows.put(userId, window);
            }
            return new WindowCache(Map.copyOf(windows), previous.localRevision() + 1);
        });
    }

    long localWindowRevision() {
        if (addressed != null) return addressed.revision();
        return active.get().localRevision();
    }

    void applyRegistryWindows(List<TraceWindow> persisted, DbClock.Anchor anchor, long localRevision) {
        WindowCache previous = active.get();
        if (previous.localRevision() != localRevision) {
            return;
        }
        long now = clock.monotonicNanos();
        Map<String, LocalWindow> windows = new HashMap<>();
        for (TraceWindow row : persisted) {
            if (row.userId() == null || row.traceUntil() == null) {
                continue;
            }
            LocalWindow old = previous.windows().get(row.userId());
            var received = new LocalWindow(row.traceUntil(), anchor);
            if (old != null && old.until().equals(received.until()) && !movesTimeForward(old, anchor, now)) {
                received = old;
            }
            windows.put(row.userId(), received);
        }
        // A local command committed after the read must remain visible until the next exchange.
        active.compareAndSet(previous, new WindowCache(Map.copyOf(windows), localRevision));
    }

    private void reconcile(DbClock.Anchor anchor) {
        long now = clock.monotonicNanos();
        active.updateAndGet(previous -> {
            Map<String, LocalWindow> updated = new HashMap<>();
            previous.windows().forEach((user, window) -> {
                LocalWindow adjusted = anchor != null && movesTimeForward(window, anchor, now)
                        ? new LocalWindow(window.until(), anchor) : window;
                if (window.isActive(now) && adjusted.isActive(now)) {
                    updated.put(user, adjusted);
                }
            });
            return new WindowCache(Map.copyOf(updated), previous.localRevision());
        });
    }

    private static boolean movesTimeForward(LocalWindow previous, DbClock.Anchor anchor, long now) {
        return anchor.midpointNanos() - previous.anchor().midpointNanos() >= 0
                && anchor.at(now).isAfter(previous.anchor().at(now));
    }

    @Override
    public List<TraceWindow> activeTraces() {
        if (addressed != null) return addressed.legacyActive();
        long now = clock.monotonicNanos();
        List<TraceWindow> result = new ArrayList<>();
        active.get().windows().forEach((user, window) -> {
            if (window.isActive(now)) {
                result.add(new TraceWindow(user, window.until()));
            }
        });
        return result;
    }

    private record WindowCache(Map<String, LocalWindow> windows, long localRevision) { }

    private static Scope legacyScope(String user) { return ALL_USERS.equals(user) ? Scope.all() : Scope.user(user); }

    private record LocalWindow(Instant until, DbClock.Anchor anchor) {
        boolean isActive(long now) {
            return until.isAfter(anchor.at(now));
        }
    }
}
