package org.ip.application.access;

import com.vaadin.flow.component.dependency.CssImport;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import java.util.*;
import org.ip.model.User;
import org.ip.model.Role;
import org.ip.model.Branch;
import org.ip.persistence.access.PermissionScopePageService;
import org.ip.views.admin.PermissionWorkspace;
import org.ip.views.admin.PermissionWorkspaceUpdates;
import org.ipro.form.coordinator.FormNavigator;
import org.ipro.rls.c5.C5Operation;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Browser-only fixture: actual Z1 shell and matrix, simulated services, no database. */
@CssImport("./themes/default/styles.css")
public class PermissionWorkspaceZ1Preview extends VerticalLayout {
    private static final class Warehouse { }
    private static final class Production { }
    private final Map<SubjectRef.Identity, Map<PermissionGrantAddress, PermissionPatch.Flags>> saved = new HashMap<>();
    private final List<User> users = new ArrayList<>();
    private final List<Role> roles = new ArrayList<>();
    private final PermissionCatalog catalog;

    public PermissionWorkspaceZ1Preview() {
        setSizeFull(); setPadding(false);
        var admin = new Role("ADMIN"); admin.setId(1L); roles.add(admin);
        var operator = new Role("Оператор производства с длинным названием роли"); operator.setId(2L); roles.add(operator);
        for (long roleId = 3; roleId <= 10; roleId++) {
            var role = new Role("Тестовая роль " + roleId); role.setId(roleId); roles.add(role);
        }
        long id = 0;
        for (String name : List.of("admin", "manager", "viewer")) {
            var user = new User(name, "fixture"); user.setId(++id); user.setRoles(new HashSet<>(roles)); users.add(user);
        }
        var row = new PermissionObjectRow("users", PermissionObjectRow.Kind.ENTITY, "Пользователи", User.class,
            "directory", 0, columns("ENTITY:fixture-user", PermissionBinding.Authority.C5), List.of("BRANCH", "JOURNAL"));
        var directory = new ArrayList<PermissionObjectRow>(); directory.add(row);
        directory.add(new PermissionObjectRow("api-users", PermissionObjectRow.Kind.API, "Пользователи — API v1: список", User.class,
            "directory", 1, List.of(columns("REST:fixture-user:v1:LIST", PermissionBinding.Authority.C5).getFirst()), List.of("BRANCH")));
        var production = new ArrayList<PermissionObjectRow>();
        for (int i = 1; i <= 120; i++) {
            String group = i <= 60 ? "directory" : "production";
            var object = new PermissionObjectRow("object-" + i, PermissionObjectRow.Kind.TECHNICAL,
                String.format(Locale.ROOT, "Объект %03d · Полное длинное название для проверки прокрутки", i), null, group, i,
                columns("ENTITY:fixture-" + i, PermissionBinding.Authority.C5), List.of("BRANCH"));
            (i <= 60 ? directory : production).add(object);
        }
        production.add(new PermissionObjectRow("settings", PermissionObjectRow.Kind.SETTINGS, "Настройки — Производство", null,
            "production", 999, List.of(columns("SETTINGS:fixture", PermissionBinding.Authority.RLS).get(1)), List.of()));
        var scopes = new ArrayList<PermissionCatalog.Scope>();
        scopes.add(new PermissionCatalog.Scope("BRANCH", "Филиалы", Branch.class, columns("BRANCH", PermissionBinding.Authority.RLS), List.of(row.id(), "object-61")));
        scopes.add(new PermissionCatalog.Scope("JOURNAL", "Журналы", Branch.class, columns("JOURNAL", PermissionBinding.Authority.RLS), List.of(row.id())));
        for (int i = 3; i <= 20; i++) scopes.add(new PermissionCatalog.Scope("EXAMPLE-" + i, "Тестовое ограничение " + i,
            Branch.class, columns("EXAMPLE-" + i, PermissionBinding.Authority.RLS), List.of(row.id())));
        var common = new PermissionObjectRow("common", PermissionObjectRow.Kind.ACTION, "Общее действие", null, "aux:actions", 0,
            List.of(columns("ACTION:fixture", PermissionBinding.Authority.C5).get(1)), List.of());
        catalog = new PermissionCatalog(List.of(new PermissionCatalog.Group("directory", "Склад", null, Warehouse.class, 0, directory),
                new PermissionCatalog.Group("documents", "Документы", null, null, 1, List.of()),
                new PermissionCatalog.Group("production", "Производство", "documents", Production.class, 0, production),
                new PermissionCatalog.Group("aux:actions", "Действия", null, null, 0, List.of(common), true)), scopes, List.of());
        var navigator = mock(FormNavigator.class);
        when(navigator.createListForm(User.class)).thenAnswer(call -> list(User.class, users, "username"));
        when(navigator.createListForm(Role.class)).thenAnswer(call -> list(Role.class, roles, "name"));
        var catalogs = mock(PermissionCatalogService.class); when(catalogs.catalog()).thenReturn(catalog);
        var states = mock(PermissionStateService.class);
        when(states.objects(any())).thenAnswer(call -> snapshot(call.getArgument(0),
            catalog.rows().flatMap(value -> value.columns().stream()).toList(), null));
        when(states.objectsWithDraft(any(), nullable(PermissionPatch.class))).thenAnswer(call -> snapshot(call.getArgument(0),
            catalog.rows().flatMap(value -> value.columns().stream()).toList(), call.getArgument(1)));
        when(states.globalScope(any(), anyString(), nullable(PermissionPatch.class))).thenAnswer(call -> snapshot(call.getArgument(0),
            catalog.scope(call.getArgument(1)).orElseThrow().columns(), call.getArgument(2)));
        var patches = mock(PermissionPatchService.class);
        when(patches.baseline(any(), any())).thenAnswer(call -> {
            SubjectRef subject = call.getArgument(0); PermissionGrantAddress address = call.getArgument(1);
            var flags = saved.getOrDefault(subject.identity(), Map.of()).get(address);
            return flags == null ? List.of() : List.of(new PermissionPatch.Snapshot(1L, 0L, flags));
        });
        when(patches.save(any())).thenAnswer(call -> {
            PermissionPatch patch = call.getArgument(0);
            var grants = saved.computeIfAbsent(patch.subject().identity(), ignored -> new HashMap<>());
            patch.changes().forEach(change -> grants.put(change.address(),
                grants.getOrDefault(change.address(), new PermissionPatch.Flags(false, false, false)).apply(change.desiredFlags())));
            return new PermissionPatchService.Saved(patch.subject(), patch.changes().stream().map(PermissionPatch.Change::address).toList());
        });
        var pages = mock(PermissionScopePageService.class);
        when(pages.entitiesWithPatch(any(), anyString(), any(), any(), any(), anyBoolean(), anyMap(), nullable(PermissionPatch.class)))
            .thenAnswer(call -> new PermissionScopePageService.EntityPage<>(org.springframework.data.domain.Page.empty(call.getArgument(4)),
                snapshot(call.getArgument(0), List.of(), call.getArgument(7))));
        var administration = mock(org.ip.service.AccessGrantAdminService.class);
        when(administration.ungrantedDefinitions()).thenReturn(List.of());
        var workspace = new PermissionWorkspace(navigator, states, patches, new PermissionWorkspaceUpdates(), catalogs, administration, pages);
        var notice = new Span("З6 · синтетический просмотр: 10 ролей, 2 Области, 20 ограничений; каталог значений пуст. Рабочая БД не используется.");
        var dark = new com.vaadin.flow.component.checkbox.Checkbox("Тёмная тема макета");
        dark.addValueChangeListener(event -> {
            getElement().getNode().runWhenAttached(ui -> ui.getElement().executeJs(
                "document.documentElement.setAttribute('theme', $0); document.documentElement.style.colorScheme = $1;",
                event.getValue() ? "dark" : "light", event.getValue() ? "dark" : "light"));
        });
        var tools = new com.vaadin.flow.component.orderedlayout.HorizontalLayout(notice, dark); tools.setWrap(true);
        add(tools, workspace); setFlexGrow(1, workspace); setFlexShrink(0, tools);
    }
    private PermissionStateService.Snapshot snapshot(SubjectRef.Identity identity, List<PermissionObjectRow.Column> columns, PermissionPatch patch) {
        var subject = identity.type() == org.ipro.rls.AccessGrant.SubjectType.USER
            ? SubjectRef.of(users.stream().filter(user -> user.getId() == identity.id()).findFirst().orElseThrow())
            : SubjectRef.of(roles.stream().filter(role -> role.getId() == identity.id()).findFirst().orElseThrow());
        var cells = columns.stream().map(column -> {
            var binding = column.binding(); var address = new PermissionGrantAddress(binding.authority(), binding.key(), null);
            var flags = saved.getOrDefault(identity, Map.of()).getOrDefault(address, new PermissionPatch.Flags(false, false, false));
            var change = patch == null ? Optional.<PermissionPatch.Change>empty()
                : patch.changes().stream().filter(value -> value.address().equals(address)).findFirst();
            if (change.isPresent()) flags = flags.apply(change.get().desiredFlags());
            boolean direct = switch (binding.flag()) { case READ -> flags.read(); case UPDATE -> flags.update(); case DELETE -> flags.delete(); };
            boolean dirty = change.map(value -> value.desiredFlags().containsKey(binding.flag())).orElse(false);
            var sources = new ArrayList<PermissionContribution>();
            if (direct) sources.add(new PermissionContribution(PermissionContribution.Kind.DRAFT_GRANT, subject, null, address, binding.flag(), "Назначение в тестовой форме"));
            if (identity.type() == org.ipro.rls.AccessGrant.SubjectType.USER && binding.flag() != PermissionBinding.Flag.DELETE)
                roles.stream().limit(binding.flag() == PermissionBinding.Flag.READ ? 2 : 1).forEach(role -> sources.add(
                    new PermissionContribution(PermissionContribution.Kind.STORED_GRANT, SubjectRef.of(role), role.getId(), address, binding.flag(), "Назначение роли")));
            boolean effective = !sources.isEmpty();
            return new PermissionCellState(binding, address, direct, effective, !effective || direct, dirty, sources, "");
        }).toList();
        return new PermissionStateService.Snapshot(subject,
            identity.type() == org.ipro.rls.AccessGrant.SubjectType.USER ? roles.stream().map(SubjectRef::of).toList() : List.of(), cells);
    }
    private static List<PermissionObjectRow.Column> columns(String key, PermissionBinding.Authority authority) {
        return Arrays.stream(PermissionBinding.Flag.values()).map(flag -> new PermissionObjectRow.Column(
            switch (flag) { case READ -> "Чтение"; case UPDATE -> "Создание и изменение"; case DELETE -> "Удаление"; },
            new PermissionBinding(key, authority, flag, Set.of(switch (flag) { case READ -> C5Operation.READ; case UPDATE -> C5Operation.UPDATE; case DELETE -> C5Operation.DELETE; })))).toList();
    }
    private static <T extends org.ipro.identity.IdentifiableEntity<Long>> org.ipro.form.builtin.ListForm<T, Long> list(Class<T> type, List<T> items, String column) {
        var metadata = mock(org.ipro.metadata.EntityMetadataInfo.class); doReturn(type).when(metadata).getEntityClass();
        when(metadata.getListColumnPaths()).thenReturn(List.of(org.ipro.metadata.ColumnPath.resolve(type, column)));
        return new org.ipro.form.builtin.ListForm<>(metadata, new org.ipro.filtergrid.inmemory.InMemoryFilterGrid<>(type, items));
    }
}
