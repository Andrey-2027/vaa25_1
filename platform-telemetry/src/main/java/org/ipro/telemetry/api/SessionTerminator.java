package org.ipro.telemetry.api;

/** Local physical closure. Called only on a dedicated worker, never on a publisher/request thread. */
public interface SessionTerminator {
    /** Capture one attempt for the exact login. Must not wait for a UI/session lock. */
    Attempt begin(SessionTerminationService.Target target);

    interface Attempt {
        /** Try to advance without waiting for a busy UI lock. Retry this same descriptor while pending. */
        Result advance();
    }

    enum Result { WAITING_LOCK, WAITING_LIFECYCLE, CLOSED, STALE }
}
