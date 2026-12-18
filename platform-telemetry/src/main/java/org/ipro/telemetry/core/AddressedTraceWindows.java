package org.ipro.telemetry.core;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.ipro.telemetry.api.TraceService.Scope;
import org.ipro.telemetry.api.TraceService.ScopeType;
import org.ipro.telemetry.api.TraceService.Window;
import org.ipro.telemetry.api.TraceService.WindowConflictException;
import org.ipro.telemetry.api.UserContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Addressed protocol only; legacy profiles never construct this store or execute its SQL. */
final class AddressedTraceWindows {
    private final JdbcTemplate jdbc;
    private final DbClock clock;
    private final LocalPresenceRegistry presence;
    private final TransactionTemplate transaction;
    private final AtomicReference<Cache> active = new AtomicReference<>(new Cache(Map.of(), 0));
    // Guarded by this; removed with local logins, never inferred from heartbeat.
    private final Map<UUID, AppliedTrace> applications = new HashMap<>();
    private final UUID localRun = UUID.fromString(Operation.defaultOrigin().runId());

    AddressedTraceWindows(JdbcTemplate jdbc, DbClock clock, LocalPresenceRegistry presence) {
        this.jdbc = jdbc; this.clock = clock; this.presence = Objects.requireNonNull(presence, "SESSION TRACE requires local presence");
        transaction = new TransactionTemplate(new JdbcTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(5);
    }

    Window start(Scope scope, UUID expected, int minutes) {
        return start(scope,expected,minutes,UUID.randomUUID());
    }
    Window start(Scope scope, UUID expected, int minutes, UUID windowId) {
        if (minutes < 1 || minutes > 60) throw new IllegalArgumentException("TRACE window must be between 1 and 60 minutes");
        Applied applied;
        try {
            applied = transaction.execute(status -> {
                var time = clock.windowTime(minutes);
                if (time == null) throw new org.ipro.telemetry.api.TraceService.StartUnavailableException(
                        org.ipro.telemetry.api.TraceService.StartAvailability.DATABASE_TIME_UNAVAILABLE,
                        "Full tracing requires a current sample of database time");
                var window = new Window(scope, windowId, time.until(), time.anchor().time(),
                        UserContext.defaultInstance().currentUsername());
                jdbc.execute((ConnectionCallback<Void>) connection -> {
                    var sql = clock.dialect(connection).requireTraceWindows();
                    if (!sql.liveSession(connection, 2, scope)) throw new IllegalArgumentException("TRACE session is unavailable or unsupported");
                    // An expired row is not an active request. Reclaim its exact generation by CAS.
                    var previous = expected == null ? sql.find(connection,2,scope) : null;
                    UUID generation = previous != null && !previous.traceUntil().isAfter(window.createdAt()) ? previous.windowId() : expected;
                    int changed = generation == null ? sql.start(connection, 2, window) : sql.replace(connection, 2, window, generation);
                    if (changed != 1) throw new WindowConflictException();
                    return null;
                });
                return new Applied(window, time.anchor());
            });
        } catch (DuplicateKeyException conflict) { throw new WindowConflictException(); }
        catch (org.springframework.transaction.CannotCreateTransactionException unavailable) {
            throw new org.ipro.telemetry.api.TraceService.StartUnavailableException(
                    org.ipro.telemetry.api.TraceService.StartAvailability.DATABASE_TIME_UNAVAILABLE,
                    "Full tracing requires a current sample of database time");
        }
        change(scope.key(), new Cached(applied.window(), applied.anchor(), clock.eventTime()));
        return applied.window();
    }

    void stop(Scope scope, UUID expected) {
        Objects.requireNonNull(expected, "expectedWindowId");
        transaction.executeWithoutResult(status -> jdbc.execute((ConnectionCallback<Void>) connection -> {
            if (clock.dialect(connection).requireTraceWindows().stop(connection, 2, scope, expected) != 1)
                throw new WindowConflictException();
            return null;
        }));
        change(scope.key(), null);
    }

    void requireLiveTarget(Scope scope, Instant now, java.time.Duration staleAfter) {
        if (scope.type() != ScopeType.SESSION) return;
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            if (!clock.dialect(connection).requireTraceWindows().freshSession(connection,2,scope,now.minus(staleAfter)))
                throw new IllegalArgumentException("TRACE session is unavailable, stale or unsupported");
            return null;
        });
    }

    // Old API can observe/modify USER/ALL only and still participates in generation checks.
    void legacyStart(Scope scope, int minutes) {
        Window previous = find(scope);
        start(scope, previous == null ? null : previous.windowId(), minutes);
    }
    void legacyStop(Scope scope) {
        Window previous = find(scope);
        if (previous != null) stop(scope, previous.windowId());
        else change(scope.key(), null);
    }
    void legacyStopAll() {
        transaction.executeWithoutResult(status -> jdbc.execute((ConnectionCallback<Void>) connection -> {
            var sql = clock.dialect(connection).requireTraceWindows();
            var rows = sql.readLegacy(connection, 2);
            for (Window window : rows) if (sql.stop(connection, 2, window.scope(), window.windowId()) != 1)
                throw new WindowConflictException();
            return null;
        }));
        clearLegacy();
    }
    private synchronized void clearLegacy() {
        var event = clock.eventTime();
        active.updateAndGet(previous -> {
            var sessions = new HashMap<>(previous.windows());
            sessions.values().removeIf(window -> window.window().scope().type() != ScopeType.SESSION);
            return new Cache(Map.copyOf(sessions), previous.revision() + 1);
        });
        refreshApplications(localRun, event);
    }
    private Window find(Scope scope) {
        return jdbc.execute((ConnectionCallback<Window>) connection -> clock.dialect(connection).requireTraceWindows().find(connection, 2, scope));
    }
    List<Window> requestedWindows() {
        return transaction.execute(status -> jdbc.execute((ConnectionCallback<List<Window>>) connection -> {
            var dialect = clock.dialect(connection);
            try (var statement = connection.createStatement()) {
                statement.setQueryTimeout(2);
                return dialect.requireTraceWindows().read(connection, 2, dialect.clock().read(statement));
            }
        }));
    }
    Window effective(String user, UUID run, UUID session) {
        Cache snapshot = active.get(); long now = clock.monotonicNanos();
        Cached selected = effective(snapshot, user, run, session, now);
        return selected == null ? null : selected.window();
    }
    private Cached effective(Cache snapshot, String user, UUID run, UUID session, long now) {
        if (session != null && run != null && presence.hasSession(session, user)) {
            Cached personal = snapshot.windows().get("SESSION:" + session);
            if (personal != null && personal.window().scope().runId().equals(run)
                    && personal.window().scope().userId().equals(user) && personal.active(now)) return personal;
        }
        Cached personal = user == null ? null : snapshot.windows().get("USER:" + user);
        if (personal != null && personal.active(now)) return personal;
        Cached all = snapshot.windows().get("ALL"); return all != null && all.active(now) ? all : null;
    }

    List<org.ipro.telemetry.api.TraceService.TraceWindow> legacyActive() {
        long now = clock.monotonicNanos();
        return active.get().windows().values().stream().filter(c -> c.window().scope().type() != ScopeType.SESSION && c.active(now))
                .map(c -> new org.ipro.telemetry.api.TraceService.TraceWindow(c.window().scope().userId(), c.window().traceUntil())).toList();
    }
    long revision() { return active.get().revision(); }
    synchronized void apply(List<Window> rows, DbClock.Anchor anchor, long revision) {
        Cache previous = active.get(); if (previous.revision() != revision) return;
        var event = clock.eventTime();
        long now = clock.monotonicNanos(); Map<String, Cached> windows = new HashMap<>();
        for (Window row : rows) {
            Cached old = previous.windows().get(row.scope().key());
            boolean same = old != null && old.window().windowId().equals(row.windowId()) && old.window().traceUntil().equals(row.traceUntil());
            Cached received = new Cached(row, anchor, same ? old.applied() : event);
            // Same generation/deadline never gains time from a slow or older clock sample.
            if (old != null && old.window().windowId().equals(row.windowId()) && old.window().traceUntil().equals(row.traceUntil())
                    && !anchor.at(now).isAfter(old.anchor().at(now))) received = old;
            if (received.active(now)) windows.put(row.scope().key(), received);
        }
        if (active.compareAndSet(previous, new Cache(Map.copyOf(windows), revision))) refreshApplications(localRun, event);
    }
    private synchronized void change(String key, Cached window) {
        var event = window == null ? clock.eventTime() : window.applied();
        active.updateAndGet(previous -> {
            var windows = new HashMap<>(previous.windows());
            if (window == null) windows.remove(key); else windows.put(key, window);
            return new Cache(Map.copyOf(windows), previous.revision() + 1);
        });
        refreshApplications(localRun, event);
    }
    synchronized Map<UUID, AppliedTrace> applications(UUID run) {
        // Expiry may have occurred without an observable event; never replace it with publication time.
        refreshApplications(run, null);
        return Map.copyOf(applications);
    }
    private void refreshApplications(UUID run, DbClock.EventTime change) {
        var logins = presence.traceLogins(); var live = new java.util.HashSet<UUID>();
        Cache snapshot = active.get(); long now = clock.monotonicNanos();
        for (var login : logins) {
            live.add(login.sessionKey());
            Cached selected = effective(snapshot, login.user(), run, login.sessionKey(), now);
            UUID id = selected == null ? null : selected.window().windowId();
            Instant until = selected == null ? null : selected.window().traceUntil();
            AppliedTrace previous = applications.get(login.sessionKey());
            if (previous != null && Objects.equals(previous.windowId(), id) && Objects.equals(previous.until(), until)) continue;
            DbClock.EventTime event = change;
            if (previous == null) {
                // A window already in the cache applies to a new login at login, not at its first publication.
                event = selected == null ? null : selected.applied().nanos() >= login.login().nanos() ? selected.applied() : login.login();
            } else if (previous.until() != null && previous.selected() != null && !previous.selected().active(now)
                    && (selected == null || selected.applied() != change)) {
                event = null; // Unobserved expiry/fallback: identity is known, exact moment is not.
            }
            applications.put(login.sessionKey(), new AppliedTrace(id, until, event, selected));
        }
        applications.keySet().retainAll(live);
    }
    record AppliedTrace(UUID windowId, Instant until, DbClock.EventTime at, Cached selected) { }
    private record Applied(Window window, DbClock.Anchor anchor) { }
    private record Cache(Map<String, Cached> windows, long revision) { }
    private record Cached(Window window, DbClock.Anchor anchor, DbClock.EventTime applied) {
        boolean active(long now) { return window.traceUntil().isAfter(anchor.at(now)); }
    }
}
