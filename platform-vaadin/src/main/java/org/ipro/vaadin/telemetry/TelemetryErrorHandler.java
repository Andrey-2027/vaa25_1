package org.ipro.vaadin.telemetry;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

import org.ipro.telemetry.api.AccessDenial;
import org.ipro.telemetry.api.ErrorDetails;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.FailureKind;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TelemetryEvent;
import org.ipro.telemetry.core.LocalPresenceRegistry;
import org.ipro.telemetry.core.MdcKeys;
import org.ipro.telemetry.core.SecurityEventLogger;
import org.ipro.telemetry.core.TelemetryBridge;
import org.slf4j.MDC;

import com.vaadin.flow.server.ErrorEvent;
import com.vaadin.flow.server.ErrorHandler;
import com.vaadin.flow.server.VaadinService;
import com.vaadin.flow.server.VaadinSession;

/**
 * Vaadin {@link ErrorHandler}: необработанные ошибки UI сессий пишутся в
 * журнал как EventType.ERROR («ui:error», payload — описание ошибки) через
 * durable-путь (ошибки — самые ценные события, теряться не должны).
 * <p>
 * Ссылка на EventSink не хранится в поле: класс сериализуется вместе с
 * {@link VaadinSession} (failover/кластер), поэтому sink берётся из
 * {@link TelemetryBridge} в момент вызова. Собственные исключения не
 * бросает — стандартная обработка Vaadin сохраняется.
 */
public final class TelemetryErrorHandler implements ErrorHandler, Serializable {

    private static final long serialVersionUID = 1L;
    private final transient LocalPresenceRegistry presence;

    public TelemetryErrorHandler() {
        this(null);
    }

    TelemetryErrorHandler(LocalPresenceRegistry presence) {
        this.presence = presence;
    }

    @Override
    public void error(ErrorEvent errorEvent) {
        // Sink читается ровно один раз в локальную переменную (D3.5.8-fix). Повторное чтение
        // ниже гонит гонку с lifecycle: владелец снимает sink между двумя чтениями — NPE.
        EventSink sink = TelemetryBridge.getSink();
        if (sink == null) {
            return;
        }
        Throwable t = errorEvent.getThrowable();
        if (t == null) {
            return;
        }
        UUID sessionKey = currentSessionKey();
        String user = MDC.get(MdcKeys.USER);
        if (user == null) {
            user = "system";
        }
        try (var sessionScope = SessionKeys.bind(sessionKey)) {
            FailureKind kind = FailureKind.classify(t);
            if (kind == FailureKind.CLIENT_ABORT) return;
            if (kind == FailureKind.ACCESS_DENIED) {
                new SecurityEventLogger(sink).recordDenial(AccessDenial.find(t), null, user, MDC.get(MdcKeys.TRACE_ID));
                return;
            }
            var occurrence = ErrorOccurrences.identify(t, MDC.get(MdcKeys.TRACE_ID));
            boolean unexpected = kind == FailureKind.UNEXPECTED;
            if (unexpected && presence != null) presence.unexpectedError(sessionKey, occurrence.occurrenceId());
            ErrorDetails error = ErrorDetails.capture(t);
            sink.acceptDurable(new TelemetryEvent(
                    unexpected ? EventType.ERROR : EventType.APP,
                    unexpected ? "ERROR" : "WARN",
                    Instant.now(),
                    null,
                    occurrence.traceId(),
                    user,
                    null,
                    unexpected ? "ui:error" : "ui:validation",
                    null,
                    null,
                    null,
                    null,
                    false,
                    error.summary(),
                    unexpected ? error.technicalPayload(occurrence, sessionKey)
                            : error.standalonePayload(occurrence, sessionKey),
                    sessionKey));
        } catch (RuntimeException ignored) {
            // Пользовательский EventSink вправе бросить; наблюдение не должно прерывать
            // штатную обработку ошибки Vaadin — contract этого обработчика с D3.5.4.
        }
    }

    /** Вне HTTP-запроса Flow может по-прежнему связывать вызов с живым VaadinSession. */
    public static UUID currentSessionKey() {
        UUID key = SessionKeys.current();
        if (key != null || VaadinService.getCurrentRequest() != null) {
            return key;
        }
        var vaadinSession = VaadinSession.getCurrent();
        var session = vaadinSession == null ? null : vaadinSession.getSession();
        try {
            return session == null ? null : SessionKeys.read(session::getAttribute);
        } catch (IllegalStateException invalidated) {
            return null;
        }
    }
}
