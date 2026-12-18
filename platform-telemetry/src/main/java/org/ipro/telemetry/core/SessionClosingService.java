package org.ipro.telemetry.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.ipro.telemetry.api.SessionTerminator;
import org.ipro.telemetry.api.SessionTerminationService.Target;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;

/** Bounded, serial physical close attempts. No JDBC, administrator context or pending UI callbacks. */
public final class SessionClosingService implements SmartLifecycle, DisposableBean {
    private final LocalPresenceRegistry presence;
    private final SessionTerminator terminator;
    private final UUID owner;
    private final int batchSize, maximumAttempts;
    private final long intervalMillis;
    private final Duration warning;
    private final Map<Target, SessionTerminator.Attempt> attempts = new LinkedHashMap<>();
    private final java.util.concurrent.ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "telemetry-session-close"); thread.setDaemon(true); return thread;
    });
    private volatile boolean running;
    private ScheduledFuture<?> scheduled;
    private UUID discoveredAfter, advancedAfter;
    private final java.util.concurrent.atomic.AtomicBoolean cycling = new java.util.concurrent.atomic.AtomicBoolean();

    public SessionClosingService(LocalPresenceRegistry presence, SessionTerminator terminator, TelemetryRunIdentity identity,
                                 Duration interval, Duration warning, int batchSize, int maximumAttempts) {
        this.presence = java.util.Objects.requireNonNull(presence);
        this.terminator = java.util.Objects.requireNonNull(terminator);
        owner = UUID.fromString(identity.origin().runId()); intervalMillis = interval.toMillis();
        if (intervalMillis < 1 || warning.isNegative() || warning.isZero() || batchSize < 1 || batchSize > 256
                || maximumAttempts < batchSize || maximumAttempts > 4096) throw new IllegalArgumentException("Invalid close bounds");
        this.warning = warning; this.batchSize = batchSize; this.maximumAttempts = maximumAttempts;
        presence.closeWarning(warning);
    }
    @Override public synchronized void start() {
        if (running) return;
        running = true;
        scheduled = worker.scheduleWithFixedDelay(() -> {
            if (!running) return;
            try { executeCycle(() -> running); }
            catch (RuntimeException error) { LoggerFactory.getLogger("ipro.telemetry.commands").warn("Session closing cycle failed ({})", error.getClass().getSimpleName()); }
        }, 0, intervalMillis, TimeUnit.MILLISECONDS);
    }
    @Override public synchronized void stop() { running = false; if (scheduled != null) { scheduled.cancel(false); scheduled = null; } }
    @Override public boolean isRunning() { return running; }
    @Override public void destroy() { stop(); worker.shutdown(); } // Never interrupt a lifecycle callback/save.

    void executeCycle() { executeCycle(() -> true); }
    private void executeCycle(java.util.function.BooleanSupplier accepting) {
        if (!cycling.compareAndSet(false, true)) return;
        try { advance(accepting); } finally { cycling.set(false); }
    }
    private void advance(java.util.function.BooleanSupplier accepting) {
        var targets = presence.closingTargets(owner, discoveredAfter, batchSize);
        for (var target : targets) {
            if (!accepting.getAsBoolean()) return;
            discoveredAfter = target.sessionKey();
            if (!attempts.containsKey(target) && attempts.size() < maximumAttempts) {
                try { attempts.put(target, terminator.begin(target)); }
                catch (RuntimeException error) { presence.closeProgress(target, "ERROR", warning, error.getClass().getSimpleName()); }
            }
        }
        var ordered = new ArrayList<>(attempts.keySet());
        ordered.sort(java.util.Comparator.comparing(Target::sessionKey));
        int start = 0;
        if (advancedAfter != null) {
            while (start < ordered.size() && ordered.get(start).sessionKey().compareTo(advancedAfter) <= 0) start++;
            if (start == ordered.size()) start = 0;
        }
        for (int i = start; i < Math.min(ordered.size(), start + batchSize); i++) {
            if (!accepting.getAsBoolean()) return;
            var target = ordered.get(i); advancedAfter = target.sessionKey();
            if (!presence.isClosing(target)) { attempts.remove(target); continue; }
            if (!presence.readyToClose(target)) { presence.closeProgress(target, "WAITING_REQUESTS", warning, null); continue; }
            try {
                var result = attempts.get(target).advance();
                if (result == SessionTerminator.Result.CLOSED || result == SessionTerminator.Result.STALE) {
                    presence.closed(target); attempts.remove(target);
                } else presence.closeProgress(target, result.name(), warning, null);
            } catch (RuntimeException error) {
                // Keep the same descriptor: invalidate may have succeeded before a destroy listener failed.
                presence.closeProgress(target, "ERROR", warning, error.getClass().getSimpleName());
            }
        }
    }
    int pendingAttempts() { return attempts.size(); }
}
