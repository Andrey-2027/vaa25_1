package org.ip.views.admin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import java.util.*;
import java.util.function.BiConsumer;
import org.ip.application.access.*;
import org.ipro.rls.AccessGrant;

/** One nonmodal, explicitly opened explanation panel per workspace. */
public class PermissionSourcesPanel extends VerticalLayout {
    private PermissionCell current;
    private final H4 title = new H4();
    private final VerticalLayout sources = new VerticalLayout();
    private final Button assign = new Button("Назначить лично", event -> changeDirect(true));
    private final Button remove = new Button("Снять личное", event -> changeDirect(false));
    private final Button close;
    private final BiConsumer<SubjectRef, PermissionGrantAddress> navigate;
    private final Runnable commandFocus;
    private boolean cellOpener;

    public PermissionSourcesPanel(Component shortcutScope, BiConsumer<SubjectRef, PermissionGrantAddress> navigate, Runnable commandFocus) {
        this.navigate = navigate; this.commandFocus = commandFocus;
        setId("permission-sources"); addClassName("permission-workspace-sources"); setVisible(false);
        getElement().setAttribute("role", "region"); getElement().setAttribute("aria-label", "Источники доступа");
        title.setId("permission-sources-title");
        close = new Button(VaadinIcon.CLOSE_SMALL.create(), event -> close());
        close.setId("permission-sources-close"); close.setAriaLabel("Закрыть источники доступа");
        close.setTooltipText("Закрыть источники доступа (Escape)");
        close.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ICON);
        // The panel starts invisible, so register on the always-mounted workspace, not the hidden button.
        shortcutScope.getElement().addEventListener("keydown", event -> { if (isVisible()) close(); })
            .setFilter("event.key === 'Escape'");
        var header = new HorizontalLayout(title, close); header.setWidthFull(); header.setFlexGrow(1, title);
        header.addClassName("permission-sources-header");
        sources.setId("permission-sources-list"); sources.setPadding(false); sources.setSpacing(false); sources.addClassName("permission-sources-list");
        assign.setId("permission-sources-assign"); remove.setId("permission-sources-remove");
        var actions = new HorizontalLayout(assign, remove); actions.setWrap(true);
        setSpacing(false); add(header, sources, actions); setFlexShrink(0, header, actions); setFlexGrow(1, sources);
    }
    public void open(PermissionCell cell, boolean fromCell) {
        current = cell; cellOpener = fromCell; render(); setVisible(true);
        close.focus();
    }
    public void update(PermissionCell cell) {
        if (current == null || !current.sameCell(cell)) return;
        // Renderers may replace a cell before Z3/Z4; keep the mounted focus target when possible.
        if (cell.isAttached() || !current.isAttached()) current = cell;
        render();
    }
    public PermissionCell current() { return current; }
    public void hide() { setVisible(false); current = null; }
    public void close() {
        var opener = current; boolean focusCell = cellOpener; hide();
        if (focusCell && opener != null && opener.isAttached()) opener.focus(); else commandFocus.run();
    }
    private void changeDirect(boolean enabled) {
        if (current == null) return;
        current.changeDirect(enabled);
        if (isVisible() && current != null) (current.state().direct() ? remove : assign).focus();
    }
    private void render() {
        if (current == null) return;
        var state = current.state(); var subject = current.subject();
        title.setText("Источники доступа · " + current.context().label());
        sources.removeAll(); sources.add(new Span("Итог: " + current.description()));
        var grouped = new LinkedHashMap<Object, List<PermissionContribution>>();
        state.sources().forEach(source -> grouped.computeIfAbsent(source.subject() == null
            ? "system:" + source.explanation() : source.subject().identity(), ignored -> new ArrayList<>()).add(source));
        grouped.values().forEach(contributions -> {
            var first = contributions.getFirst(); var line = new VerticalLayout(); line.setPadding(false);
            line.addClassName("permission-source-group");
            if (first.subject() == null) {
                line.add(new Span("Системное правило"), new Span(first.explanation().startsWith("Bootstrap RLS:")
                    ? "Создание новой записи разрешено, пока ограничения ещё не настроены." : first.explanation()));
            } else {
                if (first.subject().type() == AccessGrant.SubjectType.ROLE && !first.subject().identity().equals(subject.identity())) {
                    var role = first.subject();
                    var open = new Button("Открыть роль", event -> {
                        var address = navigationAddress(); hide(); navigate.accept(role, address);
                    });
                    open.setAriaLabel("Открыть роль «" + role.title() + "» из источников доступа");
                    line.add(new HorizontalLayout(new Span("Даёт роль: " + role.title()), open));
                } else line.add(new Span("Личное назначение · " + first.subject().title()));
                contributions.stream().map(this::scale).distinct().forEach(text -> line.add(new Span(text)));
                long unlabelled = contributions.stream().map(PermissionContribution::address)
                    .filter(address -> address.valueId() != null && !Objects.equals(address.valueId(), current.state().address().valueId()))
                    .map(PermissionGrantAddress::valueId).distinct().count();
                if (unlabelled > 0) line.add(new Span("Отдельных записей: " + unlabelled));
            }
            sources.add(line);
        });
        if (!state.effective()) sources.add(new Span("Доступа нет. Включите галку, чтобы назначить лично, или добавьте право роли."));
        else {
            if (state.direct() && current.hasOtherSource()) sources.add(new Span("Снятие личного назначения не закроет доступ от других источников."));
            if (!state.grantingRoles(subject).isEmpty()) sources.add(new Span("Чтобы закрыть доступ от роли, уберите у неё разрешение или снимите роль с пользователя."));
            if (current.hasGlobalSource()) sources.add(new Span("Глобальные назначения меняются для всех записей. Точечное снятие не создаёт исключения."));
            if (state.sources().stream().anyMatch(source -> source.kind() == PermissionContribution.Kind.SYSTEM_RULE))
                sources.add(new Span("Системный источник не изменяется личной галкой."));
        }
        if (!state.explanation().isBlank()) sources.add(new Span(state.explanation()));
        assign.setVisible(!state.direct()); remove.setVisible(state.direct());
    }
    private String scale(PermissionContribution source) {
        var address = source.address(); String result;
        if (address.key().equals("*") && address.valueId() == null) result = "Полный доступ ко всем ограничениям записей · Для всех записей, включая новые";
        else if (address.valueId() == null) result = address.authority() == PermissionBinding.Authority.RLS
            ? "Для всех записей, включая новые" : "Назначение операции";
        else if (Objects.equals(address.valueId(), current.state().address().valueId()) && current.context().recordLabel() != null)
            result = "Запись: " + current.context().recordLabel();
        else result = "Отдельные записи";
        return result + (source.kind() == PermissionContribution.Kind.DRAFT_GRANT ? " · не сохранено" : "");
    }
    private PermissionGrantAddress navigationAddress() {
        var address = current.state().address();
        return address.key().equals("*") && current.context().scopeId() != null
            ? new PermissionGrantAddress(PermissionBinding.Authority.RLS, current.context().scopeId(), null) : address;
    }
}
