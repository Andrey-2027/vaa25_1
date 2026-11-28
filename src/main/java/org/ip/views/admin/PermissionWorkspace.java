package org.ip.views.admin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.router.BeforeLeaveEvent;
import com.vaadin.flow.router.BeforeLeaveObserver;
import com.vaadin.flow.spring.annotation.SpringComponent;
import java.util.*;
import java.util.function.Consumer;
import org.ip.application.access.*;
import org.ip.model.User;
import org.ip.model.Role;
import org.ip.persistence.access.PermissionScopePageService;
import org.ipro.filtergrid.TextFilter;
import org.ipro.form.Dirtyable;
import org.ipro.form.Savable;
import org.ipro.form.action.CrudAction;
import org.ipro.form.builtin.ListForm;
import org.ipro.form.coordinator.FormNavigator;
import org.ipro.rls.AccessGrant;
import org.springframework.context.annotation.Scope;

/** Subject shell with independent drafts, area contexts and lazy shared scope editors. */
@SpringComponent
@Scope("prototype")
public class PermissionWorkspace extends VerticalLayout implements Dirtyable, Savable, BeforeLeaveObserver {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(PermissionWorkspace.class);
    private final FormNavigator navigator;
    private final PermissionStateService states;
    private final PermissionPatchService patches;
    private final PermissionDraftStore drafts = new PermissionDraftStore();
    private final ListForm<User, Long> users;
    private final ListForm<Role, Long> roles;
    private final Tab usersTab = new Tab("Пользователи");
    private final Tab rolesTab = new Tab("Роли");
    private final Tabs tabs = new Tabs(usersTab, rolesTab);
    private final H3 title = new H3();
    private final Span subjectType = new Span();
    private final PermissionAssignedRoles assigned = new PermissionAssignedRoles(role -> navigateRole(role, null));
    private final HorizontalLayout otherDrafts = new HorizontalLayout();
    private final Span information = new Span();
    private final Span error = new Span();
    private final Button save = new Button("Сохранить", event -> doSave());
    private final Button cancel = new Button("Отменить", event -> cancelActive());
    private final Button refresh = new Button(VaadinIcon.REFRESH.create(), event -> reloadActive());
    private final HorizontalLayout rolePosition = new HorizontalLayout();
    private final Tab objectsTab = new Tab("Объекты");
    private final Tab summaryTab = new Tab("Изменения прав");
    private final Tab recordsTab = new Tab("Доступ к записям");
    private final Tabs sections = new Tabs(objectsTab, recordsTab, summaryTab);
    private final ComboBox<PermissionAreas.Area> areaChoice = new ComboBox<>();
    private final HorizontalLayout areaLine = new HorizontalLayout(new Span("Область:"), areaChoice);
    private PermissionAreas areas;
    private PermissionScopeBrowser scopeBrowser;
    private final VerticalLayout content = new VerticalLayout();
    private final VerticalLayout pageHost = new VerticalLayout();
    private final Button sourcesCommand = new Button("Источники доступа");
    private final HorizontalLayout sectionBar = new HorizontalLayout(sections, sourcesCommand);
    private final PermissionSourcesPanel sourcesPanel;
    private PermissionCell selectedCell;
    private final VerticalLayout empty = new VerticalLayout();
    private final Map<Tab, Component> sectionBodies = new LinkedHashMap<>();
    private final Set<SubjectRef.Identity> conflicts = new HashSet<>();
    private final HorizontalLayout conflictActions = new HorizontalLayout();
    private final List<Consumer<PermissionStateService.Snapshot>> listeners = new ArrayList<>();
    private PermissionStateService.Snapshot active;
    private PermissionObjectMatrix objectMatrix;
    private PermissionSummary summary;
    private boolean refreshing;
    private boolean rolePositioned;
    private record ReturnPoint(SubjectRef subject, Runnable restore) { }
    private final Deque<ReturnPoint> returnSubjects = new ArrayDeque<>();
    private final Button returnToSubject = new Button("Вернуться", event -> returnFromRole());
    private Consumer<PermissionGrantAddress> revealPermission = address -> { };

    @org.springframework.beans.factory.annotation.Autowired
    public PermissionWorkspace(FormNavigator coordinator, PermissionStateService states, PermissionPatchService patches,
                                PermissionWorkspaceUpdates updates, PermissionCatalogService catalogs,
                                org.ip.service.AccessGrantAdminService administration, PermissionScopePageService pages) {
        this(coordinator, states, patches, updates);
        var catalog = catalogs.catalog();
        var matrix = new PermissionObjectMatrix(this, catalog);
        objectMatrix = matrix; matrix.setActive(false);
        content.add(matrix);
        content.setFlexGrow(1, matrix);
        areas = new PermissionAreas(catalog);
        scopeBrowser = new PermissionScopeBrowser(areas,
            scope -> createScopeEditor(catalog, scope, pages, () -> selectSection(objectsTab)), this::clearCellSelection);
        sectionBodies.put(recordsTab, scopeBrowser); pageHost.add(scopeBrowser);
        areaChoice.setItems(areas.choices()); areaChoice.setItemLabelGenerator(PermissionAreas.Area::title);
        areaChoice.setAriaLabel("Прикладная Область");
        areaChoice.setAllowCustomValue(false); areaChoice.setId("permission-area"); areaChoice.setWidth("24em");
        areaChoice.addValueChangeListener(event -> {
            if (event.getValue() == null) { areaChoice.setValue(event.getOldValue()); return; }
            clearCellSelection(); matrix.area(event.getValue()); scopeBrowser.area(event.getValue()); showSection();
        });
        areaChoice.setValue(areas.get(PermissionAreas.COMMON));
        matrix.setScopeNavigation(id -> openScope(id, null));
        revealPermission = address -> {
            if (address.authority() == PermissionBinding.Authority.RLS && catalog.scope(address.key()).isPresent()) openScope(address.key(), address.valueId());
            else {
                catalog.rows().filter(row -> row.columns().stream().anyMatch(column -> column.binding().key().equals(address.key())))
                    .findFirst().ifPresent(row -> areaChoice.setValue(areas.areaOf(row.id())));
                selectSection(objectsTab); matrix.reveal(address.key());
            }
        };
        pageHost.remove(sectionBodies.get(summaryTab));
        summary = new PermissionSummary(this, catalog, areas, pages, administration::ungrantedDefinitions, this::reveal);
        sectionBodies.put(summaryTab, summary); pageHost.add(summary); showSection();
    }

    public void reveal(PermissionGrantAddress address) {
        clearCellSelection();
        if (address.key().equals("*") && scopeBrowser != null) {
            String id = scopeBrowser.selected();
            if (id == null) id = areas.all().stream().flatMap(area -> areas.scopes(area).stream()).findFirst()
                .map(PermissionCatalog.Scope::id).orElse(null);
            if (id != null) { openScope(id, null); scopeBrowser.current().reveal(null); }
        } else {
            revealPermission.accept(address);
            if (address.authority() == PermissionBinding.Authority.RLS && address.valueId() == null
                && scopeBrowser != null && address.key().equals(scopeBrowser.selected()) && scopeBrowser.current() != null)
                scopeBrowser.current().reveal(null);
        }
    }

    public void selectArea(String id) { areaChoice.setValue(areas.get(id)); }
    public PermissionAreas.Area selectedArea() { return areaChoice.getValue(); }
    public void openScope(String id, Long valueId) {
        var scope = areas.choices().stream().filter(area -> areas.scopes(area).stream().anyMatch(value -> value.id().equals(id)))
            .filter(area -> area.equals(selectedArea())).findFirst().orElseGet(() -> areas.all().stream()
                .filter(area -> areas.scopes(area).stream().anyMatch(value -> value.id().equals(id))).findFirst().orElseThrow());
        areaChoice.setValue(scope); scopeBrowser.open(id); selectSection(recordsTab);
        if (valueId != null) scopeBrowser.current().reveal(valueId);
    }

    PermissionStateService.Snapshot summaryObjects(boolean draft) {
        var subject = active.subject();
        return draft ? states.objectsWithDraft(subject.identity(), drafts.patch(subject.identity()).orElse(null)) : states.objects(subject.identity());
    }
    PermissionStateService.Snapshot summaryScope(String scope, List<Long> ids, boolean draft, boolean global) {
        var identity = active.subject().identity();
        var patch = draft ? drafts.patch(identity).orElse(null) : null;
        return global ? states.globalScope(identity, scope, patch)
            : states.scopeWithPatch(identity, scope, ids, draft ? drafts.scope(identity, scope) : Map.of(), patch);
    }

    private <T> PermissionScopeEditor<T> createScopeEditor(PermissionCatalog catalog, PermissionCatalog.Scope scope,
            PermissionScopePageService pages, Runnable back) {
        @SuppressWarnings("unchecked") Class<T> type = (Class<T>) scope.valueType();
        return new PermissionScopeEditor<>(this, catalog, scope, type, pages, states, back);
    }

    public PermissionWorkspace(FormNavigator coordinator, PermissionStateService states, PermissionPatchService patches,
                                PermissionWorkspaceUpdates updates) {
        this.navigator = coordinator; this.states = states; this.patches = patches;
        sourcesPanel = new PermissionSourcesPanel(this, this::navigateRole, sourcesCommand::focus);
        users = coordinator.createListForm(User.class); roles = coordinator.createListForm(Role.class);
        for (var list : List.of(users, roles)) {
            list.setSizeFull(); list.getFilterGrid().setCompact(true);
            list.configureCommands(commands -> {
                commands.panel(CrudAction.CREATE.id(), CrudAction.EDIT.id());
                commands.command(CrudAction.CREATE.id()).iconOnly();
                commands.command(CrudAction.EDIT.id()).iconOnly();
            });
            list.getGrid().setSelectionMode(com.vaadin.flow.component.grid.Grid.SelectionMode.SINGLE);
        }
        users.getGrid().asSingleSelect().addValueChangeListener(event -> {
            if (tabs.getSelectedTab() == usersTab && !refreshing)
                select(event.getValue() == null ? null : SubjectRef.of(event.getValue()).identity());
        });
        roles.getGrid().asSingleSelect().addValueChangeListener(event -> {
            if (tabs.getSelectedTab() == rolesTab && !refreshing)
                select(event.getValue() == null ? null : SubjectRef.of(event.getValue()).identity());
        });
        tabs.addSelectedChangeListener(event -> {
            boolean user = tabs.getSelectedTab() == usersTab;
            users.setVisible(user); roles.setVisible(!user);
            rolePosition.setVisible(!user && rolePositioned);
            if (!refreshing) select(user
                ? Optional.ofNullable(users.getSelectedItem()).map(SubjectRef::of).map(SubjectRef::identity).orElse(null)
                : Optional.ofNullable(roles.getSelectedItem()).map(SubjectRef::of).map(SubjectRef::identity).orElse(null));
        });
        users.getGrid().getDataProvider().addDataProviderListener(event -> dataChanged(true));
        roles.getGrid().getDataProvider().addDataProviderListener(event -> dataChanged(false));
        var allRoles = new Button("Показать все", event -> clearRolePosition()); allRoles.setId("permission-all-roles");
        allRoles.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE);
        rolePosition.add(new Span("Показана одна роль"), allRoles);
        rolePosition.setId("permission-role-position"); rolePosition.addClassName("permission-workspace-notice");
        var left = new VerticalLayout(tabs, rolePosition, users, roles);
        left.addClassName("permission-workspace-subjects"); left.setSizeFull(); left.setPadding(false);
        left.setFlexGrow(1, users, roles); left.setFlexShrink(0, tabs, rolePosition); roles.setVisible(false);

        title.setId("permission-subject-title"); subjectType.setId("permission-subject-type");
        var identity = new HorizontalLayout(title, subjectType, assigned);
        identity.addClassName("permission-workspace-identity");
        save.setId("permission-save"); save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        cancel.setId("permission-cancel"); refresh.setId("permission-refresh");
        refresh.setTooltipText("Перечитать сохранённые права"); refresh.setAriaLabel("Перечитать сохранённые права");
        refresh.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ICON);
        returnToSubject.setId("permission-return");
        assigned.setId("permission-assigned-roles"); assigned.addClassName("permission-workspace-chips");
        otherDrafts.setId("permission-other-drafts"); otherDrafts.addClassName("permission-workspace-chips");
        var header = new HorizontalLayout(identity, returnToSubject, refresh, cancel, save);
        header.addClassName("permission-workspace-header"); header.setWidthFull(); header.setFlexGrow(1, identity);
        information.setId("permission-information"); information.addClassName("permission-workspace-notice");
        information.getElement().setAttribute("role", "status");
        error.setId("permission-error"); error.addClassName("permission-workspace-error");
        error.getElement().setAttribute("role", "alert");
        var resume = new Button("Вернуться к изменениям", event -> {
            if (active != null) conflicts.remove(active.subject().identity());
            clearMessages(); showState();
        });
        var discard = new Button("Отменить изменения этого субъекта и перечитать", event -> cancelActive());
        discard.setId("permission-conflict-discard"); conflictActions.add(resume, discard);
        conflictActions.setId("permission-conflict-actions"); conflictActions.setWrap(true);
        sections.setId("permission-sections");
        content.setPadding(false); content.setSizeFull(); content.addClassName("permission-workspace-page");
        // The catalogue constructor installs the summary projection after the shell is ready.
        var summary = new VerticalLayout(new H3("Изменения прав"),
            new Span("Изменения сохраняются только для выбранного пользователя или роли."));
        summary.setPadding(false); summary.setId("permission-summary");
        sectionBodies.put(objectsTab, content); sectionBodies.put(summaryTab, summary);
        pageHost.add(content, summary); pageHost.setPadding(false); pageHost.setSizeFull();
        pageHost.addClassName("permission-workspace-pages");
        sections.addSelectedChangeListener(event -> {
            clearCellSelection();
            if ((sections.getSelectedTab() == objectsTab || sections.getSelectedTab() == summaryTab) && active != null) reloadActive(); else showSection();
        });
        sourcesCommand.setId("permission-sources-command"); sourcesCommand.setEnabled(false);
        sourcesCommand.setTooltipText("Выберите ячейку и откройте источники её доступа");
        sourcesCommand.addClickListener(event -> { if (selectedCell != null) sourcesPanel.open(selectedCell, false); });
        sectionBar.setWidthFull(); sectionBar.setFlexGrow(1, sections); sectionBar.addClassName("permission-section-tools");
        empty.setId("permission-empty"); empty.setPadding(false);
        empty.add(new H3("Выберите пользователя или роль слева"),
            new Span("Права пользователя складываются из личных назначений и прав его ролей."),
            new Span("Снятие личного назначения сохраняет доступ, если его даёт роль."),
            new Span("Явных запретов нет. Чтобы закрыть доступ, уберите все разрешающие источники."));
        areaLine.setAlignItems(Alignment.CENTER); areaLine.addClassName("permission-area-line");
        areaLine.setWidthFull(); areaChoice.getStyle().set("min-width", "0");
        var right = new VerticalLayout(header, otherDrafts, information, error, conflictActions,
            empty, areaLine, sectionBar, pageHost, sourcesPanel);
        right.setSizeFull(); right.addClassName("permission-workspace-main");
        right.setFlexShrink(0, header, otherDrafts, information, error, conflictActions, empty, areaLine, sectionBar, sourcesPanel);
        right.setFlexGrow(1, pageHost);
        var split = new SplitLayout(left, right); split.setSizeFull(); split.setSplitterPosition(22);
        split.addClassName("permission-workspace-split");
        add(split); setSizeFull(); setPadding(false); setFlexGrow(1, split); addClassName("permission-workspace");
        addAttachListener(event -> {
            var ui = event.getUI();
            var registration = updates.subscribe(() -> ui.access(() -> {
                var identityBeforeRefresh = active == null ? null : active.subject().identity();
                refreshing = true;
                try { users.refresh(); roles.refresh(); }
                finally { refreshing = false; }
                if (identityBeforeRefresh != null) select(identityBeforeRefresh);
            }));
            // Remove this attachment's subscription, rather than accumulating detach listeners.
            var detachRegistration = new com.vaadin.flow.shared.Registration[1];
            detachRegistration[0] = addDetachListener(detach -> { registration.remove(); detachRegistration[0].remove(); });
            reloadActive();
        });
        showState(); showSection();
    }

    private void selectSection(Tab tab) {
        if (sections.getSelectedTab() == tab) showSection(); else sections.setSelectedTab(tab);
    }
    private void showSection() {
        if (objectMatrix != null) objectMatrix.setActive(active != null && sections.getSelectedTab() == objectsTab);
        sectionBodies.values().forEach(body -> body.setVisible(false));
        if (active == null) return;
        var tab = sections.getSelectedTab();
        var body = sectionBodies.get(tab);
        if (body != null) {
            body.setVisible(true);
            if (body instanceof PermissionScopeEditor<?> editor) {
                try { editor.refresh(); }
                catch (RuntimeException failure) { reportError("Не удалось обновить права на записи. Повторите попытку.", failure); }
            }
            if (body instanceof PermissionScopeBrowser browser) {
                try { browser.refresh(); }
                catch (RuntimeException failure) { reportError("Не удалось обновить права на записи. Повторите попытку.", failure); }
            }
            if (body instanceof PermissionSummary projection) {
                try { projection.refresh(); }
                catch (RuntimeException failure) { reportError("Не удалось обновить сводку. Перечитайте права и повторите попытку.", failure); }
            }
        }
    }
    private void clearMessages() { error.setText(""); information.setText(""); }
    private void reportError(String message, RuntimeException failure) {
        LOG.warn(message, failure); error.setText(message); error.setVisible(true);
    }
    public void select(SubjectRef.Identity identity) {
        clearMessages();
        if (active == null || !active.subject().identity().equals(identity)) clearCellSelection();
        try { active = identity == null ? null : states.objectsWithDraft(identity, drafts.patch(identity).orElse(null)); }
        catch (RuntimeException failure) { active = null; reportError("Не удалось загрузить пользователя или роль. Проверьте, существует ли запись, и повторите выбор.", failure); }
        if (active == null) clearCellSelection();
        showState(); listeners.forEach(listener -> listener.accept(active)); showSection(); refreshExplainedCell();
    }
    public void reloadActive() { if (active != null) select(active.subject().identity()); }
    private void dataChanged(boolean userListChanged) {
        if (refreshing) return;
        refreshing = true;
        try {
            if (userListChanged) users.getGrid().deselectAll(); else roles.getGrid().deselectAll();
            if (userListChanged == (tabs.getSelectedTab() == usersTab)) { active = null; clearMessages(); clearCellSelection(); }
        } finally { refreshing = false; }
        showState(); listeners.forEach(listener -> listener.accept(active)); showSection();
    }
    private void showState() {
        boolean selected = active != null;
        returnToSubject.setVisible(!returnSubjects.isEmpty());
        if (!returnSubjects.isEmpty()) returnToSubject.setText("← Вернуться к " + returnSubjects.peek().subject().title());
        title.setText(selected ? active.subject().title() : "");
        subjectType.setText(selected ? (active.subject().type() == AccessGrant.SubjectType.USER ? "пользователь" : "роль") : "");
        boolean user = selected && active.subject().type() == AccessGrant.SubjectType.USER;
        assigned.setVisible(user);
        if (user) {
            assigned.roles(active.roles());
        }
        otherDrafts.removeAll();
        var others = drafts.dirtySubjects().stream().filter(id -> !selected || !id.equals(active.subject().identity()))
            .map(id -> drafts.patch(id).orElseThrow().subject())
            .sorted(Comparator.comparing(SubjectRef::title).thenComparing(subject -> subject.type().name()).thenComparingLong(SubjectRef::id)).toList();
        otherDrafts.setVisible(!others.isEmpty());
        if (!others.isEmpty()) {
            otherDrafts.add(new Span("Не сохранено также у:"));
            others.forEach(subject -> {
                var chip = chip(subject.title()); chip.setAriaLabel("Открыть черновик: " + subject.title());
                chip.addClickListener(event -> displaySubject(subject)); otherDrafts.add(chip);
            });
        }
        int count = selected ? drafts.changeCount(active.subject().identity()) : 0;
        save.setText("Сохранить · " + count); save.setVisible(count > 0); cancel.setVisible(count > 0);
        refresh.setEnabled(selected); areaLine.setVisible(selected); sectionBar.setVisible(selected); sections.setVisible(selected); pageHost.setVisible(selected); empty.setVisible(!selected);
        rolePosition.setVisible(tabs.getSelectedTab() == rolesTab && rolePositioned);
        boolean conflict = selected && conflicts.contains(active.subject().identity());
        if (conflict) error.setText("Пакет прав не сохранён: права изменены другим администратором. Черновик сохранён. "
            + "Вернитесь к изменениям либо отмените изменения этого субъекта и перечитайте права; нужные правки внесите вручную.");
        conflictActions.setVisible(conflict);
        error.setVisible(!error.getText().isBlank()); information.setVisible(!information.getText().isBlank());
    }
    private static Button chip(String text) {
        var button = new Button(text); button.addClassName("permission-workspace-chip");
        button.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY); return button;
    }
    private void displaySubject(SubjectRef subject) {
        displaySubject(subject, true);
    }
    private void displaySubject(SubjectRef subject, boolean resetUserFilters) {
        refreshing = true;
        try {
            boolean user = subject.type() == AccessGrant.SubjectType.USER;
            tabs.setSelectedTab(user ? usersTab : rolesTab); users.setVisible(user); roles.setVisible(!user);
            if (user) {
                if (resetUserFilters) {
                    users.clearVisualFilter(); users.clearContextFilter();
                    var filter = users.getFilterGrid().getColumnFilter("username");
                    if (filter instanceof TextFilter<?> text) text.getTextField().clear();
                }
                var row = new User(); row.setId(subject.id()); row.setUsername(subject.subjectKey()); users.getGrid().select(row);
            } else {
                roles.clearVisualFilter(); roles.clearContextFilter();
                var filter = roles.getFilterGrid().getColumnFilter("name");
                if (filter instanceof TextFilter<?> text) text.getTextField().clear();
                roles.setContextFilter((root, query, cb) -> cb.equal(root.get("id"), subject.id()));
                var row = new Role(subject.subjectKey()); row.setId(subject.id()); roles.getGrid().select(row); rolePositioned = true;
            }
        } finally { refreshing = false; }
        select(subject.identity());
    }
    private void clearRolePosition() {
        var subject = active == null ? null : active.subject();
        refreshing = true;
        try { roles.clearContextFilter(); rolePositioned = false; }
        finally { refreshing = false; }
        if (subject != null) select(subject.identity()); else showState();
    }
    private Runnable capturePageContext() {
        var savedArea = selectedArea();
        var selected = sections.getSelectedTab();
        var restorers = new LinkedHashMap<Tab, Runnable>();
        sectionBodies.forEach((tab, body) -> {
            if (body instanceof PermissionScopeBrowser browser) restorers.put(tab, browser.captureContext());
            if (body instanceof PermissionScopeEditor<?> editor) restorers.put(tab, editor.captureContext());
            else if (tab == objectsTab) {
                var callbacks = content.getChildren().filter(component -> component instanceof PermissionObjectMatrix)
                    .map(component -> ((PermissionObjectMatrix) component).captureContext()).toList();
                restorers.put(tab, () -> callbacks.forEach(Runnable::run));
            }
        });
        return () -> {
            if (savedArea != null) areaChoice.setValue(savedArea);
            restorers.forEach((tab, restore) -> { if (tab != selected) restore.run(); });
            selectSection(selected); restorers.getOrDefault(selected, () -> { }).run();
        };
    }
    /** Role identity is supplied by provenance, never parsed from a label or looked up by name. */
    public void navigateRole(SubjectRef role, PermissionGrantAddress address) {
        if (role.type() != AccessGrant.SubjectType.ROLE) throw new IllegalArgumentException("Expected role");
        if (active != null && !active.subject().identity().equals(role.identity()))
            returnSubjects.push(new ReturnPoint(active.subject(), capturePageContext()));
        displaySubject(role);
        if (active == null) return;
        information.setText("Открыта роль «" + active.subject().title() + "». Фильтры списка ролей сброшены."); showState();
        roles.getGrid().scrollToStart(); roles.getGrid().getElement().callJsFunction("focus");
        if (address != null) revealPermission.accept(address);
    }
    public void returnFromRole() {
        if (returnSubjects.isEmpty()) return;
        var target = returnSubjects.pop(); displaySubject(target.subject(), false);
        if (active != null) target.restore().run();
    }
    public void change(PermissionGrantAddress address, PermissionBinding.Flag flag, boolean enabled) {
        if (active == null) throw new IllegalStateException("Select a subject first");
        var subject = active.subject();
        var prior = drafts.patch(subject.identity()).stream().flatMap(patch -> patch.changes().stream())
            .filter(change -> change.address().equals(address)).findFirst();
        var baseline = prior.map(PermissionPatch.Change::expectedRows).orElseGet(() -> patches.baseline(subject, address));
        drafts.change(subject, address, flag, enabled, baseline); showState();
        if (summary != null && sections.getSelectedTab() == summaryTab) reloadActive();
    }
    @Override public boolean doSave() {
        if (active == null) return !isDirty();
        var identity = active.subject().identity();
        try {
            var patch = drafts.patch(identity);
            if (patch.isPresent()) { patches.save(patch.get()); drafts.saved(identity); }
            conflicts.remove(identity); select(identity);
            if (com.vaadin.flow.component.UI.getCurrent() != null) Notification.show("Права сохранены");
            // Savable is also used by the outer tab-close guard: other drafts must keep it open.
            return !isDirty();
        } catch (RuntimeException failure) {
            if (isConflict(failure)) conflicts.add(identity);
            reportError("Не удалось сохранить права. Пакет не сохранён, черновик оставлен. Повторите попытку.", failure);
            showState(); return false;
        }
    }
    private static boolean isConflict(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof PermissionPatchService.Conflict || cause instanceof org.springframework.dao.OptimisticLockingFailureException
                    || cause instanceof jakarta.persistence.OptimisticLockException) return true;
        return false;
    }
    public void cancelActive() {
        if (active == null) return;
        var identity = active.subject().identity(); drafts.cancel(identity); conflicts.remove(identity); reloadActive();
    }
    @Override public boolean isDirty() { return !drafts.dirtySubjects().isEmpty(); }
    @Override public String getCloseConfirmMessage() {
        return "Есть черновики прав у " + drafts.dirtySubjects().size()
            + " субъектов. Сохранение относится только к выбранному субъекту. Вернитесь к остальным изменениям либо явно откажитесь от них.";
    }
    @Override public void beforeLeave(BeforeLeaveEvent event) {
        if (!isDirty()) return;
        var navigation = event.postpone(); var dialog = new Dialog();
        dialog.setHeaderTitle("Несохранённые права"); dialog.add(new Span(getCloseConfirmMessage()));
        dialog.getFooter().add(new Button("Сохранить текущего", click -> { if (doSave() && !isDirty()) { dialog.close(); navigation.proceed(); } }),
            new Button("Вернуться к изменениям", click -> dialog.close()),
            new Button("Отказаться от всех изменений", click -> {
                drafts.dirtySubjects().forEach(drafts::cancel); conflicts.clear(); dialog.close(); navigation.proceed();
            }));
        dialog.open();
    }
    public Optional<PermissionStateService.Snapshot> active() { return Optional.ofNullable(active); }
    public PermissionDraftStore drafts() { return drafts; }
    /** Objects page, retained while a scope tab is active. */
    public VerticalLayout content() { return content; }
    public PermissionCell permissionCell(PermissionCell.Context context, SubjectRef subject, PermissionCellState state, Consumer<Boolean> change) {
        var holder = new PermissionCell[1];
        var cell = new PermissionCell(context, subject, state, enabled -> {
            if (active == null || !active.subject().identity().equals(subject.identity())) return;
            try {
                change.accept(enabled);
                var next = resolveCellState(holder[0]);
                if (!next.equals(holder[0].state())) holder[0].setState(next);
                refreshExplainedCell();
            } catch (RuntimeException failure) { reportError("Не удалось обновить состояние права. Перечитайте права и проверьте черновик.", failure); }
        }, selected -> {
            if (active != null && active.subject().identity().equals(selected.subject().identity())) {
                selectedCell = selected; sourcesCommand.setEnabled(true);
                sourcesCommand.setAriaLabel("Источники доступа: " + selected.context().label());
                sourcesCommand.setTooltipText("Источники доступа: " + selected.context().label());
            }
        }, inspected -> {
            if (active != null && active.subject().identity().equals(inspected.subject().identity())) sourcesPanel.open(inspected, true);
        }, this::updateSourceCell);
        holder[0] = cell; return cell;
    }
    private void updateSourceCell(PermissionCell cell) {
        if (selectedCell != null && selectedCell.sameCell(cell) && (cell.isAttached() || !selectedCell.isAttached())) selectedCell = cell;
        sourcesPanel.update(cell);
    }
    public void clearCellSelection() {
        selectedCell = null; sourcesCommand.setEnabled(false); sourcesPanel.hide();
        sourcesCommand.setAriaLabel("Источники доступа");
        sourcesCommand.setTooltipText("Выберите ячейку и откройте источники её доступа");
    }
    private PermissionCellState resolveCellState(PermissionCell cell) {
        if (active == null || !active.subject().identity().equals(cell.subject().identity())) return cell.state();
        var address = cell.state().address(); var binding = cell.state().binding();
        var object = active.cells().stream().filter(value -> value.binding().equals(binding) && value.address().equals(address)).findFirst();
        if (cell.context().scopeId() == null && object.isPresent()) return object.get();
        if (cell.context().scopeId() == null) return cell.state();
        var identity = active.subject().identity(); var patch = drafts.patch(identity).orElse(null);
        var snapshot = address.valueId() == null ? states.globalScope(identity, cell.context().scopeId(), patch)
            : states.scopeWithPatch(identity, cell.context().scopeId(), List.of(address.valueId()), drafts.scope(identity, cell.context().scopeId()), patch);
        return snapshot.cells().stream().filter(value -> value.binding().equals(binding) && value.address().equals(address)).findFirst().orElse(cell.state());
    }
    private void refreshExplainedCell() {
        var cell = sourcesPanel.current(); if (cell == null || active == null) return;
        try { var next = resolveCellState(cell); if (!next.equals(cell.state())) cell.setState(next); }
        catch (RuntimeException failure) { reportError("Не удалось обновить источники доступа. Повторите запрос.", failure); }
    }
    public void addSubjectListener(Consumer<PermissionStateService.Snapshot> listener) { listeners.add(listener); }
    public ListForm<User, Long> userList() { return users; }
    public ListForm<Role, Long> roleList() { return roles; }
}
