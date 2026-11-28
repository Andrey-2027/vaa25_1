package org.ipro.vaadin.telemetry;

import java.io.Serializable;
import java.time.Instant;

import org.ipro.telemetry.api.ErrorDetails;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.TelemetryEvent;
import org.ipro.telemetry.core.MdcKeys;
import org.ipro.telemetry.core.TelemetryBridge;
import org.slf4j.MDC;

import com.vaadin.flow.server.ErrorEvent;
import com.vaadin.flow.server.ErrorHandler;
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

    public TelemetryErrorHandler() {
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
        String sessionId = null;
        try {
            VaadinSession session = VaadinSession.getCurrent();
            if (session != null && session.getSession() != null) {
                sessionId = session.getSession().getId();
            }
        } catch (Exception ignored) {
            // сессия Vaadin может быть недоступна
        }
        String user = MDC.get(MdcKeys.USER);
        if (user == null) {
            user = "system";
        }
        try {
            var occurrence = ErrorOccurrences.identify(t, MDC.get(MdcKeys.TRACE_ID));
            ErrorDetails error = ErrorDetails.capture(t);
            sink.acceptDurable(new TelemetryEvent(
                    EventType.ERROR,
                    "ERROR",
                    Instant.now(),
                    null,
                    occurrence.traceId(),
                    user,
                    sessionId,
                    "ui:error",
                    null,
                    null,
                    null,
                    null,
                    false,
                    error.summary(),
                    error.standalonePayload(occurrence)));
        } catch (RuntimeException ignored) {
            // Пользовательский EventSink вправе бросить; наблюдение не должно прерывать
            // штатную обработку ошибки Vaadin — contract этого обработчика с D3.5.4.
        }
    }
}
