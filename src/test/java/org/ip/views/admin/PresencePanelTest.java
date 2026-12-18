package org.ip.views.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.grid.GridSortOrder;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.data.provider.SortDirection;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.ipro.filtergrid.TextFilter;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalSearchService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

class PresencePanelTest {
    private static final Instant NOW = Instant.parse("2026-12-12T08:30:00Z");
    private final RegistryReader reader = mock(RegistryReader.class);

    @BeforeEach void setup() { UI.setCurrent(new UI()); authenticate(true); }
    @AfterEach void cleanup() { UI.setCurrent(null); com.vaadin.flow.server.VaadinSession.setCurrent(null); SecurityContextHolder.clearContext(); }

    @Test void loadsOnceAndKeepsSessionsAndEmptyJvmSeparateWithAccurateCounts() {
        var first = instance("desktop", "pc-a"); var empty = instance("worker", "pc-b");
        var a = session(first.runId(), "alice", 0, NOW);
        var b = session(first.runId(), "alice", 0, NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(first, empty), List.of(a, b)));
        var panel = new PresencePanel(reader);
        verifyNoInteractions(reader);
        panel.onShow();
        assertThat(rows(panel)).extracting(row -> row.value().sessionKey()).containsExactly(a.sessionKey(), b.sessionKey());
        assertThat(jvms(panel)).extracting(row -> row.value().runId()).containsExactly(first.runId(), empty.runId());
        assertThat(panel.totalText()).isEqualTo("Пользователи: 1 · сеансы: 2 · экземпляры JVM: 2");
        assertThat(panel.countText()).contains("сеансов: 2 из 2", "пользователей: 1");
        panel.listTabs().setSelectedIndex(1); panel.onShow();
        assertThat(panel.sessionGrid().isVisible()).isFalse(); assertThat(panel.instanceGrid().isVisible()).isTrue();
        assertThat(panel.countText()).contains("JVM: 2 из 2");
        panel.listTabs().setSelectedIndex(0);
        verify(reader, times(1)).read(RegistryReader.Request.current());
        assertThat(walk(panel).filter(Button.class::isInstance).map(Button.class::cast).map(Button::getText))
                .noneMatch(text -> text.contains("TRACE") || text.contains("Завершить") || text.contains("Закрыть вход"));
    }

    @Test void filtersTheWholeThousandRowSnapshotAndCombinesColumnsWithoutChangingJvmList() {
        var owner = instance("desktop", "pc-a"); var empty = instance("worker", "pc-b");
        var source = IntStream.range(0, 1000).mapToObj(index -> session(owner.runId(), "user-" + index, index, NOW)).toList();
        when(reader.read(any())).thenReturn(snapshot(List.of(owner, empty), source));
        var panel = new PresencePanel(reader); panel.onShow();
        panel.sessionFilter("userId").getModeSelect().setValue(TextFilter.FilterMode.EQUALS);
        panel.sessionFilter("userId").getTextField().setValue("user-999");
        assertThat(rows(panel)).singleElement().satisfies(row -> assertThat(row.value().userId()).isEqualTo("user-999"));
        assertThat(panel.countText()).contains("сеансов: 1 из 1000");
        panel.sessionFilter("computer").getTextField().setValue("absent");
        assertThat(rows(panel)).isEmpty(); assertThat(panel.countText()).contains("сеансов: 0 из 1000");
        assertThat(panel.sessionGrid().getGrid().getHeaderRows()).hasSizeGreaterThanOrEqualTo(2);
        panel.listTabs().setSelectedIndex(1);
        assertThat(jvms(panel)).hasSize(2);
        panel.instanceFilter("computer").getTextField().setValue("pc-b");
        assertThat(jvms(panel)).singleElement().satisfies(row -> assertThat(row.value().runId()).isEqualTo(empty.runId()));
        panel.listTabs().setSelectedIndex(0);
        assertThat(rows(panel)).isEmpty();
        assertThat(panel.sessionFilter("userId").getTextField().getValue()).isEqualTo("user-999");
        verify(reader, times(1)).read(any());
    }

    @Test void sortsNumbersAndInstantsByValuesRatherThanDisplayedTextAndFiltersMoscowDates() {
        var owner = instance("desktop", "pc-a");
        var early = session(owner.runId(), "before", 10, Instant.parse("2026-12-31T10:00:00Z"));
        var late = session(owner.runId(), "after", 2, Instant.parse("2027-01-01T10:00:00Z"));
        var unknown = session(owner.runId(), "unknown", 1, null);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(late, early, unknown)));
        var panel = new PresencePanel(reader); panel.onShow();
        assertThat(sorted(panel, "runningCount", SortDirection.ASCENDING)).extracting(row -> row.value().runningCount())
                .containsExactly(1, 2, 10);
        assertThat(sorted(panel, "loginAt", SortDirection.ASCENDING)).extracting(row -> row.value().userId())
                .containsExactly("before", "after", "unknown");
        assertThat(sorted(panel, "runningCount", SortDirection.DESCENDING)).extracting(row -> row.value().runningCount())
                .containsExactly(10, 2, 1);
        panel.sessionFilter("loginAt").getTextField().setValue("31.12.2026 13:00");
        assertThat(rows(panel)).singleElement().satisfies(row -> assertThat(row.value().userId()).isEqualTo("before"));
        panel.sessionFilter("loginAt").getTextField().setValue("—");
        assertThat(rows(panel)).singleElement().satisfies(row -> assertThat(row.value().loginAt()).isNull());
        verify(reader, times(1)).read(any());
    }

    @Test void refreshReplacesBothListsAndRetainsTheirIndependentFiltersAndSortOrders() {
        var owner = instance("desktop", "pc-a");
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(session(owner.runId(), "alice", 2, NOW))),
                snapshot(List.of(owner), List.of(session(owner.runId(), "alice", 10, NOW), session(owner.runId(), "bob", 1, NOW))));
        var panel = new PresencePanel(reader); panel.onShow();
        panel.sessionFilter("userId").getTextField().setValue("alice");
        panel.sessionGrid().getGrid().sort(List.of(new GridSortOrder<>(panel.sessionGrid().getGrid().getColumnByKey("runningCount"), SortDirection.DESCENDING)));
        panel.listTabs().setSelectedIndex(1); panel.instanceFilter("computer").getTextField().setValue("pc-a");
        panel.refresh();
        assertThat(panel.listTabs().getSelectedIndex()).isEqualTo(1);
        assertThat(panel.instanceFilter("computer").getTextField().getValue()).isEqualTo("pc-a");
        panel.listTabs().setSelectedIndex(0);
        assertThat(rows(panel)).singleElement().satisfies(row -> assertThat(row.value().runningCount()).isEqualTo(10));
        assertThat(panel.countText()).contains("сеансов: 1 из 2");
        assertThat(panel.sessionGrid().getGrid().getSortOrder()).singleElement().satisfies(order -> {
            assertThat(order.getSorted().getKey()).isEqualTo("runningCount");
            assertThat(order.getDirection()).isEqualTo(SortDirection.DESCENDING);
        });
        verify(reader, times(2)).read(any());
    }

    @Test void disabledUnavailableEmptyAndFailedRefreshAreDistinguishedWithoutFalseEmptySuccess() {
        var owner = instance("desktop", "pc-a");
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(session(owner.runId(), "alice", 0, NOW))))
                .thenThrow(new IllegalStateException("private SQL connection string"))
                .thenThrow(new RegistryReader.LimitExceededException(5000))
                .thenReturn(snapshot(List.of(), List.of()))
                .thenReturn(new RegistryReader.Snapshot(RegistryReader.Availability.DISABLED, null,
                        RegistryReader.Request.current(), List.of(), List.of()));
        var panel = new PresencePanel(reader); panel.onShow(); panel.refresh();
        assertThat(rows(panel)).hasSize(1); assertThat(panel.noticeText()).contains("предыдущий снимок").doesNotContain("private SQL");
        panel.refresh(); assertThat(rows(panel)).hasSize(1); assertThat(panel.noticeText()).contains("5000", "предыдущий снимок");
        panel.refresh(); assertThat(rows(panel)).isEmpty(); assertThat(panel.noticeText()).contains("Нет незавершённых записей");
        panel.refresh(); assertThat(panel.noticeText()).isEqualTo("Реестр отключён."); assertThat(panel.totalText()).isEmpty();
        var missing = new PresencePanel(null); missing.onShow(); assertThat(missing.noticeText()).contains("телеметрии отключена");
    }

    @Test void nonAdminAndRevokedAccessCannotReadAndClearPreviouslyLoadedData() {
        var owner = instance("desktop", "pc-a");
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(session(owner.runId(), "alice", 0, NOW))))
                .thenThrow(new AccessDeniedException("revoked"));
        var panel = new PresencePanel(reader);
        authenticate(false); panel.onShow(); panel.refresh(); verifyNoInteractions(reader);
        authenticate(true); panel.refresh(); assertThat(rows(panel)).hasSize(1);
        panel.refresh(); assertThat(rows(panel)).isEmpty(); assertThat(panel.noticeText()).contains("администратору");
        authenticate(false); panel.listTabs().setSelectedIndex(1); verify(reader, times(2)).read(any());
        assertThat(jvms(panel)).isEmpty();
    }

    @Test void diagnosticsIncludesPresenceAfterJournalAndDoesNotReadRegistryUntilThatTabOpens() {
        var journal = mock(JournalQueryService.class); var search = mock(JournalSearchService.class);
        var operations = mock(OperationJournal.class); var history = mock(FieldHistory.class);
        when(operations.search(any(), any())).thenAnswer(call -> org.springframework.data.domain.Page.empty(call.getArgument(1)));
        when(reader.read(any())).thenReturn(snapshot(List.of(), List.of()));
        var view = new DiagnosticsView(journal, search, history, java.util.Optional.empty(), operations);
        view.configureRegistryReader(java.util.Optional.of(reader));
        ReflectionTestUtils.invokeMethod(view, "buildUi");
        var tabs = (Tabs) view.getChildren().filter(Tabs.class::isInstance).findFirst().orElseThrow();
        assertThat(tabs.getChildren().map(tab -> tab.getElement().getTextRecursively()).toList())
                .startsWith("Журнал", "Сейчас в системе", "Ошибки");
        verifyNoInteractions(reader);
        tabs.setSelectedIndex(1); verify(reader).read(RegistryReader.Request.current());
        assertThat(view.getChildren().filter(DiagnosticsHeader.class::isInstance).findFirst().orElseThrow().isVisible()).isFalse();
        tabs.setSelectedIndex(0); tabs.setSelectedIndex(1); verifyNoMoreInteractions(reader);
    }

    @Test void selectionUsesStableKeysAndNewValuesForBothListsAfterRefresh() {
        var owner = instance("desktop", "pc-a"); var empty = instance("worker", "pc-b");
        var first = session(owner.runId(), "alice", 1, NOW); var second = session(owner.runId(), "alice", 2, NOW);
        var updated = updated(second, 12);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner, empty), List.of(first, second)),
                snapshot(List.of(owner, empty), List.of(updated, first)));
        var panel = new PresencePanel(reader); panel.onShow();
        var selected = rows(panel).get(1); panel.sessionGrid().getGrid().select(selected);
        assertThat(panel.sessionTarget()).isSameAs(second);
        assertThat(panel.sessionGrid().getGrid().getDataProvider().getId(selected)).isEqualTo(second.sessionKey());
        panel.listTabs().setSelectedIndex(1); panel.instanceGrid().getGrid().select(jvms(panel).get(1));
        assertThat(panel.instanceTarget()).isSameAs(empty);
        assertThat(panel.instanceGrid().getGrid().getDataProvider().getId(jvms(panel).get(1))).isEqualTo(empty.runId());
        panel.refresh();
        assertThat(panel.instanceTarget()).isSameAs(empty);
        panel.listTabs().setSelectedIndex(0);
        assertThat(panel.sessionTarget()).isSameAs(updated);
        assertThat(panel.sessionGrid().getGrid().getSelectedItems()).singleElement().satisfies(row -> assertThat(row.value()).isSameAs(updated));
        assertThat(panel.copyKeyButton().isEnabled()).isTrue();
        verify(reader, times(2)).read(any());
    }

    @Test void hiddenSelectionIsInertAndReturnsWhenItsFilterIsClearedWithoutSql() {
        var owner = instance("desktop", "pc-a"); var value = session(owner.runId(), "alice", 1, NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(value)));
        var panel = new PresencePanel(reader); panel.onShow(); panel.sessionGrid().getGrid().select(rows(panel).getFirst());
        panel.split().setSplitterPosition(47); panel.expandButton().click();
        assertThat(panel.split().getPrimaryComponent().isVisible()).isFalse();
        panel.sessionFilter("userId").getTextField().setValue("bob");
        assertThat(panel.sessionTarget()).isNull(); assertThat(panel.copyKeyButton().isEnabled()).isFalse();
        assertThat(panel.expandButton().isEnabled()).isFalse(); assertThat(panel.selectionText()).contains("скрыта фильтром");
        assertThat(panel.split().getPrimaryComponent().isVisible()).isTrue(); assertThat(panel.split().getSplitterPosition()).isEqualTo(47);
        panel.refresh(); assertThat(panel.sessionTarget()).isNull();
        panel.sessionFilter("userId").getTextField().clear();
        assertThat(panel.sessionTarget()).isSameAs(value); assertThat(panel.copyKeyButton().isEnabled()).isTrue();
        panel.sessionGrid().getGrid().deselectAll(); panel.sessionFilter("computer").getTextField().setValue("pc");
        assertThat(panel.sessionTarget()).isNull();
        verify(reader, times(2)).read(any());
    }

    @Test void missingSessionIsNotReplacedByAnotherLoginOrResurrectedByLateOldGridEvents() {
        var owner = instance("desktop", "pc-a"); var closed = session(owner.runId(), "alice", 1, NOW);
        var newLogin = session(owner.runId(), "alice", 0, NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(closed)),
                snapshot(List.of(owner), List.of(newLogin)), snapshot(List.of(owner), List.of(closed, newLogin)));
        var panel = new PresencePanel(reader); panel.onShow(); var oldGrid = panel.sessionGrid().getGrid(); var oldRow = rows(panel).getFirst();
        oldGrid.select(oldRow); panel.expandButton().click(); panel.refresh();
        assertThat(panel.sessionTarget()).isNull(); assertThat(panel.selectionText()).contains("Выбор сброшен").doesNotContain(closed.sessionKey().toString());
        assertThat(panel.copyKeyButton().isEnabled()).isFalse(); assertThat(panel.split().getPrimaryComponent().isVisible()).isTrue();
        oldGrid.deselectAll(); oldGrid.select(oldRow);
        assertThat(panel.sessionTarget()).isNull();
        try (var clipboard = mockStatic(TelemetryUi.class)) {
            ReflectionTestUtils.invokeMethod(panel, "copySelectedKey"); clipboard.verifyNoInteractions();
        }
        panel.refresh(); assertThat(panel.sessionTarget()).isNull();
        panel.sessionGrid().getGrid().select(rows(panel).get(1)); assertThat(panel.sessionTarget()).isSameAs(newLogin);
    }

    @Test void missingJvmClearsItsSelectionWithoutClearingTheOtherListsChoice() {
        var owner = instance("desktop", "pc-a"); var stopped = instance("worker", "pc-b"); var value = session(owner.runId(), "alice", 1, NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner, stopped), List.of(value)), snapshot(List.of(owner), List.of(value)));
        var panel = new PresencePanel(reader); panel.onShow(); panel.sessionGrid().getGrid().select(rows(panel).getFirst());
        panel.listTabs().setSelectedIndex(1); panel.instanceGrid().getGrid().select(jvms(panel).get(1));
        var oldGrid = panel.instanceGrid().getGrid(); var oldRow = jvms(panel).get(1);
        panel.refresh(); assertThat(panel.instanceTarget()).isNull(); assertThat(panel.copyKeyButton().isEnabled()).isFalse();
        oldGrid.deselectAll(); oldGrid.select(oldRow); assertThat(panel.instanceTarget()).isNull();
        panel.listTabs().setSelectedIndex(0); assertThat(panel.sessionTarget()).isSameAs(value);
    }

    @Test void eachListKeepsItsDividerExpansionFiltersAndSelectionAcrossRefreshAndReturn() {
        var owner = instance("desktop", "pc-a"); var value = session(owner.runId(), "alice", 1, NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(value)));
        var panel = new PresencePanel(reader); panel.onShow(); panel.sessionGrid().getGrid().select(rows(panel).getFirst());
        panel.sessionFilter("userId").getTextField().setValue("alice"); panel.split().setSplitterPosition(43);
        panel.listTabs().setSelectedIndex(1); panel.instanceGrid().getGrid().select(jvms(panel).getFirst());
        panel.instanceFilter("computer").getTextField().setValue("pc-a"); panel.split().setSplitterPosition(71);
        panel.expandButton().click(); panel.refresh();
        assertThat(panel.split().getPrimaryComponent().isVisible()).isFalse();
        panel.expandButton().click(); assertThat(panel.split().getSplitterPosition()).isEqualTo(71);
        panel.listTabs().setSelectedIndex(0); assertThat(panel.split().getSplitterPosition()).isEqualTo(43);
        assertThat(panel.sessionTarget()).isSameAs(value); assertThat(panel.sessionFilter("userId").getTextField().getValue()).isEqualTo("alice");
        panel.expandButton().click(); panel.onShow(); panel.expandButton().click();
        assertThat(panel.split().getSplitterPosition()).isEqualTo(43);
        panel.listTabs().setSelectedIndex(1); assertThat(panel.split().getSplitterPosition()).isEqualTo(71);
        assertThat(panel.instanceFilter("computer").getTextField().getValue()).isEqualTo("pc-a");
        verify(reader, times(2)).read(any());
    }

    @Test void failedRefreshKeepsInspectionButInvalidatesTargetUntilSuccessfulReadAndRevocationDropsKeys() {
        var owner = instance("desktop", "pc-a"); var value = session(owner.runId(), "alice", 1, NOW); var newer = updated(value, 9);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(value)))
                .thenThrow(new IllegalStateException("offline")).thenReturn(snapshot(List.of(owner), List.of(newer)));
        var panel = new PresencePanel(reader); panel.onShow(); panel.sessionGrid().getGrid().select(rows(panel).getFirst());
        panel.refresh(); assertThat(panel.sessionTarget()).isNull(); assertThat(panel.copyKeyButton().isEnabled()).isFalse();
        assertThat(panel.selectionText()).contains(value.sessionKey().toString(), "действия недоступны");
        panel.refresh(); assertThat(panel.sessionTarget()).isSameAs(newer);
        try (var clipboard = mockStatic(TelemetryUi.class)) {
            ReflectionTestUtils.invokeMethod(panel, "copySelectedKey");
            clipboard.verify(() -> TelemetryUi.copyText(value.sessionKey().toString()));
        }
        authenticate(false);
        try (var clipboard = mockStatic(TelemetryUi.class)) {
            ReflectionTestUtils.invokeMethod(panel, "copySelectedKey"); clipboard.verifyNoInteractions();
        }
        panel.onShow(); authenticate(true); panel.refresh();
        assertThat(panel.sessionTarget()).isNull(); assertThat(panel.copyKeyButton().isEnabled()).isFalse();
    }

    @Test void retainedPeriodIsExplicitBoundedAndOnlyAppliedByRefreshWhilePendingControlsDisableTarget() {
        var owner = instance("desktop", "pc-a"); var value = session(owner.runId(), "alice", 1, NOW);
        when(reader.read(any())).thenAnswer(call -> new RegistryReader.Snapshot(RegistryReader.Availability.AVAILABLE, NOW,
                call.getArgument(0), List.of(owner), List.of(value)));
        var panel = new PresencePanel(reader); panel.onShow(); panel.sessionGrid().getGrid().select(rows(panel).getFirst());
        panel.mode().setValue(RegistryReader.Mode.RETAINED);
        panel.from().setValue(java.time.LocalDate.of(2026, 12, 10)); panel.to().setValue(java.time.LocalDate.of(2026, 12, 12));
        assertThat(panel.sessionTarget()).isNull(); assertThat(panel.copyKeyButton().isEnabled()).isFalse(); verify(reader, times(1)).read(any());
        panel.refresh();
        verify(reader).read(RegistryReader.Request.retained(Instant.parse("2026-12-09T21:00:00Z"), Instant.parse("2026-12-12T21:00:00Z")));
        assertThat(panel.sessionTarget()).isSameAs(value);
        panel.from().clear(); panel.refresh(); verify(reader, times(2)).read(any());
        assertThat(panel.noticeText()).contains("корректные даты", "предыдущий снимок"); assertThat(panel.sessionTarget()).isNull();
        panel.from().setValue(java.time.LocalDate.of(2026, 12, 13)); panel.refresh(); verify(reader, times(2)).read(any());
    }

    @Test void staleValuesWithCurrentKeyResolveToCurrentSnapshotAndUnknownKeysCannotBecomeTargets() {
        var owner = instance("desktop", "pc-a"); var value = session(owner.runId(), "alice", 1, NOW); var newer = updated(value, 9);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(value)), snapshot(List.of(owner), List.of(newer)));
        var panel = new PresencePanel(reader); panel.onShow(); var old = rows(panel).getFirst(); panel.refresh();
        panel.sessionGrid().getGrid().select(old); assertThat(panel.sessionTarget()).isSameAs(newer);
        var absent = new PresencePanel.SessionRow(session(owner.runId(), "unknown", 0, NOW), owner);
        panel.sessionGrid().getGrid().select(absent); assertThat(panel.sessionTarget()).isNull();
        assertThat(panel.copyKeyButton().isEnabled()).isFalse();
    }

    private static RegistryReader.Session updated(RegistryReader.Session value, int running) {
        return new RegistryReader.Session(value.sessionKey(), value.runId(), value.userId(), value.loginAt(), value.lastActionAt(),
                value.lastBrowserAt(), value.activeForm(), running, value.operationDetails(), value.slowCount15m(), value.errorCount15m(),
                value.state(), value.stateChangedAt(), value.endReason(), value.snapshotVersion() + 1, NOW.plusSeconds(5));
    }

    @Test void journalTransitionsPinExactIdentityAndObsoleteButtonsCannotNavigate() {
        var owner=instance("desktop","pc-a"); var source=session(owner.runId(),"alice",1,NOW);
        var value=new RegistryReader.Session(source.sessionKey(),source.runId(),source.userId(),NOW,null,null,"Orders",1,
                "{\"schemaVersion\":2,\"running\":[{\"operationId\":\"op-1\",\"label\":\"save\",\"durationMs\":12}]}",0,0,"ACTIVE",NOW,null,1,NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner),List.of(value)),snapshot(List.of(owner),List.of()));
        var visited=new java.util.ArrayList<OperationJournal.Scope>(); var panel=new PresencePanel(reader);panel.onJournal(visited::add);
        panel.onShow();panel.sessionGrid().getGrid().select(rows(panel).getFirst());
        button(panel.details(),"Журнал сеанса").click();
        assertThat(visited.getLast()).isEqualTo(new OperationJournal.Scope("alice",value.sessionKey().toString(),owner.instanceId(),owner.runId().toString(),null));
        button(panel.details(),"Журнал пользователя").click();
        assertThat(visited.getLast()).isEqualTo(new OperationJournal.Scope("alice",null,null,null,null));
        var old=button(panel.details(),"Найти операцию в журнале");old.click();
        assertThat(visited.getLast().operationId()).isEqualTo("op-1");
        assertThat(visited).hasSize(3);verify(reader,times(1)).read(any());
        panel.refresh();old.click();panel.openJournal(value.sessionKey(),true,false,"op-1");assertThat(visited).hasSize(3);
    }

    @Test void ownerTransitionUsesTheSameSnapshotAndExplainsFiltersInsteadOfResettingThem() {
        var owner=instance("desktop","pc-a");var value=session(owner.runId(),"alice",0,NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner),List.of(value)));
        var panel=new PresencePanel(reader);panel.onShow();panel.sessionGrid().getGrid().select(rows(panel).getFirst());
        panel.instanceFilter("computer").getTextField().setValue("other");
        button(panel.details(),"К экземпляру JVM").click();
        assertThat(panel.listTabs().getSelectedIndex()).isZero();assertThat(panel.noticeText()).contains("скрыта фильтрами");
        panel.instanceFilter("computer").getTextField().clear();button(panel.details(),"К экземпляру JVM").click();
        assertThat(panel.listTabs().getSelectedIndex()).isEqualTo(1);assertThat(panel.instanceTarget()).isSameAs(owner);
        assertThat(panel.noticeText()).isEmpty();
        verify(reader,times(1)).read(any());
    }

    @Test void scopedJournalKeepsExactScopeWhileLocalTextFiltersAndPeriodChange() {
        var operations=mock(OperationJournal.class);var state=new DiagnosticsState();
        when(operations.search(any(),any())).thenAnswer(call->org.springframework.data.domain.Page.empty(call.getArgument(1)));
        var scope=new OperationJournal.Scope("alice", "session", "desktop", "run", null);
        var panel=new JournalPanel(operations,state,scope);panel.showTrace("trace");panel.refresh();
        assertThat(panel.filter().scope()).isEqualTo(scope);assertThat(panel.filter().traceId()).isEqualTo("trace");
        assertThat(panel.filter().from()).isEqualTo(state.period().from());
    }
    @Test void journalColumnFiltersPreserveServerCriteriaAndPinnedScope() {
        var operations=mock(OperationJournal.class);
        when(operations.search(any(),any())).thenAnswer(call->org.springframework.data.domain.Page.empty(call.getArgument(1)));
        var scope=new OperationJournal.Scope("alice","session","desktop","run",null);
        var panel=new JournalPanel(operations,new DiagnosticsState(),scope);
        @SuppressWarnings("unchecked") var filters=(org.ipro.filtergrid.FilterGrid<OperationJournal.Row>)walk(panel)
                .filter(org.ipro.filtergrid.FilterGrid.class::isInstance).findFirst().orElseThrow();
        @SuppressWarnings("unchecked") var category=(com.vaadin.flow.component.combobox.ComboBox<String>)filters.getColumnFilter("category").getComponent();
        @SuppressWarnings("unchecked") var outcome=(com.vaadin.flow.component.combobox.ComboBox<OperationJournal.Outcome>)filters.getColumnFilter("outcome").getComponent();
        var duration=(com.vaadin.flow.component.textfield.IntegerField)filters.getColumnFilter("durationMs").getComponent();
        category.setValue("PERF_METHOD");outcome.setValue(OperationJournal.Outcome.WARNING);duration.setValue(250);
        panel.grid().getDataProvider().fetch(new Query<>(0,20,List.of(),null,null)).toList();
        verify(operations,atLeastOnce()).search(argThat(f->f.scope().equals(scope)&&"PERF_METHOD".equals(f.category())
                &&f.outcome()==OperationJournal.Outcome.WARNING&&Long.valueOf(250).equals(f.minDurationMs())),any());
        category.clear();outcome.clear();duration.clear();
        assertThat(panel.filter().category()).isNull();assertThat(panel.filter().outcome()).isNull();assertThat(panel.filter().minDurationMs()).isNull();
        assertThat(panel.filter().scope()).isEqualTo(scope);
    }
    private static Button button(Component view,String text){return walk(view).filter(Button.class::isInstance).map(Button.class::cast).filter(b->b.getText().equals(text)).findFirst().orElseThrow();}

    @Test void displayedAgeSortsNumericallyAgainstTheFixedSnapshotAndFiltersVisibleAgeText() {
        var owner=instance("desktop","pc-a");
        var values=java.util.stream.IntStream.of(70,2,10).mapToObj(seconds->new RegistryReader.Session(UUID.randomUUID(),owner.runId(),"user-"+seconds,
                NOW,null,null,null,0,null,null,null,"ACTIVE",NOW,null,1,NOW.minusSeconds(seconds))).toList();
        when(reader.read(any())).thenReturn(snapshot(List.of(owner),values));
        var panel=new PresencePanel(reader);panel.onShow();
        assertThat(sorted(panel,"publicationAge",SortDirection.ASCENDING)).extracting(row->row.value().userId()).containsExactly("user-2","user-10","user-70");
        panel.sessionFilter("publicationAge").getTextField().setValue("1 мин");
        assertThat(rows(panel)).singleElement().satisfies(row->assertThat(row.value().userId()).isEqualTo("user-70"));
        panel.listTabs().setSelectedIndex(1);
        panel.instanceFilter("queueDepth").getModeSelect().setValue(TextFilter.FilterMode.EQUALS);
        panel.instanceFilter("queueDepth").getTextField().setValue("0");
        assertThat(jvms(panel)).isEmpty(); // Missing WRITER_COUNTERS cannot match a known zero queue.
        verify(reader,times(1)).read(any());
    }

    @Test void journalDialogActuallyOpensWithExactScopeAndReturnsToTheSameSelectionAndDivider() {
        var vaadin=mock(com.vaadin.flow.server.VaadinSession.class);
        when(vaadin.hasLock()).thenReturn(true);when(vaadin.getState()).thenReturn(com.vaadin.flow.server.VaadinSessionState.OPEN);
        when(vaadin.getResourceRegistry()).thenReturn(new com.vaadin.flow.server.StreamResourceRegistry(vaadin));
        when(vaadin.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class,RETURNS_DEEP_STUBS));
        when(vaadin.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        var ui=new UI();ui.getInternals().setSession(vaadin);UI.setCurrent(ui);com.vaadin.flow.server.VaadinSession.setCurrent(vaadin);
        var operations=mock(OperationJournal.class);
        when(operations.search(any(),any())).thenAnswer(call->org.springframework.data.domain.Page.empty(call.getArgument(1)));
        var owner=instance("desktop","pc-a");var value=session(owner.runId(),"alice",0,NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner),List.of(value)));
        var search=mock(JournalSearchService.class);
        when(search.search(any(),any())).thenAnswer(call->org.springframework.data.domain.Page.empty(call.getArgument(1)));
        var view=new DiagnosticsView(mock(JournalQueryService.class),search,mock(FieldHistory.class),java.util.Optional.empty(),operations);
        view.configureRegistryReader(java.util.Optional.of(reader));ReflectionTestUtils.invokeMethod(view,"buildUi");ui.add(view);
        var tabs=(Tabs)view.getChildren().filter(Tabs.class::isInstance).findFirst().orElseThrow();tabs.setSelectedIndex(1);
        var panel=walk(view).filter(PresencePanel.class::isInstance).map(PresencePanel.class::cast).findFirst().orElseThrow();
        var oldJournalPeriod=new DiagnosticsState(java.time.Clock.fixed(NOW.minusSeconds(86400),java.time.ZoneOffset.UTC)).period();
        ((DiagnosticsState)ReflectionTestUtils.getField(view,"state")).period(oldJournalPeriod);
        var openedAfter=Instant.now();
        clearInvocations(operations);panel.sessionGrid().getGrid().select(rows(panel).getFirst());panel.split().setSplitterPosition(44);
        verifyNoInteractions(operations);button(panel.details(),"Журнал сеанса").click();
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        var dialog=walk(ui).filter(com.vaadin.flow.component.dialog.Dialog.class::isInstance).map(com.vaadin.flow.component.dialog.Dialog.class::cast).findFirst().orElseThrow();
        assertThat(dialog.isOpened()).isTrue();var scoped=walk(dialog).filter(JournalPanel.class::isInstance).map(JournalPanel.class::cast).findFirst().orElseThrow();
        assertThat(scoped.filter().to()).isAfterOrEqualTo(openedAfter);
        assertThat(((DiagnosticsState)ReflectionTestUtils.getField(view,"state")).period()).isSameAs(oldJournalPeriod);
        assertThat(scoped.filter().scope()).isEqualTo(new OperationJournal.Scope("alice",value.sessionKey().toString(),owner.instanceId(),owner.runId().toString(),null));
        scoped.grid().getDataProvider().fetch(new Query<>(0,20,List.of(),null,null)).toList();
        verify(operations,atLeastOnce()).search(argThat(filter->filter.scope()!=null&&value.sessionKey().toString().equals(filter.scope().sessionKey())),any());
        dialog.close();assertThat(panel.sessionTarget()).isSameAs(value);assertThat(panel.split().getSplitterPosition()).isEqualTo(44);
        verify(reader,times(1)).read(any());
    }

    @Test void journalStartsAtCurrentTimeOrTheLoadedRetainedPeriodInsteadOfAnUnrelatedJournalCutoff() {
        var clock=java.time.Clock.fixed(NOW.plusSeconds(600), java.time.ZoneOffset.UTC);
        var current=new PresencePanel(reader);
        when(reader.read(any())).thenReturn(snapshot(List.of(),List.of()));current.onShow();
        assertThat(current.journalPeriod(clock).to()).isEqualTo(clock.instant());
        assertThat(current.journalPeriod(clock).preset()).isEqualTo(DiagnosticsState.Preset.DAYS7);
        var request=new RegistryReader.Request(RegistryReader.Mode.RETAINED,NOW.minusSeconds(86400),NOW);
        when(reader.read(any())).thenReturn(new RegistryReader.Snapshot(RegistryReader.Availability.AVAILABLE,NOW,request,List.of(),List.of()));
        current.refresh();
        assertThat(current.journalPeriod(clock)).isEqualTo(new DiagnosticsState.Period(DiagnosticsState.Preset.CUSTOM,request.from(),request.to(),clock.instant()));
        current.to().setValue(java.time.LocalDate.of(2026,12,15));
        assertThat(current.journalPeriod(clock).to()).isEqualTo(request.to());
    }

    @Test void terminationIsAddressedOnlyToSelectedLoginAndOldDialogCannotSendAfterSelectionChanges() {
        var vaadin = mock(com.vaadin.flow.server.VaadinSession.class);
        when(vaadin.hasLock()).thenReturn(true); when(vaadin.getState()).thenReturn(com.vaadin.flow.server.VaadinSessionState.OPEN);
        when(vaadin.getResourceRegistry()).thenReturn(new com.vaadin.flow.server.StreamResourceRegistry(vaadin));
        when(vaadin.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class, RETURNS_DEEP_STUBS));
        when(vaadin.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        var ui = new UI(); ui.getInternals().setSession(vaadin); UI.setCurrent(ui); com.vaadin.flow.server.VaadinSession.setCurrent(vaadin);
        var owner = PresenceDetailsTest.instance(NOW, 0, java.util.Set.of("SESSION_TERMINATION"));
        var first = session(owner.runId(), "alice", 0, NOW); var second = session(owner.runId(), "alice", 0, NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(owner), List.of(first, second)));
        var service = mock(org.ipro.telemetry.api.SessionTerminationService.class); when(service.enabled()).thenReturn(true);
        var panel = new PresencePanel(reader); ui.add(panel); panel.configureTermination(service); panel.onShow();
        verify(service, never()).inspect(any()); verify(service, never()).request(any(), any(), any());
        panel.sessionGrid().getGrid().select(rows(panel).getFirst());
        var control = walk(panel).filter(SessionTerminationPanel.class::isInstance).map(SessionTerminationPanel.class::cast).findFirst().orElseThrow();
        var action = walk(control).filter(Button.class::isInstance).map(Button.class::cast).filter(b -> "Завершить сеанс".equals(b.getText())).findFirst().orElseThrow();
        assertThat(action.isEnabled()).isTrue(); action.click();
        var dialog = (SessionTerminationDialog)ReflectionTestUtils.getField(control, "dialog");
        SessionTerminationDialogTest.reason(dialog).setValue("проверка");
        panel.sessionGrid().getGrid().select(rows(panel).get(1));
        assertThat(SessionTerminationDialogTest.button(dialog, "Завершить сеанс").isEnabled()).isFalse();
        SessionTerminationDialogTest.button(dialog, "Завершить сеанс").click(); verify(service, never()).request(any(), any(), any());
        dialog.close();
    }

    @Test void terminationRequiresCapabilityFreshSnapshotAndCurrentAdminAndStopsAfterRefreshFailure() {
        var supported = PresenceDetailsTest.instance(NOW, 0, java.util.Set.of("SESSION_TERMINATION"));
        var legacy = instance("legacy", "pc"); var old = session(supported.runId(), "old", 0, NOW);
        var stale = new RegistryReader.Session(old.sessionKey(), old.runId(), old.userId(), NOW, null, null, null, 0,
                null, null, null, "ACTIVE", NOW, null, 1, NOW.minusSeconds(600));
        var live = session(supported.runId(), "live", 0, NOW);
        when(reader.read(any())).thenReturn(snapshot(List.of(supported, legacy), List.of(session(legacy.runId(), "legacy", 0, NOW), stale, live)));
        var service = mock(org.ipro.telemetry.api.SessionTerminationService.class); when(service.enabled()).thenReturn(true);
        var panel = new PresencePanel(reader); panel.configureTermination(service); panel.onShow();
        for (int index = 0; index < 3; index++) {
            panel.sessionGrid().getGrid().select(rows(panel).get(index));
            assertThat((Boolean)ReflectionTestUtils.invokeMethod(panel, "canManageTermination")).isEqualTo(index == 2);
        }
        ReflectionTestUtils.setField(panel, "snapshotNanos", System.nanoTime() - java.time.Duration.ofMinutes(10).toNanos());
        assertThat((Boolean)ReflectionTestUtils.invokeMethod(panel, "canManageTermination")).isFalse();
        panel.refresh(); authenticate(false);
        assertThat((Boolean)ReflectionTestUtils.invokeMethod(panel, "canManageTermination")).isFalse(); authenticate(true);
        when(reader.read(any())).thenThrow(new IllegalStateException("offline")); panel.refresh();
        assertThat((Boolean)ReflectionTestUtils.invokeMethod(panel, "canManageTermination")).isFalse();
        verify(service, never()).inspect(any()); verify(service, never()).request(any(), any(), any());
    }

    private static List<PresencePanel.SessionRow> rows(PresencePanel panel) {
        return panel.sessionGrid().getGrid().getDataProvider().fetch(new Query<>()).toList();
    }
    private static List<PresencePanel.InstanceRow> jvms(PresencePanel panel) {
        return panel.instanceGrid().getGrid().getDataProvider().fetch(new Query<>()).toList();
    }
    private static List<PresencePanel.SessionRow> sorted(PresencePanel panel, String key, SortDirection direction) {
        var orders = panel.sessionGrid().getGrid().getColumnByKey(key).getSortOrder(direction).toList();
        assertThat(orders).hasSize(1);
        return panel.sessionGrid().getGrid().getDataProvider()
                .fetch(new Query<>(0, 1000, orders, null, null)).toList();
    }
    private static RegistryReader.Instance instance(String id, String computer) {
        return new RegistryReader.Instance(UUID.randomUUID(), id, "DEV", computer, 12, 8080, "build-1", 1,
                java.util.Set.of("SESSION_PRESENCE"), NOW, NOW, "UP", null, 0, 0, 0, 0L, 1, 0, null);
    }
    private static RegistryReader.Session session(UUID run, String user, int running, Instant login) {
        return new RegistryReader.Session(UUID.randomUUID(), run, user, login, null, null, "Заказы", running,
                null, null, null, "ACTIVE", NOW, null, 1, NOW);
    }
    private static RegistryReader.Snapshot snapshot(List<RegistryReader.Instance> instances, List<RegistryReader.Session> sessions) {
        return new RegistryReader.Snapshot(RegistryReader.Availability.AVAILABLE, NOW, RegistryReader.Request.current(), instances, sessions);
    }
    private static void authenticate(boolean admin) {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator", null,
                List.of(new SimpleGrantedAuthority(admin ? "ROLE_ADMIN" : "ROLE_USER"))));
        SecurityContextHolder.setContext(context);
    }
    private static Stream<Component> walk(Component parent) { return Stream.concat(Stream.of(parent), parent.getChildren().flatMap(PresencePanelTest::walk)); }
}
