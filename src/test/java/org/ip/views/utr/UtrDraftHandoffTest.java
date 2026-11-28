package org.ip.views.utr;

import com.vaadin.flow.server.VaadinSession;
import org.ipro.query.model.QueryDefinition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UtrDraftHandoffTest {
    @AfterEach void clear() { VaadinSession.setCurrent(null); }
    private static VaadinSession session() {
        var session = mock(VaadinSession.class);
        Map<String, Object> attributes = new HashMap<>();
        when(session.getAttribute(anyString())).thenAnswer(call -> attributes.get(call.getArgument(0)));
        doAnswer(call -> { attributes.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(session).setAttribute(anyString(), any());
        return session;
    }
    @Test void handoffIsBoundedOneUseAndIsolatedBetweenSessions() {
        var query = new QueryDefinition("select secret from Item", null, null, null, List.of());
        var first = session(); var second = session(); VaadinSession.setCurrent(first);
        String expired = UtrDraftHandoff.put(query);
        for (int i = 0; i < 8; i++) UtrDraftHandoff.put(query);
        assertThat(UtrDraftHandoff.take(expired)).isNull();
        String token = UtrDraftHandoff.put(query);
        assertThat(token).doesNotContain("secret");
        VaadinSession.setCurrent(second);
        assertThat(UtrDraftHandoff.take(token)).isNull();
        VaadinSession.setCurrent(first);
        assertThat(UtrDraftHandoff.take(token)).isEqualTo(query);
        assertThat(UtrDraftHandoff.take(token)).isNull();
    }
}
