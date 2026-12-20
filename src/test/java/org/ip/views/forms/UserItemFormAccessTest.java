package org.ip.views.forms;

import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.textfield.PasswordField;
import org.ip.application.user.UserPasswordChangePermission;
import org.ip.application.user.UserRoleAssignmentPermission;
import org.ip.model.Role;
import org.ip.model.User;
import org.ipro.crud.LookupService;
import org.ipro.crud.EntityLookup;
import org.ipro.form.FieldFactory;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.metadata.MetadataResolver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Полем распоряжается то же решение, что спрашивает серверный путь (C5.8d, ADR-0017 §12): роли и
 * пароль защищены отдельными операциями владельца, поэтому открытое поле было бы обещанием,
 * которого сервер не исполнит, а закрытое без причины — отказом, которого сервер не сделает.
 *
 * <p>Проверяются три состояния: чужая учётная запись при выданных правах, своя учётная запись (её
 * роли не назначает никто, но пароль своей записи меняет держатель права) и субъект без прав.</p>
 */
class UserItemFormAccessTest {

    private final EntityLookup lookup = mock(EntityLookup.class);
    private final UserRoleAssignmentPermission rolePermissions =
        mock(UserRoleAssignmentPermission.class);
    private final UserPasswordChangePermission passwordPermissions =
        mock(UserPasswordChangePermission.class);

    @Test
    void metadataFieldsPasswordAndRolesStayInMainAreaAndWriteBackAfterTreeUnification() {
        when(rolePermissions.canAssignRoles()).thenReturn(true);
        when(rolePermissions.canAssignRolesFor(null)).thenReturn(true);
        when(passwordPermissions.canChangePassword()).thenReturn(true);
        Role role = role(1L, "AF54");
        var form = form(List.of(role));
        var password = passwordField(form);
        var roles = rolesField(form);
        assertThat(password.getLabel()).isNullOrEmpty();
        assertThat(roles.getLabel()).isNullOrEmpty();
        assertThat(password.getParent().orElseThrow()).isInstanceOf(com.vaadin.flow.component.formlayout.FormLayout.FormItem.class);
        assertThat(roles.getParent().orElseThrow()).isInstanceOf(com.vaadin.flow.component.formlayout.FormLayout.FormItem.class);
        assertThat(password.getParent().orElseThrow().getElement().getTextRecursively()).contains("Пароль");
        assertThat(roles.getParent().orElseThrow().getElement().getTextRecursively()).contains("Роли");
        assertThat(password.isVisible()).isTrue();
        assertThat(roles.isVisible()).isTrue();
        var children = form.getFormLayout().getChildren().toList();
        assertThat(children.indexOf(form.getField("username").getParent().orElseThrow()))
            .isLessThan(children.indexOf(password.getParent().orElseThrow()));
        assertThat(children.indexOf(password.getParent().orElseThrow())).isLessThan(children.indexOf(roles.getParent().orElseThrow()));
        form.initializeNewEntity(Map.of("username", "af54-user"));
        password.setValue("test-only");
        @SuppressWarnings("unchecked") var roleInput = (MultiSelectComboBox<Role>) roles;
        roleInput.setValue(Set.of(role));
        User user = form.getEntity();
        assertThat(user.getUsername()).isEqualTo("af54-user");
        assertThat(user.getRawPassword()).isEqualTo("test-only");
        assertThat(user.getRoles()).containsExactly(role);
    }

    @Test
    void aForeignRecordOpensBothFieldsWhenTheOperationsAreGranted() {
        when(rolePermissions.canAssignRoles()).thenReturn(true);
        when(rolePermissions.canAssignRolesFor("other")).thenReturn(true);
        when(passwordPermissions.canChangePassword()).thenReturn(true);

        UserItemForm form = form();
        form.setEntity(user("other"));

        assertThat(rolesField(form).isReadOnly()).isFalse();
        assertThat(rolesField(form).getHelperText()).isNullOrEmpty();
        assertThat(passwordField(form).isReadOnly()).isFalse();
        assertThat(passwordField(form).getHelperText()).contains("Оставьте пустым");
    }

    @Test
    void anOwnRecordKeepsItsRolesClosedButItsPasswordOpen() {
        when(rolePermissions.canAssignRoles()).thenReturn(true);
        when(rolePermissions.canAssignRolesFor("self")).thenReturn(false);
        when(passwordPermissions.canChangePassword()).thenReturn(true);

        UserItemForm form = form();
        form.setEntity(user("self"));

        assertThat(rolesField(form).isReadOnly()).isTrue();
        assertThat(rolesField(form).getHelperText())
            .contains("своей учётной записи");
        assertThat(passwordField(form).isReadOnly())
            .as("смена своего пароля — отдельное право, а не самоповышение")
            .isFalse();
    }

    @Test
    void withoutTheOperationsBothFieldsAreClosedWithTheirReason() {
        when(rolePermissions.canAssignRoles()).thenReturn(false);
        when(passwordPermissions.canChangePassword()).thenReturn(false);

        UserItemForm form = form();
        form.setEntity(user("other"));

        assertThat(rolesField(form).isReadOnly()).isTrue();
        assertThat(rolesField(form).getHelperText())
            .isEqualTo("Нет права «Назначение ролей пользователя» — роли назначает держатель права");
        assertThat(passwordField(form).isReadOnly()).isTrue();
        assertThat(passwordField(form).getHelperText())
            .isEqualTo("Нет права «Смена пароля пользователя» — пароль меняет держатель права");
    }

    /** Новое открытие имеет собственную цель и решение; экземпляры форм не переиспользуются. */
    @Test
    void creatingARecordRecomputesTheSameDecision() {
        when(rolePermissions.canAssignRoles()).thenReturn(true);
        when(rolePermissions.canAssignRolesFor(null)).thenReturn(true);
        when(passwordPermissions.canChangePassword()).thenReturn(true);

        UserItemForm form = form();
        form.setEntity(user("self"));
        assertThat(rolesField(form).isReadOnly()).isTrue();

        var created = form();
        created.initializeNewEntity(null);

        assertThat(rolesField(created).isReadOnly())
            .as("новая запись не является своей: учётной записи ещё нет")
            .isFalse();
        assertThat(passwordField(created).isReadOnly()).isFalse();
    }

    private UserItemForm form() {
        return form(List.of(role(1L, "ADMIN")));
    }

    private UserItemForm form(List<Role> allRoles) {
        when(lookup.search(Role.class, List.of("name"), "", 201)).thenReturn(allRoles);
        FieldFactory fieldFactory =
            new FieldFactory(mock(LookupService.class), mock(SelectionFormAssembler.class));
        var form = new UserItemForm(lookup, rolePermissions, passwordPermissions);
        form.buildDescription(new MetadataResolver().resolve(User.class), fieldFactory);
        return form;
    }

    private static Role role(Long id, String name) {
        var role = new Role(name); role.setId(id); return role;
    }

    @Test
    void persistedUserClearsPasswordDraftAndRefreshesAdministrationDecisions() {
        when(rolePermissions.canAssignRoles()).thenReturn(true);
        when(rolePermissions.canAssignRolesFor(null)).thenReturn(true);
        when(passwordPermissions.canChangePassword()).thenReturn(true);
        var form = form();
        form.initializeNewEntity(null);
        passwordField(form).setValue("test-password-draft");

        form.applyPersistedEntity(user("self"));

        assertThat(passwordField(form).getValue()).isEmpty();
        assertThat(passwordField(form).isRequiredIndicatorVisible()).isFalse();
        assertThat(rolesField(form).isReadOnly()).isTrue();
        assertThat(form.getEntity().getRawPassword()).isNull();
    }

    private static User user(String username) {
        User user = new User(username, "stored-hash");
        user.setId(7L);
        return user;
    }

    private static MultiSelectComboBox<?> rolesField(UserItemForm form) {
        return (MultiSelectComboBox<?>) form.getField("roles");
    }

    private static PasswordField passwordField(UserItemForm form) {
        return (PasswordField) form.getField("rawPassword");
    }
}
