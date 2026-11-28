package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.ip.application.access.*;
import org.ip.persistence.access.PermissionScopePageService;
import org.ipro.identity.IdentifiableEntity;

/** Read-only projection of the whole subject's patch, independent of the selected area. */
public final class PermissionSummary extends VerticalLayout {
    public record DraftEntry(PermissionGrantAddress address, PermissionBinding.Flag flag,
                            String area, String object, String operation, boolean before, boolean after, String outcome) {
    }
    public record DraftBlock(PermissionGrantAddress address, String area, String object,
                             List<DraftEntry> entries, String dependency) {
        public DraftBlock { entries = List.copyOf(entries); }
    }
    private final PermissionWorkspace workspace;
    private final PermissionCatalog catalog;
    private final PermissionAreas areas;
    private final PermissionScopePageService pages;
    private final Grid<DraftBlock> grid = new Grid<>();
    private final H3 heading = new H3();
    private final Span empty = new Span("Нет несохранённых изменений");
    private final VerticalLayout missing = new VerticalLayout();
    private final Details missingReport = new Details("Объекты без эффективных прав выбранного субъекта", missing);
    private final VerticalLayout ungrantedResults = new VerticalLayout();
    private List<DraftEntry> changes = List.of();
    private List<DraftBlock> blocks = List.of();
    private SubjectRef renderedSubject;
    private PermissionPatch renderedPatch;

    public PermissionSummary(PermissionWorkspace workspace, PermissionCatalog catalog, PermissionAreas areas,
                             PermissionScopePageService pages,
                             Supplier<List<org.ip.service.AccessGrantAdminService.UngrantedDefinition>> ungranted,
                             Consumer<PermissionGrantAddress> navigate) {
        this.workspace = workspace; this.catalog = catalog; this.areas = areas; this.pages = pages;
        setId("permission-summary"); addClassName("permission-summary"); setSizeFull(); setPadding(false);
        heading.setId("permission-summary-count"); empty.setId("permission-summary-empty");
        var explanation = new Details("Описание", new Span("Показаны изменения личных назначений во всех Областях выбранного пользователя или роли. "
            + "Снятие личного назначения не отменяет доступ от ролей и общих правил. Для изменения откройте соответствующий редактор. "
            + "Изменения объединены по объекту или записи. Зависимость операций показана пояснением внутри блока. "
            + "Отчёт по всей системе учитывает сохранённые права."));
        grid.setId("permission-summary-changes"); grid.addClassName("permission-summary-changes");
        grid.setSelectionMode(Grid.SelectionMode.NONE);
        grid.addComponentColumn(block -> renderBlock(block, navigate)).setHeader("Объект и изменения прав").setFlexGrow(1);
        grid.addThemeVariants(com.vaadin.flow.component.grid.GridVariant.LUMO_WRAP_CELL_CONTENT);
        missing.setPadding(false); missingReport.setId("permission-summary-missing");
        var diagnostics = new VerticalLayout(); diagnostics.setPadding(false);
        catalog.diagnostics().forEach(item -> diagnostics.add(new Span((item.key() == null ? "" : item.key() + ": ") + item.message())));
        catalog.rows().filter(row -> areas.areaOf(row.id()).id().equals(PermissionAreas.UNASSIGNED)).forEach(row ->
            diagnostics.add(new Span("Без области: " + row.title() + ". Укажите прикладную область или явно объявите группу общесистемной.")));
        if (catalog.diagnostics().isEmpty()) diagnostics.add(new Span("Замечаний нет"));
        var diagnosticReport = new Details("Диагностика каталога (" + diagnostics.getComponentCount() + ")", diagnostics);
        diagnosticReport.setId("permission-summary-diagnostics");
        var load = new Button("Обновить отчёт", event -> {
            ungrantedResults.removeAll();
            try {
                var definitions = ungranted.get();
                if (definitions.isEmpty()) ungrantedResults.add(new Span("Все определения имеют разрешающие гранты"));
                definitions.forEach(definition -> ungrantedResults.add(new Span(definition.key() + " — " + definition.operations())));
            } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(PermissionSummary.class).warn("Cannot load ungranted definitions", failure);
                ungrantedResults.add(new Span("Не удалось загрузить отчёт. Повторите попытку."));
            }
        });
        load.setId("permission-summary-load-ungranted");
        ungrantedResults.setPadding(false);
        var ungrantedContent = new VerticalLayout(load, ungrantedResults); ungrantedContent.setPadding(false);
        var ungrantedReport = new Details("Определения без выданных прав (вся система)", ungrantedContent);
        ungrantedReport.setId("permission-summary-ungranted");
        add(heading, explanation, empty, grid,
            missingReport, ungrantedReport, diagnosticReport);
        setFlexShrink(0, heading, explanation, empty, grid, missingReport, ungrantedReport, diagnosticReport);
    }

    public List<DraftEntry> changes() { return changes; }
    public List<DraftBlock> blocks() { return blocks; }
    public Grid<DraftBlock> grid() { return grid; }
    private VerticalLayout renderBlock(DraftBlock block, Consumer<PermissionGrantAddress> navigate) {
        var card = new VerticalLayout(); card.setPadding(false); card.setSpacing(false);
        card.addClassName("permission-draft-block"); card.setWidthFull();
        var area = new Span(block.area()); area.addClassName("permission-draft-area");
        var title = new Span(block.object()); title.addClassName("permission-draft-title");
        var identity = new HorizontalLayout(area, title); identity.setSpacing(false);
        identity.addClassName("permission-draft-identity");
        var open = new Button("Перейти к праву", event -> navigate.accept(block.address()));
        open.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY_INLINE);
        open.setAriaLabel("Перейти к праву: " + block.area() + " · " + block.object());
        var header = new HorizontalLayout(identity, open); header.setWidthFull(); header.setFlexGrow(1, identity);
        header.addClassName("permission-draft-header"); card.add(header);
        for (var entry : block.entries()) {
            var operation = new Span(entry.operation());
            var status = new Span(entry.after() ? "К назначению" : "К снятию");
            status.addClassName(entry.after() ? "permission-draft-add" : "permission-draft-remove");
            var line = new HorizontalLayout(operation, status); line.setWidthFull();
            line.addClassName("permission-draft-operation"); card.add(line);
            var outcome = new Span(entry.outcome()); outcome.addClassName("permission-draft-outcome"); card.add(outcome);
        }
        if (!block.dependency().isEmpty()) {
            var note = new Span(block.dependency()); note.addClassName("permission-draft-dependency"); card.add(note);
        }
        return card;
    }
    private void groupChanges() {
        var grouped = new LinkedHashMap<PermissionGrantAddress, List<DraftEntry>>();
        changes.forEach(entry -> grouped.computeIfAbsent(entry.address(), ignored -> new ArrayList<>()).add(entry));
        blocks = grouped.entrySet().stream().map(group -> {
            var entries = group.getValue(); var first = entries.getFirst(); String note = "";
            boolean writes = entries.stream().anyMatch(entry -> entry.flag() != PermissionBinding.Flag.READ);
            boolean scope = group.getKey().authority() == PermissionBinding.Authority.RLS
                && (catalog.scope(group.getKey().key()).isPresent() || group.getKey().key().equals("*"));
            if (scope && writes) {
                if (entries.stream().anyMatch(entry -> entry.flag() == PermissionBinding.Flag.READ && !entry.after()))
                    note = "При снятии чтения снимаются права на изменение и удаление записей.";
                else if (entries.stream().anyMatch(entry -> entry.flag() != PermissionBinding.Flag.READ && entry.after()))
                    note = "Для изменения и удаления записей требуется чтение.";
                else note = "Права на изменение и удаление можно снимать отдельно от чтения.";
            } else if (!scope && entries.size() > 1) note = "Прямые назначения операций можно изменять независимо.";
            return new DraftBlock(group.getKey(), first.area(), first.object(), entries, note);
        }).toList();
        grid.setItems(blocks);
    }
    public void refresh() {
        var snapshot = workspace.active().orElse(null);
        var subject = snapshot == null ? null : snapshot.subject();
        var patch = subject == null ? null : workspace.drafts().patch(subject.identity()).orElse(null);
        boolean changed = !Objects.equals(subject, renderedSubject) || !Objects.equals(patch, renderedPatch);
        if (changed) ungrantedResults.removeAll();
        if (changed || patch != null) {
            renderedSubject = subject; renderedPatch = patch;
            var labels = recordLabels(patch);
            var beforeStates = effectStates(patch, false);
            var afterStates = effectStates(patch, true);
            var result = new ArrayList<DraftEntry>();
            if (patch != null) for (var change : patch.changes()) {
                var address = change.address(); var before = PermissionDraftStore.flags(change.expectedRows());
                var scope = address.authority() == PermissionBinding.Authority.RLS ? catalog.scope(address.key()).orElse(null) : null;
                var objects = catalog.rows().filter(row -> row.columns().stream().anyMatch(column -> column.binding().authority() == address.authority()
                    && column.binding().key().equals(address.key()))).toList();
                String area = scope != null ? scopeArea(scope) : address.key().equals("*") ? "Все Области · глобальный доступ"
                    : String.join(", ", objects.stream().map(row -> areas.areaOf(row.id()).title()).distinct().toList());
                if (area.isBlank()) area = "Общие права";
                String title = scope == null ? String.join(", ", objects.stream().map(PermissionObjectRow::title).distinct().toList()) : scope.title();
                if (title.isBlank()) title = address.key().equals("*") ? "Все виды доступа к записям" : address.key();
                if (scope != null || address.key().equals("*")) title += " · " + (address.valueId() == null ? "Для всех записей, включая новые"
                    : labels.getOrDefault(address, "Запись удалена или недоступна"));
                for (var flag : PermissionBinding.Flag.values()) if (change.desiredFlags().containsKey(flag)) {
                    String operation = objects.stream().flatMap(row -> row.columns().stream()).filter(column -> column.binding().flag() == flag
                        && column.binding().authority() == address.authority() && column.binding().key().equals(address.key()))
                        .map(PermissionObjectRow.Column::title).findFirst().orElse(flagTitle(flag));
                    result.add(new DraftEntry(address, flag, area, title, operation, value(before, flag), change.desiredFlags().get(flag),
                        outcome(beforeStates.get(new StateKey(address, flag)), afterStates.get(new StateKey(address, flag)),
                            subject, change.desiredFlags().get(flag))));
                }
            }
            changes = List.copyOf(result); groupChanges();
        }
        heading.setText("Изменения к сохранению · " + changes.size() + " (ко всем областям)");
        empty.setVisible(changes.isEmpty()); grid.setVisible(!changes.isEmpty());
        var states = new HashMap<PermissionBinding, PermissionCellState>();
        if (snapshot != null) snapshot.cells().forEach(cell -> states.put(cell.binding(), cell));
        var absent = snapshot == null ? List.<PermissionObjectRow>of() : catalog.rows().filter(row -> row.columns().stream()
            .map(column -> states.get(column.binding())).filter(Objects::nonNull).noneMatch(PermissionCellState::effective)).toList();
        missingReport.setSummaryText("Объекты без эффективных прав выбранного субъекта (" + absent.size() + ")");
        missing.removeAll();
        if (absent.isEmpty()) missing.add(new Span("Таких объектов нет"));
        absent.forEach(row -> missing.add(new Span(areas.areaOf(row.id()).title() + " · " + row.title())));
    }

    private record StateKey(PermissionGrantAddress address, PermissionBinding.Flag flag) { }
    private Map<StateKey, PermissionCellState> effectStates(PermissionPatch patch, boolean draft) {
        var result = new HashMap<StateKey, PermissionCellState>();
        if (patch == null) return result;
        Consumer<PermissionStateService.Snapshot> collect = snapshot -> snapshot.cells().forEach(cell ->
            result.put(new StateKey(cell.address(), cell.binding().flag()), cell));
        collect.accept(workspace.summaryObjects(draft));
        var scopes = new LinkedHashMap<String, Set<Long>>();
        patch.changes().stream().map(PermissionPatch.Change::address)
            .filter(address -> address.authority() == PermissionBinding.Authority.RLS && catalog.scope(address.key()).isPresent())
            .forEach(address -> scopes.computeIfAbsent(address.key(), ignored -> new LinkedHashSet<>()).add(address.valueId()));
        if (patch.changes().stream().anyMatch(change -> change.address().key().equals("*")))
            catalog.scopes().stream().findFirst().ifPresent(scope -> scopes.computeIfAbsent(scope.id(), ignored -> new LinkedHashSet<>()).add(null));
        scopes.forEach((scope, ids) -> {
            if (ids.contains(null)) {
                var global = workspace.summaryScope(scope, List.of(), draft, true);
                collect.accept(global);
                global.cells().stream().filter(cell -> cell.address().key().equals(scope)).forEach(cell -> {
                    var wildcard = global.cells().stream().filter(other -> other.address().key().equals("*")
                        && other.binding().flag() == cell.binding().flag()).findFirst().orElse(null);
                    if (wildcard != null && wildcard.effective()) {
                        var sources = new ArrayList<>(cell.sources()); sources.addAll(wildcard.sources());
                        result.put(new StateKey(cell.address(), cell.binding().flag()), new PermissionCellState(cell.binding(), cell.address(),
                            cell.direct(), true, cell.editable(), cell.dirty(), sources, cell.explanation()));
                    }
                });
            }
            var values = ids.stream().filter(Objects::nonNull).toList();
            for (int offset = 0; offset < values.size(); offset += 500)
                collect.accept(workspace.summaryScope(scope, values.subList(offset, Math.min(offset + 500, values.size())), draft, false));
        });
        return result;
    }
    private static String outcome(PermissionCellState before, PermissionCellState after, SubjectRef subject, boolean assigning) {
        if (before == null || after == null) return "Результат доступа не определён";
        if (!before.effective() && after.effective()) return "Доступ появится";
        if (!after.effective()) return before.effective() ? "Доступ будет закрыт" : "Доступ не изменится";
        var roles = after.grantingRoles(subject);
        if (!roles.isEmpty()) return (assigning ? "Доступ уже есть через роль " : "Доступ сохранится через роль ")
            + roles.getFirst().title() + (roles.size() > 1 ? " и ещё " + (roles.size() - 1) : "");
        if (after.sources().stream().anyMatch(source -> source.kind() == PermissionContribution.Kind.SYSTEM_RULE))
            return "Доступ сохранится: системное правило";
        return "Доступ сохранится: общее назначение";
    }

    private String scopeArea(PermissionCatalog.Scope scope) {
        var related = areas.areasFor(scope);
        String titles = String.join(", ", related.stream().map(PermissionAreas.Area::title).toList());
        return related.size() > 1 ? "Общее: " + titles : titles.isBlank() ? "Общие права" : titles;
    }
    private Map<PermissionGrantAddress, String> recordLabels(PermissionPatch patch) {
        var labels = new HashMap<PermissionGrantAddress, String>(); if (patch == null) return labels;
        var idsByScope = new LinkedHashMap<String, Set<Long>>();
        patch.changes().stream().map(PermissionPatch.Change::address).filter(address -> address.authority() == PermissionBinding.Authority.RLS
            && address.valueId() != null && catalog.scope(address.key()).isPresent()).forEach(address ->
                idsByScope.computeIfAbsent(address.key(), ignored -> new LinkedHashSet<>()).add(address.valueId()));
        idsByScope.forEach((key, ids) -> {
            var scope = catalog.scope(key).orElseThrow();
            try { loadLabels(scope, ids, patch, labels); }
            catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(PermissionSummary.class).warn("Cannot load scope record labels for {}", key, failure);
                ids.forEach(id -> labels.put(new PermissionGrantAddress(PermissionBinding.Authority.RLS, key, id), "Не удалось загрузить название записи"));
            }
        });
        return labels;
    }
    private <T> void loadLabels(PermissionCatalog.Scope scope, Set<Long> ids, PermissionPatch patch, Map<PermissionGrantAddress, String> labels) {
        @SuppressWarnings("unchecked") Class<T> type = (Class<T>) scope.valueType();
        var requested = new ArrayList<>(ids);
        for (int offset = 0; offset < requested.size(); offset += 500) {
            var batch = Set.copyOf(requested.subList(offset, Math.min(offset + 500, requested.size())));
            var result = pages.entitiesWithPatch(patch.subject().identity(), scope.id(), type,
                (root, query, cb) -> root.get("id").in(batch), org.springframework.data.domain.PageRequest.of(0, 500), false,
                workspace.drafts().scope(patch.subject().identity(), scope.id()), patch);
            result.page().forEach(record -> {
                long id = ((Number) ((IdentifiableEntity<?>) record).getId()).longValue();
                labels.put(new PermissionGrantAddress(PermissionBinding.Authority.RLS, scope.id(), id), text(record, "getCode") + " · " + text(record, "getName"));
            });
        }
    }
    private static String text(Object record, String getter) {
        try { return Objects.toString(record.getClass().getMethod(getter).invoke(record), ""); }
        catch (ReflectiveOperationException failure) { throw new IllegalArgumentException("Scope source needs code/name", failure); }
    }
    private static boolean value(PermissionPatch.Flags flags, PermissionBinding.Flag flag) {
        return switch (flag) { case READ -> flags.read(); case UPDATE -> flags.update(); case DELETE -> flags.delete(); };
    }
    private static String flagTitle(PermissionBinding.Flag flag) {
        return switch (flag) { case READ -> "Чтение"; case UPDATE -> "Создание и изменение"; case DELETE -> "Удаление"; };
    }
}
