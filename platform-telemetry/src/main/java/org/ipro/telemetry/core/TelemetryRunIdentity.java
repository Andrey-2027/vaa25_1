package org.ipro.telemetry.core;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;
import org.ipro.telemetry.api.OperationDetails.Origin;

/** Process identity and the address of the application web server once it has started. */
public final class TelemetryRunIdentity {

    public enum Kind { DEV, PROD }

    private static final String COMPUTER = computerName();
    private static final long PID = ProcessHandle.current().pid();

    private final String configuredInstanceId;
    private final Kind kind;
    private volatile Endpoint endpoint;

    public TelemetryRunIdentity(String instanceId, Kind kind, String build) {
        this.configuredInstanceId = instanceId == null || instanceId.isBlank() ? null : instanceId;
        this.kind = Objects.requireNonNull(kind, "kind");
        this.endpoint = endpoint(null, build);
    }

    public Origin origin() {
        return endpoint.origin();
    }

    public Kind kind() {
        return kind;
    }

    public String computer() {
        return COMPUTER;
    }

    public long pid() {
        return PID;
    }

    public Integer port() {
        return endpoint.port();
    }

    Endpoint endpoint() {
        return endpoint;
    }

    public void webServerStarted(int port) {
        if (port > 0) {
            endpoint = endpoint(port, endpoint.origin().build());
        }
    }

    private Endpoint endpoint(Integer port, String build) {
        String label = configuredInstanceId;
        if (label == null) {
            label = port == null ? COMPUTER : COMPUTER + ":" + port;
        }
        return new Endpoint(port, new Origin(label, Operation.defaultOrigin().runId(), build));
    }

    private static String computerName() {
        for (String key : new String[]{"COMPUTERNAME", "HOSTNAME"}) {
            String value = System.getenv(key);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown-host";
        }
    }

    record Endpoint(Integer port, Origin origin) { }
}
