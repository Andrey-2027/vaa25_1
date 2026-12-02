package org.ipro.telemetry.core;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** Runs after the web server's shutdown phases and before Spring destroys the telemetry beans. */
public final class TelemetryShutdownLifecycle implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(TelemetryShutdownLifecycle.class);
    private final OperationContext operations;
    private final Duration timeout;
    private volatile boolean running;

    public TelemetryShutdownLifecycle(OperationContext operations, Duration timeout) {
        if (timeout.isNegative()) throw new IllegalArgumentException("Shutdown timeout must be non-negative");
        this.operations = operations;
        this.timeout = timeout;
    }

    @Override public int getPhase() { return 0; }

    @Override public boolean isRunning() { return running; }

    @Override
    public synchronized void start() {
        operations.startAccepting();
        running = true;
    }

    @Override
    public synchronized void stop() {
        if (!running) return;
        try {
            int pending = operations.stopAcceptingAndWait(timeout);
            if (pending != 0) log.warn("Telemetry shutdown timed out after {} with {} active operations", timeout, pending);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Telemetry shutdown wait interrupted");
        } finally {
            running = false;
        }
    }
}
