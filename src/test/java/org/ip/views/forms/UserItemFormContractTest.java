package org.ip.views.forms;

import com.vaadin.flow.component.ComponentUtil;
import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.textfield.PasswordField;
import com.vaadin.flow.component.textfield.TextField;
import org.ip.application.user.UserPasswordChangePermission;
import org.ip.application.user.UserRoleAssignmentPermission;
import org.ip.model.Role;
import org.ip.model.User;
import org.ipro.crud.EntityLookup;
import org.ipro.crud.LookupService;
import org.ipro.form.FieldFactory;
import org.ipro.form.FormSaveResult;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.metadata.MetadataResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserItemFormContractTest {
    private final EntityLookup lookup = mock(EntityLookup.class);
    private final UserRoleAssignmentPermission rolesPermission = mock(UserRoleAssignmentPermission.class);
    private final UserPasswordChangePermission passwordPermission = mock(UserPasswordChangePermission.class);
    private final MetadataResolver metadata = new MetadataResolver();
    private final FieldFactory fields = new FieldFactory(mock(LookupService.class), mock(SelectionFormAssembler.class));

    @BeforeEach void defaults() {
        when(lookup.search(Role.class, List.of("name"), "", 201)).thenReturn(List.of());
        when(rolesPermission.canAssignRoles()).thenReturn(true);
        when(rolesPermission.canAssignRolesFor(any())).thenReturn(true);
        when(passwordPermission.canChangePassword()).thenReturn(true);
    }

    private UserItemForm build() {
        var form = new UserItemForm(lookup, rolesPermission, passwordPermission);
        form.buildDescription(metadata.resolve(User.class), fields);
        return form;
    }
    private static Role role(long id, String name) { var role = new Role(name); role.setId(id); return role; }
    private static User existing(String name, Role... roles) {
        var user = new User(name, "stored-hash"); user.setId(7L); user.setRoles(new HashSet<>(List.of(roles))); return user;
    }
    private static PasswordField password(UserItemForm form) { return (PasswordField) form.getField("rawPassword"); }
    @SuppressWarnings("unchecked") private static MultiSelectComboBox<Role> roles(UserItemForm form) {
        return (MultiSelectComboBox<Role>) form.getField("roles");
    }

    @Test void startupAndPreReadDescribeWithoutLookupPermissionsOrEditors() {
        var shell = new UserItemForm(lookup, rolesPermission, passwordPermission);
        shell.validateDescriptionBehavior(shell.describeLayout(metadata.resolve(User.class)));
        assertThat(shell.getChildren()).isEmpty();
        assertThat(shell.getBindingRegistry().getAll()).isEmpty();
        assertThat(build().getReadPaths()).containsExactly("roles");
        verifyNoInteractions(lookup, rolesPermission, passwordPermission);
    }

    @Test void buildingDoesNotPrepareAndAllFieldsUseOneRegistry() {
        var form = build();
        verifyNoInteractions(lookup, rolesPermission, passwordPermission);
        assertThat(form.getBindingRegistry().getAll()).extracting(binding -> binding.getFieldName())
            .containsExactly("username", "enabled", "rawPassword", "roles");
        form.initializeNewEntity(Map.of("username", "new-user"));
        verify(lookup).search(Role.class, List.of("name"), "", 201);
        assertThat(password(form).isRequiredIndicatorVisible()).isTrue();
        assertThat(form.isDirty()).isFalse();
        assertThat(form.validate()).anyMatch(message -> message.startsWith("Пароль:"));
    }

    @ParameterizedTest @ValueSource(ints = {0, 200})
    void boundedDictionaryAcceptsEmptyAndExactLimit(int count) {
        var options = LongStream.rangeClosed(1, count).mapToObj(id -> role(id, "Role" + id)).toList();
        when(lookup.search(Role.class, List.of("name"), "", 201)).thenReturn(options);
        var form = build(); form.initializeNewEntity(Map.of("username", "new-user"));
        assertThat(roles(form).getListDataView().getItems()).hasSize(count);
        assertThat(form.isDirty()).isFalse();
        verify(lookup).search(Role.class, List.of("name"), "", 201);
        verifyNoMoreInteractions(lookup);
    }

    @Test void overflowIsAnOpeningErrorInsteadOfTruncatedEditableRoles() {
        var options = LongStream.rangeClosed(1, 201).mapToObj(id -> role(id, "Role" + id)).toList();
        when(lookup.search(Role.class, List.of("name"), "", 201)).thenReturn(options);
        var form = build();
        assertThatThrownBy(form::initializeNewEntity).hasMessageContaining("превышает 200");
        assertThat(roles(form).isReadOnly()).isTrue();
        verifyNoInteractions(rolesPermission, passwordPermission);
    }

    @Test void aMissingSelectedRoleIsResolvedAndComparedByIdRatherThanInstance() {
        Role loaded = role(9, "Canonical"), option = role(9, "Lookup");
        when(lookup.findSelectedById(Role.class, 9L)).thenReturn(Optional.of(option));
        var form = build(); form.setEntity(existing("other", loaded));
        assertThat(roles(form).getListDataView().getItems()).containsExactly(option);
        assertThat(roles(form).getValue()).extracting(Role::getId).containsExactly(9L);
        roles(form).setValue(Set.of(role(9, "Yet another instance")));
        assertThat(form.isDirty()).isFalse();
        verify(lookup).findSelectedById(Role.class, 9L);
    }

    @Test void inaccessibleAssignmentLocksTheSetAndPreservesCanonicalRolesDuringOtherEdits() {
        var assigned = role(9, "Assigned");
        when(lookup.findSelectedById(Role.class, 9L)).thenReturn(Optional.empty());
        var form = build(); var canonical = existing("other", assigned); form.setEntity(canonical);
        assertThat(roles(form).isReadOnly()).isTrue();
        assertThat(roles(form).getHelperText()).contains("недоступна");
        roles(form).clear(); form.setReadOnly(true); form.setReadOnly(false); form.refreshExternalAccess();
        ((TextField) form.getField("username")).setValue("edited-user");
        assertThat(form.getEntity().getRoles()).containsExactly(assigned);
        assertThat(form.getEntity().getUsername()).isEqualTo("edited-user");
        verify(lookup, times(1)).findSelectedById(Role.class, 9L);
        verify(lookup, times(1)).search(Role.class, List.of("name"), "", 201);
    }

    @Test void lookupFailureDoesNotBecomeAnEmptySuccessfulOpening() {
        when(lookup.search(Role.class, List.of("name"), "", 201)).thenThrow(new IllegalStateException("Lookup failed"));
        var form = build();
        assertThatThrownBy(() -> form.setEntity(existing("other"))).hasMessage("Lookup failed");
        assertThat(password(form).isReadOnly()).isTrue();
        verifyNoInteractions(rolesPermission, passwordPermission);
    }

    @Test void generalReadOnlyAndFieldDenialCannotBeBypassedByProgrammaticInput() {
        Role assigned = role(1, "Assigned"), forbidden = role(2, "Forbidden");
        when(lookup.search(Role.class, List.of("name"), "", 201)).thenReturn(List.of(assigned, forbidden));
        when(rolesPermission.canAssignRolesFor(any())).thenReturn(false);
        when(rolesPermission.canAssignRoles()).thenReturn(false);
        when(passwordPermission.canChangePassword()).thenReturn(false);
        var form = build(); form.setEntity(existing("other", assigned));
        roles(form).setValue(Set.of(forbidden)); password(form).setValue("forbidden-input");
        form.setReadOnly(true); form.setReadOnly(false);
        var unchanged = form.getEntity();
        assertThat(unchanged.getRoles()).containsExactly(assigned);
        assertThat(unchanged.getRawPassword()).isNull();
        assertThat(unchanged.getPassword()).isEqualTo("stored-hash");
        assertThat(password(form).isReadOnly()).isTrue(); assertThat(roles(form).isReadOnly()).isTrue();
    }

    @Test void formReadOnlyLocksBothGrantedExternalWriters() {
        var form = build(); form.setReadOnly(true); form.setEntity(existing("other"));
        password(form).setValue("forbidden-input");
        assertThat(form.getEntity().getRawPassword()).isNull();
        assertThat(password(form).isReadOnly()).isTrue(); assertThat(roles(form).isReadOnly()).isTrue();
        form.setReadOnly(false);
        assertThat(password(form).isReadOnly()).isFalse();
    }

    @Test void editingUsernameCannotUnlockAnOwnRecord() {
        when(rolesPermission.canAssignRolesFor("self")).thenReturn(false);
        var form = build(); form.setEntity(existing("self"));
        ((TextField) form.getField("username")).setValue("renamed-user");
        form.getEntity(); form.refreshExternalAccess(); form.setReadOnly(true); form.setReadOnly(false);
        assertThat(roles(form).isReadOnly()).isTrue();
        assertThat(roles(form).getHelperText()).contains("своей учётной записи");
        verify(rolesPermission, never()).canAssignRolesFor("renamed-user");
    }

    @Test void passwordHashNeverLoadsAndBlankExistingInputMeansNoPasswordChange() {
        var form = build(); form.setEntity(existing("other"));
        assertThat(password(form).getValue()).isEmpty(); assertThat(form.isDirty()).isFalse();
        assertThat(password(form).isRequiredIndicatorVisible()).isFalse();
        assertThat(form.getEntity().getRawPassword()).isNull();
        password(form).setValue("   ");
        assertThat(form.getEntity().getRawPassword()).isNull();
        assertThat(form.getEntity().getPassword()).isEqualTo("stored-hash");
    }

    @Test void roleOnlyEditIsDirtyAndSavedBaselineIsCleanWithoutAnotherLookupOrPrepare() {
        Role assigned = role(1, "Assigned"), added = role(2, "Added");
        when(lookup.search(Role.class, List.of("name"), "", 201)).thenReturn(List.of(assigned, added));
        var form = build(); form.setEntity(existing("other", assigned));
        roles(form).setValue(Set.of(added));
        assertThat(form.isDirty()).isTrue();
        assertThat(form.getEntity().getRoles()).containsExactly(added);
        form.applyPersistedEntity(existing("other", added));
        form.setReadOnly(true); form.setReadOnly(false);
        ComponentUtil.onComponentDetach(form);
        assertThat(form.isDirty()).isFalse();
        verify(lookup, times(1)).search(Role.class, List.of("name"), "", 201);
        verifyNoMoreInteractions(lookup);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void successfulPasswordSaveClearsDraftForWriteAndSaveClosePaths(boolean close) {
        var form = build(); form.setEntity(existing("other")); password(form).setValue("draft-secret");
        assertThat(form.isDirty()).isTrue();
        var saves = new AtomicInteger(); var closed = new AtomicInteger();
        form.setSaveHandler(input -> {
            saves.incrementAndGet();
            assertThat(input.getEntity().getRawPassword()).isEqualTo("draft-secret");
            var saved = existing("other"); saved.setPassword("new-hash");
            input.applySavedState(() -> { input.applyPersistedEntity(saved); input.commitSnapshot(); });
            return new FormSaveResult.Success<>(saved);
        });
        if (close) {
            form.setOnSave(() -> { if (form.save().success()) closed.incrementAndGet(); });
            assertThat(form.doSave()).isTrue();
        } else assertThat(form.save().success()).isTrue();
        assertThat(saves).hasValue(1); assertThat(closed).hasValue(close ? 1 : 0);
        assertThat(password(form).getValue()).isEmpty(); assertThat(form.isDirty()).isFalse();
        assertThat(form.getEntity().getRawPassword()).isNull();
        verify(lookup, times(1)).search(Role.class, List.of("name"), "", 201);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void failureAndConflictKeepDraftAndDoNotClose(boolean conflict) {
        var form = build(); form.setEntity(existing("other")); password(form).setValue("keep-secret");
        var closed = new AtomicInteger(); var results = new ArrayList<FormSaveResult<User>>();
        form.setSaveHandler(input -> {
            input.getEntity().setRawPassword(null); // The service may already have normalized its input.
            if (conflict) throw new ObjectOptimisticLockingFailureException(User.class, 7L);
            return new FormSaveResult.Failure<>(List.of("Rejected"), null);
        });
        form.setOnSave(() -> { var result = form.save(); results.add(result); if (result.success()) closed.incrementAndGet(); });
        assertThat(form.doSave()).isFalse();
        assertThat(results.getFirst()).isInstanceOf(conflict ? FormSaveResult.Conflict.class : FormSaveResult.Failure.class);
        assertThat(closed).hasValue(0);
        assertThat(password(form).getValue()).isEqualTo("keep-secret"); assertThat(form.isDirty()).isTrue();
    }
}
