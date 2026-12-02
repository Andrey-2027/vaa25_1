package org.ipro.telemetry.model;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.CheckConstraint;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/** Schema mapping for Hibernate-managed databases. Snapshot transitions use JDBC. */
@Entity
@Table(name = "diag_session",
        indexes = {
            @Index(name = "idx_diag_session_run_id", columnList = "run_id"),
            @Index(name = "idx_diag_session_user_id", columnList = "user_id")
        },
        check = {
            @CheckConstraint(name = "ck_diag_session_state",
                    constraint = "state IN ('ACTIVE', 'REVOKED', 'CLOSING', 'ENDED')"),
            @CheckConstraint(name = "ck_diag_session_version",
                    constraint = "snapshot_version > 0")
        })
class DiagnosticSessionEntity {
    @Id
    @Column(name = "session_key")
    private UUID sessionKey;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "run_id", nullable = false, foreignKey = @ForeignKey(name = "fk_diag_session_run"))
    private DiagnosticInstanceEntity instance;

    @Column(name = "user_id", nullable = false, length = 64)
    private String userId;

    @Column(name = "login_at", nullable = false)
    private Instant loginAt;

    @Column(name = "last_action_at")
    private Instant lastActionAt;

    @Column(name = "last_browser_at")
    private Instant lastBrowserAt;

    @Column(name = "active_form")
    private String activeForm;

    @Column(name = "running_count", nullable = false)
    private int runningCount;

    @Column(name = "operation_details", length = 4096)
    private String operationDetails;

    @Column(name = "slow_count_15m")
    private Integer slowCount15m;

    @Column(name = "error_count_15m")
    private Integer errorCount15m;

    @Column(name = "state", nullable = false, length = 7)
    private String state;

    @Column(name = "state_changed_at", nullable = false)
    private Instant stateChangedAt;

    @Column(name = "end_reason", length = 128)
    private String endReason;

    @Column(name = "snapshot_version", nullable = false)
    private long snapshotVersion;

    @Column(name = "published_at")
    private Instant publishedAt;
}
