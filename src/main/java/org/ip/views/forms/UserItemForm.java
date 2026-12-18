package org.ip.views.forms;

import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.textfield.PasswordField;
import org.ip.application.user.UserPasswordChangePermission;
import org.ip.application.user.UserRoleAssignmentPermission;
import org.ipro.crud.EntityLookup;
import org.ipro.form.builder.External;
import org.ipro.form.builder.FormBehavior;
import org.ipro.form.builder.FormFor;
import org.ipro.form.builder.FormLifecycle.Access;
import org.ipro.form.builder.FormLifecycle.Change;
import org.ipro.form.builder.FormLifecycle.Opening;
import org.ipro.form.builder.FormLifecycle.State;
import org.ipro.form.builder.ValueType;
import org.ipro.form.builder.layout.ItemFormLayout;
import org.ipro.form.builder.layout.Layout;
import org.ipro.form.builtin.ItemForm;
import org.ip.model.Role;
import org.ip.model.User;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Пароль и назначения ролей используют общий binding; права принадлежат владельцам операций.
 */
@FormFor(User.class)
public class UserItemForm extends ItemForm<User> {

    private static final int ROLE_LIMIT = 200;
    private static final String PASSWORD_HINT =
        "Оставьте пустым при редактировании, чтобы не менять пароль";
    private static final String NO_PASSWORD_RIGHT =
        "Нет права «Смена пароля пользователя» — пароль меняет держатель права";
    private static final String NO_ROLES_RIGHT =
        "Нет права «Назначение ролей пользователя» — роли назначает держатель права";
    private static final String OWN_ROLES_HINT =
        "Роли своей учётной записи назначает другой держатель права";

    private final EntityLookup lookup;
    private final UserRoleAssignmentPermission rolePermissions;
    private final UserPasswordChangePermission passwordPermissions;
    private String openingUsername;
    private boolean persistedTargetCaptured;

    private final External<User, String, PasswordField> password =
        external("rawPassword", ValueType.of(String.class), this::createPasswordField)
            .bind(user -> "", (user, value) -> user.setRawPassword(value.isBlank() ? null : value))
            .requiredWhen(State::isNew).access(this::passwordAccess).sensitive();
    private final External<User, Set<Role>, MultiSelectComboBox<Role>> roles =
        external("roles", ValueType.set(Role.class, Role::getId), this::createRolesField)
            .bind(User::getRoles, (user, value) -> user.setRoles(new HashSet<>(value)))
            .access(this::rolesAccess).readPaths("roles");

    public UserItemForm(EntityLookup lookup, UserRoleAssignmentPermission rolePermissions,
                        UserPasswordChangePermission passwordPermissions) {
        this.lookup = Objects.requireNonNull(lookup);
        this.rolePermissions = Objects.requireNonNull(rolePermissions);
        this.passwordPermissions = Objects.requireNonNull(passwordPermissions);
    }

    @Override protected ItemFormLayout layout(Layout l) {
        return l.of(l.remainingFields(), password.element(l), roles.element(l));
    }

    @Override protected void behavior(FormBehavior b) {
        lifecycle(b).onPrepare(this::prepareRoles);
    }

    private PasswordField createPasswordField() {
        var editor = new PasswordField("Пароль");
        editor.setWidthFull();
        return editor;
    }

    private MultiSelectComboBox<Role> createRolesField() {
        var editor = new MultiSelectComboBox<Role>("Роли");
        editor.setWidthFull();
        editor.setItemLabelGenerator(Role::getName);
        return editor;
    }

    private Access passwordAccess(State<User> state) {
        return passwordPermissions.canChangePassword()
            ? Access.allow(PASSWORD_HINT) : Access.deny(NO_PASSWORD_RIGHT);
    }

    private Access rolesAccess(State<User> state) {
        // Новая запись впервые получает canonical target после сохранения. Для существующей
        // записи target фиксируется в prepare: правка логина в UI не снимает запрет своих ролей.
        if (!persistedTargetCaptured && state.reason() == Change.SAVED && !state.isNew()) {
            openingUsername = state.entity().getUsername();
            persistedTargetCaptured = true;
        }
        if (rolePermissions.canAssignRolesFor(openingUsername)) return Access.allow(null);
        return Access.deny(rolePermissions.canAssignRoles() ? OWN_ROLES_HINT : NO_ROLES_RIGHT);
    }

    private void prepareRoles(Opening<User> opening) {
        persistedTargetCaptured = !opening.state().isNew();
        openingUsername = persistedTargetCaptured ? opening.state().entity().getUsername() : null;
        // Дополнительная запись — sentinel переполнения, а не молчаливое обрезание справочника.
        var found = lookup.search(Role.class, List.of("name"), "", ROLE_LIMIT + 1);
        if (found.size() > ROLE_LIMIT)
            throw new IllegalStateException("Справочник ролей превышает 200 записей: нужен отдельный сценарий поиска");
        var options = new LinkedHashMap<Long, Role>();
        found.forEach(role -> options.put(Objects.requireNonNull(role.getId(), "Saved role id"), role));
        for (Role assigned : opening.state().entity().getRoles()) {
            Long id = Objects.requireNonNull(assigned.getId(), "Assigned role id");
            if (!options.containsKey(id)) {
                var available = lookup.findSelectedById(Role.class, id);
                if (available.isEmpty()) {
                    // Сохраняем canonical назначения; недоступный набор не разрешаем менять.
                    opening.restrict(roles, Access.deny("Назначенная роль недоступна: набор ролей сохранён без изменения"));
                    options.put(id, assigned);
                } else options.put(id, available.get());
            }
        }
        opening.editor(roles).setItems(options.values()).setIdentifierProvider(Role::getId);
    }
}
