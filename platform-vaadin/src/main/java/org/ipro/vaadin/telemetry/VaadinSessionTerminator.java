package org.ipro.vaadin.telemetry;

import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.VaadinSessionState;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.SessionTerminator;
import org.ipro.telemetry.api.SessionTerminationService.Target;
import org.ipro.telemetry.core.HttpSessionTargets;
import org.ipro.telemetry.core.LocalPresenceRegistry;
import org.ipro.telemetry.core.TelemetryRunIdentity;

/** No queued UI.access per retry: try every required lock, or leave this same attempt pending. */
public final class VaadinSessionTerminator implements SessionTerminator {
    private final HttpSessionTargets targets;
    private final LocalPresenceRegistry presence;
    private final UUID owner;

    public VaadinSessionTerminator(HttpSessionTargets targets, LocalPresenceRegistry presence, TelemetryRunIdentity identity) {
        this.targets = targets; this.presence = presence; owner = UUID.fromString(identity.origin().runId());
    }
    @Override public Attempt begin(Target target) { return new CloseAttempt(target); }

    private final class CloseAttempt implements Attempt {
        private final Target target;
        private HttpSessionTargets.Binding binding;
        private List<VaadinSession> sessions;
        private boolean invalidated;
        private boolean complete;

        CloseAttempt(Target target) { this.target = target; }
        @Override public Result advance() {
            if (complete) return Result.CLOSED;
            if (!owner.equals(target.runId()) || !presence.isClosing(target)) return Result.STALE;
            if (binding == null) binding = targets.find(target);
            // Missing a captured servlet handle does not prove physical completion.
            if (binding == null) return Result.WAITING_LIFECYCLE;
            if (!presence.readyToClose(target)) return Result.WAITING_LIFECYCLE;
            if (!invalidated) {
                try {
                    if (!target.sessionKey().equals(SessionKeys.read(binding.session()::getAttribute))) return stale();
                    sessions = List.copyOf(VaadinSession.getAllSessions(binding.session()));
                } catch (IllegalStateException alreadyInvalidated) {
                    // Retain any captured Vaadin handles and observe their destruction below.
                    invalidated = true;
                    if (sessions == null) return Result.WAITING_LIFECYCLE;
                }
            }
            var locked = new ArrayList<VaadinSession>();
            var locks = new ArrayList<Lock>();
            boolean drain = false;
            try {
                for (var session : sessions) {
                    Lock lock = session.getLockInstance();
                    if (!locks.contains(lock)) {
                        if (!lock.tryLock()) return Result.WAITING_LOCK;
                        locks.add(lock); locked.add(session);
                    }
                }
                if (!invalidated) {
                    // Finish work already admitted to Vaadin's access queue while HTTP context is still valid.
                    drain = true;
                    for (var session : sessions) session.getService().runPendingAccessTasks(session);
                    // Final generation/revocation/drain checks after acquiring every Vaadin lock.
                    if (!presence.readyToClose(target)) return Result.WAITING_LIFECYCLE;
                    if (!target.sessionKey().equals(SessionKeys.read(binding.session()::getAttribute))) return stale();
                    drain = true;
                    binding.beginClosing();
                    try { binding.session().invalidate(); invalidated = true; }
                    catch (RuntimeException error) {
                        try { binding.session().getCreationTime(); }
                        catch (IllegalStateException closed) { invalidated = true; }
                        throw error;
                    }
                }
                // Invalidation schedules the framework's destroy event. Drain it under the acquired locks.
                // This worker never creates a second destroy callback on subsequent polls.
                drain = true;
                for (var session : sessions) session.getService().runPendingAccessTasks(session);
                if (sessions.stream().anyMatch(session -> session.getState() != VaadinSessionState.CLOSED)) return Result.WAITING_LIFECYCLE;
                targets.completed(target, binding); complete = true;
                return Result.CLOSED;
            } finally {
                RuntimeException unlockError = null;
                for (int i = locked.size() - 1; i >= 0; i--) {
                    try {
                        if (drain) locked.get(i).unlock();
                        else locks.get(i).unlock(); // A busy sibling must not run arbitrary access tasks here.
                    } catch (RuntimeException error) { if (unlockError == null) unlockError = error; else unlockError.addSuppressed(error); }
                }
                if (unlockError != null) throw unlockError;
            }
        }
        private Result stale() { targets.completed(target, binding); return Result.STALE; }
    }
}
