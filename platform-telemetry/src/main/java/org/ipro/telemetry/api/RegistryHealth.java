package org.ipro.telemetry.api;

import java.time.Duration;
import java.time.Instant;

/** Local observation of the registry publisher. Reading it does not access the database. */
public record RegistryHealth(State state, Instant lastPublishedAt, Duration age, String error) {
    public enum State { DISABLED, STARTING, ONLINE, STALE, UNAVAILABLE }
}
