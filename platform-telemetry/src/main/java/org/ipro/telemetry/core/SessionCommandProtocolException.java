package org.ipro.telemetry.core;

/** An invariant violation, never a database serialization failure or evidence of rollback. */
final class SessionCommandProtocolException extends IllegalStateException {
    SessionCommandProtocolException(String message) { super(message); }
}
