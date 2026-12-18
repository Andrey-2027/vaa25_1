package org.ipro.telemetry.api;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Application API for administrator-only, bounded reads of the presence registry. */
public interface RegistryReader {
    /** One consistent database snapshot. Failures and overflow never return a partial snapshot. */
    Snapshot read(Request request);

    enum Mode { CURRENT, RETAINED }
    enum Availability { AVAILABLE, DISABLED }

    /** RETAINED selects last saved snapshots by their timestamps, not historical presence at a past instant.
     * The period is [from,to); CURRENT uses the installation's hide-after period for both JVM heartbeat
     * and session publication (legacy null publishedAt falls back to stateChangedAt only for selection).
     * CURRENT excludes ENDED sessions and STOPPED owners. */
    record Request(Mode mode, Instant from, Instant to) {
        public Request {
            Objects.requireNonNull(mode, "mode");
            if (mode == Mode.CURRENT && (from != null || to != null)
                    || mode == Mode.RETAINED && (from == null || to == null || !from.isBefore(to))) {
                throw new IllegalArgumentException("CURRENT has no period; RETAINED requires a nonempty bounded period");
            }
        }
        public static Request current() { return new Request(Mode.CURRENT, null, null); }
        public static Request retained(Instant from, Instant to) { return new Request(Mode.RETAINED, from, to); }
    }

    /** Lists own immutable values only. Every returned session has its owner in instances,
     * including owners outside the requested retained period. DISABLED performs no JDBC. */
    record Snapshot(Availability availability, Instant readAt, Request request,
                    List<Instance> instances, List<Session> sessions) {
        public Snapshot {
            Objects.requireNonNull(availability, "availability");
            Objects.requireNonNull(request, "request");
            instances = List.copyOf(instances);
            sessions = List.copyOf(sessions);
            if (availability == Availability.AVAILABLE) Objects.requireNonNull(readAt, "readAt");
            else if (readAt != null || !instances.isEmpty() || !sessions.isEmpty()) {
                throw new IllegalArgumentException("Disabled registry has no database snapshot");
            }
        }
        public long userCount() { return sessions.stream().map(Session::userId).distinct().count(); }
    }

    /** operationDetails is bounded registry JSON, never journal payload, SQL or a stack trace.
     * Nullable counters denote missing coverage. State/kind are saved protocol codes. */
    record Instance(UUID runId, String instanceId, String kind, String computer, long pid, Integer port,
                    String build, int protocolVersion, Set<String> capabilities, Instant registeredAt,
                    Instant heartbeatAt, String state, Instant endedAt, int queueDepth, long droppedEvents,
                    long writeErrors, Long clockAgeMs, long snapshotVersion, Integer runningCount,
                    String operationDetails) {
        public Instance { capabilities = Set.copyOf(capabilities); }
    }

    /** Null event times retain their meaning; operationDetails v2 carries observed.action/browser.
     * RETAINED uses stateChangedAt for ENDED, otherwise publishedAt with a legacy stateChangedAt fallback. */
    record Session(UUID sessionKey, UUID runId, String userId, Instant loginAt, Instant lastActionAt,
                   Instant lastBrowserAt, String activeForm, int runningCount, String operationDetails,
                   Integer slowCount15m, Integer errorCount15m, String state, Instant stateChangedAt,
                   String endReason, long snapshotVersion, Instant publishedAt,
                   UUID appliedTraceWindowId, Instant appliedTraceUntil, Instant traceAppliedAt) {
        public Session(UUID sessionKey, UUID runId, String userId, Instant loginAt, Instant lastActionAt,
                       Instant lastBrowserAt, String activeForm, int runningCount, String operationDetails,
                       Integer slowCount15m, Integer errorCount15m, String state, Instant stateChangedAt,
                       String endReason, long snapshotVersion, Instant publishedAt) {
            this(sessionKey, runId, userId, loginAt, lastActionAt, lastBrowserAt, activeForm, runningCount,
                    operationDetails, slowCount15m, errorCount15m, state, stateChangedAt, endReason, snapshotVersion,
                    publishedAt, null, null, null);
        }
    }

    /** No partial rows or approximate totals are exposed when the common row budget is exceeded. */
    final class LimitExceededException extends RuntimeException {
        private final int maximumRows;
        public LimitExceededException(int maximumRows) {
            super("Registry snapshot exceeds " + maximumRows + " rows; narrow the selected period");
            this.maximumRows = maximumRows;
        }
        public int maximumRows() { return maximumRows; }
    }
}
