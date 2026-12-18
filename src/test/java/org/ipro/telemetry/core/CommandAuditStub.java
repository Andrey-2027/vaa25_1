package org.ipro.telemetry.core;

import org.ipro.telemetry.api.AggregateStats;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.TelemetryEvent;

/** Confirmed sink seam for protocol-only fixtures without operation_log. Audit persistence has separate real-DB tests. */
final class CommandAuditStub implements EventSink {
    static final EventSink INSTANCE = new CommandAuditStub();
    @Override public boolean acceptDurableConfirmed(TelemetryEvent event) { return true; }
    @Override public void accept(TelemetryEvent event) { throw new AssertionError("SECURITY must use the confirmed path"); }
    @Override public void acceptDurable(TelemetryEvent event) { throw new AssertionError("SECURITY must use the confirmed path"); }
    @Override public void acceptStats(AggregateStats stats) { }
    @Override public void flush() { }
}
