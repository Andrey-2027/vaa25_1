package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import org.ipro.crud.BaseEntity;
import org.ipro.form.CommandBar;
import org.ipro.form.FieldFactory;
import org.ipro.form.action.ActionId;
import org.ipro.form.action.CrudAction;
import org.ipro.metadata.EntityMetadataInfo;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Командная панель карточки (Д-ДФ10): состав, порядок, режим просмотра, подвал. */
class ItemFormCommandPanelTest {

    public static class TestDocument extends BaseEntity {
    }

    private static ItemForm<TestDocument> form() {
        EntityMetadataInfo metadata = mock(EntityMetadataInfo.class);
        doReturn(TestDocument.class).when(metadata).getEntityClass();
        when(metadata.getFormFields()).thenReturn(List.of());
        return new ItemForm<>(metadata, mock(FieldFactory.class));
    }

    private static List<String> panelLabels(CommandBar bar) {
        var row = bar.getChildren().findFirst().orElseThrow();
        return row.getChildren().filter(Component::isVisible)
            .map(c -> ((Button) c).getElement().getAttribute("aria-label")).toList();
    }

    @Test
    void panelIsFirstChildAndHiddenWhileThereIsNoVisibleCommand() {
        var form = form();
        CommandBar bar = CommandBar.forForm(form);

        assertThat(org.ipro.form.FormDock.forForm(form).topSlot().getChildren().findFirst().orElseThrow()).isSameAs(bar);
        // Команда «История» зарегистрирована, но скрыта (нет записи/не админ) — панель не нужна.
        assertThat(bar.hasCommand(ActionId.of("item.history"))).isTrue();
        assertThat(bar.isVisible()).isFalse();
    }

    @Test
    void defaultCommandsShowSaveAndCloseFirstEvenBeforeCustomizerCommands() {
        var form = form();
        form.addCommand("reports", "Отчёты", VaadinIcon.PRINT, () -> { });
        form.withDefaultCommands();
        form.addCommand("later", "Позже", VaadinIcon.PLUS, () -> { });
        CommandBar bar = CommandBar.forForm(form);

        assertThat(bar.isVisible()).isTrue();
        assertThat(panelLabels(bar)).containsExactly("Записать и закрыть", "Отчёты", "Позже");
        assertThat(bar.command(CrudAction.SAVE.id()).button().getText()).isEqualTo("Записать и закрыть");
    }

    @Test
    void readOnlyHidesSaveAndCloseInAnyOrderAndHidesTheEmptyPanel() {
        var form = form();
        form.withDefaultCommands();
        CommandBar bar = CommandBar.forForm(form);

        form.setReadOnly(true);
        assertThat(bar.command(CrudAction.SAVE.id()).isVisible()).isFalse();
        assertThat(bar.isVisible()).isFalse();

        form.setReadOnly(false);
        assertThat(bar.command(CrudAction.SAVE.id()).isVisible()).isTrue();
        assertThat(bar.isVisible()).isTrue();

        var other = form();
        other.setReadOnly(true);
        other.withDefaultCommands();
        assertThat(CommandBar.forForm(other).command(CrudAction.SAVE.id()).isVisible()).isFalse();
    }

    @Test
    void readOnlyKeepsPanelWhenOtherCommandsStayVisible() {
        var form = form();
        form.addCommand("reports", "Отчёты", VaadinIcon.PRINT, () -> { });
        form.withDefaultCommands();

        form.setReadOnly(true);

        assertThat(CommandBar.forForm(form).isVisible()).isTrue();
        assertThat(panelLabels(CommandBar.forForm(form))).contains("Отчёты");
    }

    @Test
    void saveAndCloseCommandAndCtrlEnterRunOnSaveOnlyInEditMode() {
        var form = form();
        AtomicInteger saves = new AtomicInteger();
        form.setOnSave(saves::incrementAndGet);
        form.withDefaultCommands();

        CommandBar.forForm(form).command(CrudAction.SAVE.id()).button().click();
        assertThat(saves).hasValue(1);

        form.ctrlEnter();
        assertThat(saves).hasValue(2);

        form.setReadOnly(true);
        form.ctrlEnter();
        assertThat(saves).hasValue(2);
    }

    @Test
    void ctrlEnterWithoutDefaultCommandsDoesNothing() {
        var form = form();
        AtomicInteger saves = new AtomicInteger();
        form.setOnSave(saves::incrementAndGet);

        form.ctrlEnter();

        assertThat(saves).hasValue(0);
    }

    @Test
    void menuCommandHasNoPanelButtonButShowsPanel() {
        var form = form();
        form.addMenuCommand("service", "Служебная", () -> { });
        var command = CommandBar.forForm(form).command(ActionId.of("item.service"));

        assertThat(command.button()).isNull();
        assertThat(CommandBar.forForm(form).isVisible()).isTrue();
    }

    @Test
    void withDefaultButtonsIsDeprecatedAliasWithoutCancelAndFooterStaysEmptyAndHidden() {
        var form = form();

        @SuppressWarnings("deprecation")
        var same = form.withDefaultButtons();

        assertThat(same).isSameAs(form);
        assertThat(CommandBar.forForm(form).hasCommand(CrudAction.SAVE.id())).isTrue();
        assertThat(form.getFooter().getComponentCount()).isZero();
        assertThat(form.getFooter().isVisible()).isFalse();
    }

    @Test
    void customizerComponentInFooterMakesFooterVisible() {
        var form = form();
        Component own = new Span("своя кнопка");

        form.getFooter().add(own);
        assertThat(form.getFooter().isVisible()).isTrue();

        form.getFooter().remove(own);
        assertThat(form.getFooter().isVisible()).isFalse();
    }

    @Test
    void withDefaultCommandsIsIdempotent() {
        var form = form();

        form.withDefaultCommands();
        form.withDefaultCommands();

        assertThat(CommandBar.forForm(form).commands().stream()
            .filter(c -> c.id().equals(CrudAction.SAVE.id()))).hasSize(1);
    }

    @Test
    void writeReportsAndCloseHaveStableOrderEvenWhenHostsAreWiredFirst() {
        var form = form();
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        form.setOnCancel(closes::incrementAndGet);
        form.withCloseCommand();
        form.setOnWrite(writes::incrementAndGet);
        form.withDefaultCommands();
        form.addCommand("reports", "Отчёты", VaadinIcon.PRINT, () -> { }).iconOnly();
        var bar = CommandBar.forForm(form);

        assertThat(panelLabels(bar)).containsExactly("Записать и закрыть", "Записать", "Отчёты", "Закрыть");
        var close = bar.command(ActionId.of("item.close"));
        assertThat(close.button().getText()).isEmpty();
        assertThat(close.button().getTooltip().getText()).isEqualTo("Закрыть");
        assertThat(close.menuItem().getText()).isEqualTo("Закрыть");
        var reports = bar.command(ActionId.of("item.reports"));
        assertThat(reports.button().getText()).isEmpty();
        assertThat(reports.button().getTooltip().getText()).isEqualTo("Отчёты");
        assertThat(reports.menuItem().getText()).isEqualTo("Отчёты");
        bar.command(ActionId.of("item.write")).button().click();
        assertThat(writes).hasValue(1);
        assertThat(closes).hasValue(0);
        form.setReadOnly(true);
        assertThat(bar.command(ActionId.of("item.write")).isVisible()).isFalse();
        bar.command(ActionId.of("item.write")).button().click();
        assertThat(writes).hasValue(1);
        close.button().click();
        assertThat(closes).hasValue(1);
    }

    @Test
    void closeWorksWithoutReportsAndDefaultCommandsAndUsesCurrentCallback() {
        var form = form();
        form.setReadOnly(true);
        AtomicInteger closes = new AtomicInteger();
        form.setOnCancel(() -> { throw new AssertionError("obsolete callback"); });
        form.withCloseCommand();
        form.setOnCancel(closes::incrementAndGet);
        var bar = CommandBar.forForm(form);
        assertThat(panelLabels(bar)).containsExactly("Закрыть");
        bar.command(ActionId.of("item.close")).button().click();
        assertThat(closes).hasValue(1);
        form.setOnCancel(null);
        assertThat(bar.isVisible()).isFalse();
    }

    @Test
    void rowCancelCallbackDoesNotAddCardCommands() {
        var form = form();
        form.setOnCancel(() -> { });
        assertThat(CommandBar.forForm(form).hasCommand(ActionId.of("item.close"))).isFalse();
        assertThat(CommandBar.forForm(form).isVisible()).isFalse();
    }
    @Test
    void historyMenuUsesTheCurrentPersistedKeyWithoutApplyingBindingsOrSaving() {
        var security = org.springframework.security.core.context.SecurityContextHolder.getContext();
        security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "admin", "unused", List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));
        var previousUi = com.vaadin.flow.component.UI.getCurrent();
        try {
            com.vaadin.flow.component.UI.setCurrent(new com.vaadin.flow.component.UI());
            EntityMetadataInfo metadata = mock(EntityMetadataInfo.class);
            doReturn(TestDocument.class).when(metadata).getEntityClass();
            when(metadata.getFormFields()).thenReturn(List.of());
            var item = new ItemForm<TestDocument>(metadata, mock(FieldFactory.class)) {
                @Override public TestDocument getEntity() { throw new AssertionError("Bindings must not be applied"); }
            };
            var opener = mock(org.ipro.form.spi.RecordHistoryOpener.class);
            when(opener.supports(TestDocument.class)).thenReturn(true);
            item.setRecordHistoryOpener(() -> opener);
            var saved = new TestDocument(); saved.setId(17L); item.setEntity(saved); item.setReadOnly(true);
            var bar = CommandBar.forForm(item);
            assertThat(bar.command(ActionId.of("item.history")).isVisible()).isTrue();
            boolean dirty = item.isDirty();
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(bar,"execute",ActionId.of("item.history"),false);
            org.mockito.Mockito.verify(opener).open(TestDocument.class,17L);
            assertThat(item.isDirty()).isEqualTo(dirty);
            item.applyPersistedEntity(saved);
            var draft = new TestDocument(); item.setEntity(draft);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(bar,"execute",ActionId.of("item.history"),false);
            org.mockito.Mockito.verify(opener, org.mockito.Mockito.times(1)).open(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any());
        } finally {
            com.vaadin.flow.component.UI.setCurrent(previousUi);
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

}
