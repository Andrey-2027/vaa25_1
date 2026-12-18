package org.ipro.form.builtin;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.grid.GridSortOrder;
import com.vaadin.flow.data.provider.Query;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.BaseService;
import org.ipro.metadata.ColumnPath;
import org.ipro.metadata.EntityMetadataInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ListFormInteractionTest {
    public static class Record extends BaseEntity { String name; }
    private UI ui;
    @SuppressWarnings("unchecked") private final BaseService<Record, Long> reads = mock(BaseService.class);
    private final List<Runnable> proposals = new ArrayList<>();
    private final List<ListForm.InteractionKind> kinds = new ArrayList<>();
    private final List<Pageable> pages = new ArrayList<>();
    private ListForm<Record, Long> list;
    @BeforeEach void setup() {
        ui = new UI(); UI.setCurrent(ui);
        var metadata = mock(EntityMetadataInfo.class); doReturn(Record.class).when(metadata).getEntityClass();
        var columns = List.of(ColumnPath.resolve(Record.class, "id"), ColumnPath.resolve(Record.class, "name"));
        when(metadata.getListColumnPaths()).thenReturn(columns);
        when(reads.findAll(any(), any(Pageable.class), anyCollection())).thenAnswer(call -> {
            Pageable page = call.getArgument(1); pages.add(page); return Page.empty(page);
        });
        list = new ListForm<>(metadata, reads, null, columns);
    }
    @AfterEach void cleanup() { UI.setCurrent(null); }
    private void guard() { list.setInteraction((kind, target, approved) -> { kinds.add(kind); proposals.add(approved); }); }
    private static Record record(long id) { var item = new Record(); item.setId(id); item.name = "Item " + id; return item; }

    @Test void selectionProposalImmediatelyRestoresApprovedRowAndOnlyOwnerCanPublish() {
        var a = record(1); var b = record(2); guard(); list.requestSelection(a);
        assertThat(((com.vaadin.flow.component.grid.GridSingleSelectionModel<?>) list.getGrid().getSelectionModel()).isDeselectAllowed()).isFalse();
        assertThat(list.getSelectedItem()).isNull(); proposals.removeFirst().run(); assertThat(list.getSelectedItem()).isSameAs(a);
        list.getGrid().select(b); assertThat(list.getSelectedItem()).isSameAs(a); assertThat(list.getGrid().asSingleSelect().getValue()).isSameAs(a);
        assertThat(proposals).hasSize(1); proposals.removeFirst().run(); assertThat(list.getSelectedItem()).isSameAs(b);
        assertThat(kinds).containsExactly(ListForm.InteractionKind.SELECT, ListForm.InteractionKind.SELECT);
    }

    @Test void programmaticFilterClearAndRefreshWaitForTheOwner() {
        list.setContextFilter("id", 7L); guard();
        list.clearContextFilter("id"); assertThat(list.getContextFilterValues()).containsEntry("id", 7L);
        proposals.removeFirst().run(); assertThat(list.getContextFilterValues()).isEmpty();
        proposals.clear(); kinds.clear(); list.refresh(); assertThat(kinds).containsExactly(ListForm.InteractionKind.REFRESH);
        assertThat(proposals).hasSize(1);
    }

    @Test void quickSearchRollsBackBeforeGuardAndPublishesOnlyAfterApproval() {
        list.getFilterGrid().enableQuickSearch(); guard();
        list.getFilterGrid().setQuickSearchTerm("pending");
        assertThat(list.getFilterGrid().getQuickSearchField().getValue()).isEmpty();
        assertThat(kinds).containsExactly(ListForm.InteractionKind.FILTER);
        proposals.removeFirst().run(); assertThat(list.getFilterGrid().getQuickSearchField().getValue()).isEqualTo("pending");
    }

    @Test void sortingIsEffectiveOnlyAfterApprovalAndAddsStableIdentityTieBreaker() {
        guard(); var column = list.getGrid().getColumnByKey("name");
        list.getGrid().sort(GridSortOrder.desc(column).build()); assertThat(list.getGrid().getSortOrder()).isEmpty();
        list.getGrid().getDataProvider().fetch(new Query<>()).toList();
        assertThat(pages.getLast().getSort().stream().map(order -> order.getProperty())).containsExactly("id");
        proposals.removeFirst().run(); list.getGrid().getDataProvider().fetch(new Query<>()).toList();
        assertThat(pages.getLast().getSort().stream().map(order -> order.getProperty())).containsExactly("name", "id");
        assertThat(list.getGrid().getSortOrder()).hasSize(1);
    }

    @Test void ordinaryListWithoutOwnerKeepsImmediateSelectionAndContext() {
        var item = record(9); list.getGrid().select(item); list.setContextFilter("id", 9L);
        assertThat(list.getSelectedItem()).isSameAs(item); assertThat(list.getContextFilterValues()).isEqualTo(Map.of("id", 9L));
    }
}
