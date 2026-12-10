package org.ipro.form.builtin;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import jakarta.persistence.Entity;
import org.hibernate.Hibernate;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.ipro.crud.BaseEntity;
import org.ipro.form.CommandPanel;
import org.ipro.form.action.ActionId;
import org.ipro.form.spi.RecordHistoryOpener;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ItemHistoryTest {
    @Entity(name="HistoryCommandOwner")
    public static class Owner implements org.ipro.identity.IdentifiableEntity<Long> {
        @jakarta.persistence.Id @jakarta.persistence.GeneratedValue private Long id;
        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
    }
    public static class RowBase extends BaseEntity { private Owner owner; }
    @TableSectionMetadata(parentEntity=Owner.class, parentField="owner")
    public static class Row extends RowBase {
        // History must not invoke application getters to resolve the mapped parent.
        public Owner getOwner() { throw new AssertionError("Getter must not run"); }
    }
    @TableSectionMetadata(parentEntity=Owner.class, parentField="missing")
    public static class InvalidRow extends BaseEntity { }

    private final List<String> notices = new ArrayList<>();
    private final CommandPanel commands = new CommandPanel();
    private final RecordHistoryOpener opener = mock(RecordHistoryOpener.class);
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }
    private void admin() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "admin", "unused", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }
    private Owner owner(long id) { var value = new Owner(); value.setId(id); return value; }
    private ItemHistory<Owner> history(Owner value) {
        return new ItemHistory<>(Owner.class, () -> value, commands, () -> opener, notices::add);
    }
    private boolean visible() { return commands.bar().command(ActionId.of("item.history")).isVisible(); }

    @Test void unauthenticatedAndNonAdminNeverReachTheExtension() {
        var history = history(owner(7)); history.update(); assertThat(visible()).isFalse();
        assertThatThrownBy(history::open).isInstanceOf(AccessDeniedException.class);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "user", "unused", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        history.update(); assertThatThrownBy(history::open).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(opener);
    }
    @Test void changedRightsAreRecheckedWhenTheHandlerRuns() {
        admin(); when(opener.supports(Owner.class)).thenReturn(true);
        var history = history(owner(7)); history.update(); assertThat(visible()).isTrue();
        clearInvocations(opener); SecurityContextHolder.clearContext();
        assertThatThrownBy(history::open).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(opener);
    }
    @Test void handlerUsesCurrentEntityAndProviderInsteadOfAStaleSavedKey() {
        admin(); when(opener.supports(Owner.class)).thenReturn(true);
        var current = new AtomicReference<>(owner(7)); var available = new AtomicReference<>(opener);
        var history = new ItemHistory<>(Owner.class, current::get, commands, available::get, notices::add);
        history.update(); current.set(owner(8)); history.open(); verify(opener).open(Owner.class,8L);
        available.set(null); history.update(); assertThat(visible()).isFalse(); history.open();
        verify(opener, times(1)).open(any(), any()); assertThat(notices).singleElement().asString().contains("недоступна");
    }
    @Test void newAndInvalidIdsExplainWithoutOpeningOrSavingAnything() {
        admin(); when(opener.supports(Owner.class)).thenReturn(true);
        var current = new AtomicReference<Owner>();
        var history = new ItemHistory<>(Owner.class,current::get,commands,()->opener,notices::add);
        history.update(); assertThat(visible()).isTrue(); history.open();
        current.set(owner(-1)); history.open(); verify(opener, never()).open(any(), any());
        assertThat(notices).hasSize(2); assertThat(notices.getFirst()).contains("Сначала сохраните");
    }
    @Test void unsupportedTypeStaysHiddenEvenWithAValidId() {
        admin(); var history=history(owner(7)); history.update(); assertThat(visible()).isFalse();
        history.open(); verify(opener,never()).open(any(),any());
    }
    @Test void sectionUsesInheritedMappedOwnerFieldAndNeverTheRowId() throws Exception {
        admin(); when(opener.supports(Owner.class)).thenReturn(true);
        var row=new Row();row.setId(99L);var field=RowBase.class.getDeclaredField("owner");field.setAccessible(true);field.set(row,owner(7));
        var history=new ItemHistory<>(Row.class,()->row,commands,()->opener,notices::add);
        history.update();assertThat(visible()).isTrue();history.open();verify(opener).open(Owner.class,7L);
        row.setId(null);history.open();verify(opener,times(2)).open(Owner.class,7L);
        field.set(row,null);history.open();verify(opener,times(2)).open(any(),any());
        assertThat(notices).singleElement().asString().contains("владельца");
    }
    @Test void brokenSectionMappingDoesNotFallBackToTheRowId() {
        admin();when(opener.supports(Owner.class)).thenReturn(true);var row=new InvalidRow();row.setId(99L);
        new ItemHistory<>(InvalidRow.class,()->row,commands,()->opener,notices::add).open();
        verify(opener,never()).open(any(),any());assertThat(notices).singleElement().asString().contains("владельца");
    }
    @Test void unavailableOwnerIdExplainsUnsavedParent() throws Exception {
        admin();when(opener.supports(Owner.class)).thenReturn(true);var row=new Row();
        var field=RowBase.class.getDeclaredField("owner");field.setAccessible(true);field.set(row,new Owner());
        new ItemHistory<>(Row.class,()->row,commands,()->opener,notices::add).open();
        verify(opener,never()).open(any(),any());assertThat(notices).singleElement().asString().contains("Сначала сохраните");
    }
    @Test void detachedOwnerProxyUnderJpaComplianceRequiresNoSqlOrInitialization() throws Exception {
        var registry=new StandardServiceRegistryBuilder()
                .applySetting("hibernate.connection.url","jdbc:h2:mem:history_command_"+UUID.randomUUID())
                .applySetting("hibernate.hbm2ddl.auto","create-drop")
                .applySetting("hibernate.jpa.compliance.proxy","true")
                .applySetting("hibernate.generate_statistics","true").build();
        try(var factory=new MetadataSources(registry).addAnnotatedClass(Owner.class).buildMetadata().buildSessionFactory()) {
            Long id;
            try(var session=factory.openSession()){var tx=session.beginTransaction();var value=new Owner();session.persist(value);tx.commit();id=value.getId();}
            Owner proxy;
            try(var session=factory.openSession()){proxy=session.getReference(Owner.class,id);}
            assertThat(Hibernate.isInitialized(proxy)).isFalse();factory.getStatistics().clear();
            var row=new Row();var field=RowBase.class.getDeclaredField("owner");field.setAccessible(true);field.set(row,proxy);
            admin();when(opener.supports(Owner.class)).thenReturn(true);
            new ItemHistory<>(Row.class,()->row,commands,()->opener,notices::add).open();
            verify(opener).open(Owner.class,id);assertThat(Hibernate.isInitialized(proxy)).isFalse();
            assertThat(factory.getStatistics().getPrepareStatementCount()).isZero();assertThat(notices).isEmpty();
        } finally {StandardServiceRegistryBuilder.destroy(registry);}
    }
    @Test void extensionErrorsAreSafeMessagesAndDoNotLookLikeAnEmptyHistory() {
        admin();when(opener.supports(Owner.class)).thenReturn(true);
        doThrow(new IllegalStateException("private SQL connection details")).when(opener).open(Owner.class,7L);
        history(owner(7)).open();assertThat(notices).singleElement().asString().contains("Не удалось открыть").doesNotContain("private SQL");
    }
}
