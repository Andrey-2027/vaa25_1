package org.ipro.telemetry.model;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.CheckConstraint;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Schema mapping for Hibernate-managed databases. Snapshot transitions use JDBC. */
@Entity
@Table(name = "diag_instance",
        check = {
            @CheckConstraint(name = "ck_diag_instance_kind",
                    constraint = "kind IN ('DEV', 'PROD')"),
            @CheckConstraint(name = "ck_diag_instance_state",
                    constraint = "(state = 'UP' AND ended_at IS NULL) OR (state = 'STOPPED' AND ended_at IS NOT NULL)"),
            @CheckConstraint(name = "ck_diag_instance_version",
                    constraint = "snapshot_version > 0")
        })
class DiagnosticInstanceEntity {
    @Id
    @Column(name = "run_id")
    private UUID runId;

    @Column(name = "instance_id", nullable = false)
    private String instanceId;

    @Column(name = "kind", nullable = false, length = 4)
    private String kind;

    @Column(name = "computer", nullable = false)
    private String computer;

    @Column(name = "pid", nullable = false)
    private long pid;

    @Column(name = "port")
    private Integer port;

    @Column(name = "build")
    private String build;

    @Column(name = "protocol_version", nullable = false)
    private int protocolVersion;

    @Column(name = "capabilities", nullable = false, length = 512)
    private String capabilities;

    @Column(name = "registered_at", nullable = false)
    private Instant registeredAt;

    @Column(name = "heartbeat_at", nullable = false)
    private Instant heartbeatAt;

    @Column(name = "state", nullable = false, length = 7)
    private String state;

    @Column(name = "ended_at")
    private Instant endedAt;

    @Column(name = "queue_depth", nullable = false)
    private int queueDepth;

    @Column(name = "dropped_events", nullable = false)
    private long droppedEvents;

    @Column(name = "write_errors", nullable = false)
    private long writeErrors;

    @Column(name = "clock_age_ms")
    private Long clockAgeMs;

    @Column(name = "snapshot_version", nullable = false)
    private long snapshotVersion;

    @Column(name = "running_count")
    private Integer runningCount;

    @Column(name = "operation_details", length = 4096)
    private String operationDetails;
}
