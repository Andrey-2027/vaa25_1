package org.ipro.telemetry.model;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Schema mapping for Hibernate-managed databases. Lease transitions use JDBC. */
@Entity
@Table(name = "diag_job_lease")
class DiagnosticJobLeaseEntity {
    @Id
    @Column(name = "job_name", length = 64)
    private String jobName;

    @Column(name = "owner_run_id", length = 64)
    private String ownerRunId;

    @Column(nullable = false)
    private long epoch;

    @Column(name = "lease_until")
    private Instant leaseUntil;

    @Column(name = "next_run_at")
    private Instant nextRunAt;

    @Column(name = "last_success_at")
    private Instant lastSuccessAt;

    @Column(name = "last_deleted", nullable = false)
    private int lastDeleted;

    @Column(name = "last_error", length = 128)
    private String lastError;
}
