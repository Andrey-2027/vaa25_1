package org.ipro.query.ui.listform;

import com.vaadin.flow.component.button.Button;
import org.ipro.filtergrid.FooterAggregateKind;
import org.ipro.filtergrid.projection.NullKeyPolicy;
import org.ipro.filtergrid.projection.ProjectionExecutionMode;
import org.ipro.metadata.GridViewState;
import org.ipro.query.model.QueryDefinition;
import org.ipro.query.list.QueryListDefinition.Command;
import org.ipro.query.ui.grid.QueryGridEnvironment;
import org.ipro.query.ui.grid.QueryGridSpec;
import org.ipro.query.ui.grid.QueryGridState;
import org.ipro.query.ui.grid.QueryRunHistory;
import org.ipro.query.ui.grid.QueryTaskRunner;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProjectionListFormTest {
    private static final List<jakarta.persistence.Tuple> ROWS = List.of(row(1L, "A"), row(2L, "B"));

    private static jakarta.persistence.Tuple row(Long id, String name) {
        var tuple = mock(jakarta.persistence.Tuple.class);
        when(tuple.get("id")).thenReturn(id);
        when(tuple.get("objectId")).thenReturn(100L + id);
        when(tuple.get("name")).thenReturn(name);
        return tuple;
    }

    private static QueryGridEnvironment environment() {
        return environment(NullKeyPolicy.REJECT);
    }

    private static QueryGridEnvironment environment(NullKeyPolicy keyPolicy) {
        return new QueryGridEnvironment((spec, context, values) -> {
            var builder = org.ipro.filtergrid.projection.ProjectionDefinition.define("fixture")
                    .hql("select x.id as id, x.name as name, x.objectId as objectId from X x").rowKey("id")
                    .rowKeyNullPolicy(keyPolicy)
                    .column("id", "ID", org.ipro.filtergrid.projection.DataType.LONG, false, false)
                    .column("name", "Имя", org.ipro.filtergrid.projection.DataType.STRING, true, true, true);
            if (spec.commandColumn() != null) {
                builder.column("objectId", "Объект", org.ipro.filtergrid.projection.DataType.LONG, false, false);
            }
            var definition = builder.mode(ProjectionExecutionMode.IN_MEMORY).build();
            var strategy = new org.ipro.filtergrid.projection.ExecutionStrategy() {
                @Override public org.ipro.filtergrid.projection.ProjectionDefinition definition() { return definition; }
                @Override public long count(org.ipro.filtergrid.projection.ExecutionContext context) { return ROWS.size(); }
                @Override public List<?> fetch(org.ipro.filtergrid.projection.ExecutionContext context) { return new ArrayList<>(ROWS); }
            };
            return new org.ipro.query.ui.grid.QueryProjectionSource.Prepared(definition, Map.of(), strategy, null, 30_000);
        }, (type, id) -> "#" + id, null, QueryTaskRunner.direct(), new QueryRunHistory(), () -> "tester");
    }

    private static QueryGridSpec spec(QueryGridState standard) {
        return new QueryGridSpec("Поступление", "receipts#1",
                new QueryDefinition("select 1", null, null, null, List.of()), ProjectionExecutionMode.IN_MEMORY, 0,
                null, standard, null);
    }

    /** Хранилище видов в памяти: общий вид правят все, личный — автор. */
    static class MemoryViews implements QueryListViews {
        final Map<String, List<View>> byForm = new java.util.LinkedHashMap<>();
        final Map<String, String> defaults = new java.util.HashMap<>();
        final AtomicInteger ids = new AtomicInteger();

        @Override public List<View> views(String formKey) { return byForm.getOrDefault(formKey, List.of()); }
        @Override public Optional<String> defaultViewId(String formKey) { return Optional.ofNullable(defaults.get(formKey)); }
        @Override public void setDefaultView(String formKey, String viewId) {
            if (viewId == null) defaults.remove(formKey); else defaults.put(formKey, viewId);
        }
        @Override public View create(String formKey, String name, boolean shared, GridViewState state) {
            View view = new View("v" + ids.incrementAndGet(), name, shared, true, state);
            byForm.computeIfAbsent(formKey, key -> new ArrayList<>()).add(view);
            return view;
        }
        @Override public View update(String formKey, String viewId, String name, boolean shared, GridViewState state) {
            var list = byForm.get(formKey);
            list.replaceAll(view -> view.id().equals(viewId) ? new View(viewId, name, shared, true, state) : view);
            return list.stream().filter(view -> view.id().equals(viewId)).findFirst().orElseThrow();
        }
        @Override public void delete(String formKey, String viewId) {
            byForm.get(formKey).removeIf(view -> view.id().equals(viewId));
        }
    }

    @Test
    void differentVariantsGiveDifferentViewKeysAndTheSameVariantSharesThem() {
        var views = new MemoryViews();
        var byWorkshop = new ProjectionListForm(environment(), spec(null), "receiving.receipts",
                QueryListOptions.DEFAULT.withVariant("by-workshop").withViews(views));
        var byNomenclature = new ProjectionListForm(environment(), spec(null), "receiving.receipts",
                QueryListOptions.DEFAULT.withVariant("by-nomenclature").withViews(views));
        var again = new ProjectionListForm(environment(), spec(null), "receiving.receipts",
                QueryListOptions.DEFAULT.withVariant("by-workshop"));
        var plain = new ProjectionListForm(environment(), spec(null), "receiving.receipts", null);

        assertThat(byWorkshop.formKey()).isEqualTo("querylist.receiving.receipts:by-workshop");
        assertThat(byNomenclature.formKey()).isEqualTo("querylist.receiving.receipts:by-nomenclature");
        assertThat(again.formKey()).isEqualTo(byWorkshop.formKey());
        assertThat(plain.formKey()).as("без варианта виды ключа общие").isEqualTo("querylist.receiving.receipts");
        assertThatThrownBy(() -> QueryListOptions.DEFAULT.withVariant("By Workshop"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aVariantCannotCollideWithADottedListKey() {
        assertThat(QueryListOptions.DEFAULT.withVariant("by-workshop").formKey("receiving"))
                .isNotEqualTo(QueryListOptions.DEFAULT.formKey("receiving.by-workshop"));
        assertThat(QueryListOptions.DEFAULT.formKey("receiving.by-workshop"))
                .isEqualTo("querylist.receiving.by-workshop");
    }

    @Test
    void toolbarHasItsOwnRowWithRefreshViewsAndMore() {
        var form = new ProjectionListForm(environment(), spec(null), "k",
                QueryListOptions.DEFAULT.withViews(new MemoryViews()).withLink(() -> "http://x/query-list/k"));

        assertThat(form.toolbarLabels()).containsExactly("Обновить", "Виды", "Ещё");
        assertThat(form.moreItems()).containsExactly("Колонки…", "Группировка", "Итоги…", "Скопировать ссылку");
        assertThat(form.getElement().getTextRecursively()).contains("Поступление");
    }

    @Test
    void embeddedViewHasNoTitleNoParametersAndOnlyRefreshAndMore() {
        var form = new ProjectionListForm(environment(), spec(null), "k",
                QueryListOptions.DEFAULT.asEmbedded().withViews(new MemoryViews()));

        assertThat(form.toolbarLabels()).containsExactly("Обновить", "Ещё");
        assertThat(form.moreItems()).containsExactly("Колонки…", "Группировка", "Итоги…");
        assertThat(form.getElement().getTextRecursively()).doesNotContain("Поступление");
        assertThat(form.panel().getComponentAt(0).isVisible()).isFalse();
    }

    @Test
    void objectCommandsStandAtTheStartOfTheToolbar() {
        var form = new ProjectionListForm(environment(), spec(null), "k", null);

        form.addCommand(new Button("Создать"));

        assertThat(form.getComponentAt(1).getChildren().findFirst().orElseThrow().getChildren().findFirst().orElseThrow())
                .isInstanceOf(Button.class);
    }

    @Test
    void selectedRowFollowsTheGridAndIsClearedWhenTheResultIsReplaced() {
        var form = new ProjectionListForm(environment(), spec(null), "k", null);
        List<Optional<?>> seen = new ArrayList<>();
        form.addSelectionListener(seen::add);

        form.panel().run();
        assertThat(form.selectedRow()).isEmpty();

        var grid = form.panel().grid().orElseThrow();
        grid.getGrid().select(ROWS.get(1));
        assertThat(form.selectedRow()).isPresent();
        assertThat(form.selectedRow().orElseThrow().toString()).contains("2");

        form.panel().run();
        assertThat(form.selectedRow()).as("новый результат — выбора нет").isEmpty();
        assertThat(seen).isNotEmpty();
    }

    @Test
    void decidesRowCommandsUsingTheConfiguredIdentityInsteadOfTheRowKey() {
        var actions = mock(QueryListCommands.class);
        when(actions.decide(Command.EDIT, null)).thenReturn(new QueryListCommands.Decision(true, "Выберите запись"));
        when(actions.decide(Command.EDIT, 102L)).thenReturn(new QueryListCommands.Decision(true, null));
        var form = new ProjectionListForm(environment(), spec(null).withCommandColumn("objectId"), "k", null);

        form.configureCommands(Set.of(Command.EDIT), actions);
        form.panel().run();
        form.panel().grid().orElseThrow().getGrid().select(ROWS.get(1));

        verify(actions).decide(Command.EDIT, 102L);
        assertThat(form.selectedRow().orElseThrow().toString()).contains("2");
    }

    @Test
    void groupedResultKeepsCreateAndHidesCommandsOnSelectedObjects() {
        var actions = mock(QueryListCommands.class);
        var available = new QueryListCommands.Decision(true, null);
        when(actions.decide(Command.CREATE, null)).thenReturn(available);
        when(actions.decide(Command.EDIT, null)).thenReturn(available);
        var form = new ProjectionListForm(environment(NullKeyPolicy.ALLOW),
                spec(null).withCommandColumn("objectId"), "k", null);

        form.configureCommands(Set.of(Command.CREATE, Command.EDIT), actions);
        form.panel().run();

        assertThat(form.panel().grid()).as("Результат: %s", form.panel().failure()).isPresent();
        assertThat(form.panel().grid().orElseThrow().definition().rowKeyNullPolicy()).isEqualTo(NullKeyPolicy.ALLOW);
        assertThat(form.toolbarLabels()).contains("Создать").doesNotContain("Изменить");
    }

    @Test
    void readOnlyEmbeddingBlocksWriteCommandsEvenWhenTheirServerListenersAreInvoked() {
        var executed = new ArrayList<Command>();
        var available = new QueryListCommands.Decision(true, null);
        var actions = new QueryListCommands() {
            public Decision decide(Command command, Long id) { return available; }
            public Decision execute(Command command, Long id, Runnable refresh) { executed.add(command); return available; }
        };
        var form = new ProjectionListForm(environment(), spec(null).withCommandColumn("objectId"), "k", null);
        form.configureCommands(Set.of(Command.CREATE, Command.OPEN, Command.EDIT, Command.DELETE), actions);
        form.panel().run();
        form.panel().grid().orElseThrow().getGrid().select(ROWS.getFirst());
        var buttons = form.getComponentAt(1).getChildren().findFirst().orElseThrow().getChildren()
                .map(Button.class::cast).toList();
        form.setReadOnly(true);
        for (var button : buttons) {
            assertThat(button.isVisible()).isEqualTo(button.getText().equals("Открыть"));
            button.click();
        }
        assertThat(executed).containsExactly(Command.OPEN);
        form.setReadOnly(false);
        var create = buttons.stream().filter(button -> button.getText().equals("Создать")).findFirst().orElseThrow();
        assertThat(create.isVisible()).isTrue(); create.click();
        assertThat(executed).containsExactly(Command.OPEN, Command.CREATE);
    }

    @Test
    void viewsAreCreatedFromTheCurrentGridAndLoadedBack() {
        var views = new MemoryViews();
        var form = new ProjectionListForm(environment(), spec(null), "k", QueryListOptions.DEFAULT.withViews(views));
        var controller = new QueryViewsController(form.panel(), views, form.formKey());
        form.panel().run();
        form.panel().applyTotals(Map.of("name", FooterAggregateKind.COUNT));

        var created = controller.create("  Мой вид  ", false);

        assertThat(created.name()).isEqualTo("Мой вид");
        assertThat(views.views("querylist.k")).hasSize(1);
        assertThat(QueryGridState.fromViewState(created.state()).totals()).containsEntry("name", FooterAggregateKind.COUNT);

        form.panel().applyTotals(Map.of());
        controller.load(created.id());
        assertThat(form.panel().captureState().totals()).containsEntry("name", FooterAggregateKind.COUNT);

        controller.loadStandard();
        assertThat(form.panel().captureState().totals()).isEmpty();
        assertThatThrownBy(() -> controller.create(" ", true)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void editTakesTheCurrentGridStateAndDeleteRemovesTheView() {
        var views = new MemoryViews();
        var form = new ProjectionListForm(environment(), spec(null), "k", QueryListOptions.DEFAULT.withViews(views));
        var controller = new QueryViewsController(form.panel(), views, form.formKey());
        form.panel().run();
        var created = controller.create("Вид", false);
        form.panel().applyTotals(Map.of("name", FooterAggregateKind.COUNT));

        var edited = controller.edit(created.id(), "Общий вид", true);

        assertThat(edited.shared()).isTrue();
        assertThat(QueryGridState.fromViewState(edited.state()).totals()).containsKey("name");
        var copy = controller.copy(edited.id());
        assertThat(copy.name()).isEqualTo("Общий вид (копия)");
        assertThat(copy.shared()).as("копия личная").isFalse();
        controller.delete(copy.id());
        assertThat(controller.rows()).extracting(QueryListViews.View::id).containsExactly(edited.id());
    }

    @Test
    void foreignViewCannotBeChangedOrDeleted() {
        var views = new MemoryViews() {
            @Override public List<View> views(String formKey) {
                return List.of(new View("x", "Чужой", false, false, QueryGridState.EMPTY.toViewState()));
            }
        };
        var form = new ProjectionListForm(environment(), spec(null), "k", QueryListOptions.DEFAULT.withViews(views));
        var controller = new QueryViewsController(form.panel(), views, form.formKey());

        assertThatThrownBy(() -> controller.edit("x", "Новое", false)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> controller.delete("x")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> controller.load("missing")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defaultViewIsAppliedOnOpeningAndTheStarTogglesIt() {
        var views = new MemoryViews();
        var preparer = new ProjectionListForm(environment(), spec(null), "k", QueryListOptions.DEFAULT.withViews(views));
        var controller = new QueryViewsController(preparer.panel(), views, preparer.formKey());
        preparer.panel().run();
        preparer.panel().applyTotals(Map.of("name", FooterAggregateKind.COUNT));
        var saved = controller.create("По умолчанию", false);

        controller.toggleDefault(saved.id());
        assertThat(controller.defaultViewId()).contains(saved.id());

        var reopened = new ProjectionListForm(environment(), spec(null), "k", QueryListOptions.DEFAULT.withViews(views));
        reopened.panel().run();
        assertThat(reopened.panel().captureState().totals()).containsKey("name");

        controller.toggleDefault(saved.id());
        assertThat(controller.defaultViewId()).isEmpty();
        var standard = new ProjectionListForm(environment(), spec(null), "k", QueryListOptions.DEFAULT.withViews(views));
        standard.panel().run();
        assertThat(standard.panel().captureState().totals()).isEmpty();
    }

    @Test
    void aMissingDefaultViewFallsBackToTheStandardOne() {
        var views = new MemoryViews();
        views.defaults.put("querylist.k", "gone");

        var form = new ProjectionListForm(environment(), spec(null), "k", QueryListOptions.DEFAULT.withViews(views));
        form.panel().run();

        assertThat(form.panel().phase()).isEqualTo(org.ipro.query.ui.grid.QueryGridPanel.Phase.READY);
    }

    @Test
    void gridOnlyHidesToolbarParametersFiltersAndStatusWhileKeepingRowsAndFooterTotals() {
        var standard = new QueryGridState(List.of(), Set.of(), List.of(), null, List.of(), List.of(),
                Map.of("name", FooterAggregateKind.COUNT), Map.of());
        var form = new ProjectionListForm(environment(), spec(standard), "k",
                QueryListOptions.DEFAULT.asGridOnly().withViews(new MemoryViews()));

        assertThat(form.isGridOnly()).isTrue();
        assertThat(form.panel().isGridOnly()).isTrue();
        // Toolbar is hidden, parameterBar is hidden, title is omitted.
        assertThat(form.getComponentAt(0).isVisible()).isFalse();
        assertThat(form.panel().getComponentAt(0).isVisible()).isFalse();

        form.panel().run();

        assertThat(form.panel().phase()).isEqualTo(org.ipro.query.ui.grid.QueryGridPanel.Phase.READY);
        // Status bar stays hidden in gridOnly mode.
        assertThat(form.panel().getComponentAt(2).isVisible()).isFalse();
        var grid = form.panel().grid().orElseThrow();
        // Column titles, rows, and footer totals are preserved; inline filter row is not created.
        assertThat(grid.getGrid().getColumns()).hasSize(2);
        assertThat(grid.getGrid().getHeaderRows()).hasSize(1);
        assertThat(grid.footerTotals()).containsEntry("name", FooterAggregateKind.COUNT);

        form.panel().setGridOnly(false);
        assertThat(form.isGridOnly()).isFalse();
        assertThat(form.getComponentAt(0).isVisible()).isTrue();
        assertThat(grid.getGrid().getHeaderRows()).hasSize(2);
        assertThat(form.panel().getComponentAt(0).isVisible()).isFalse(); // embedded
        assertThat(form.panel().getComponentAt(2).isVisible()).isTrue();
        form.panel().setGridOnly(true);
        assertThat(form.getComponentAt(0).isVisible()).isFalse();
        assertThat(form.panel().grid().orElseThrow()).isSameAs(grid);
        assertThat(grid.getGrid().getHeaderRows()).hasSize(1);
        assertThat(grid.footerTotals()).containsEntry("name", FooterAggregateKind.COUNT);
    }
}
