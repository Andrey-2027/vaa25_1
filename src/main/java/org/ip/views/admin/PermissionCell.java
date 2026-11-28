package org.ip.views.admin;

import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import java.util.Objects;
import java.util.function.Consumer;
import org.ip.application.access.*;

/** A stable checkbox: effective state is displayed, only direct assignments are edited. */
public class PermissionCell extends HorizontalLayout {
    public record Context(String object, String operation, String scopeId, String recordLabel) {
        public Context { Objects.requireNonNull(object); Objects.requireNonNull(operation); }
        public String label() { return object + " · " + operation; }
    }
    private final Context context;
    private final SubjectRef subject;
    private PermissionCellState state;
    private final Checkbox checkbox = new Checkbox();
    private final Consumer<Boolean> change;
    private final Consumer<PermissionCell> selected;
    private final Consumer<PermissionCell> inspect;
    private final Consumer<PermissionCell> updated;

    public PermissionCell(Context context, SubjectRef subject, PermissionCellState state, Consumer<Boolean> change,
            Consumer<PermissionCell> selected, Consumer<PermissionCell> inspect, Consumer<PermissionCell> updated) {
        this.context = Objects.requireNonNull(context); this.subject = Objects.requireNonNull(subject);
        this.change = change; this.selected = selected; this.inspect = inspect; this.updated = updated;
        setPadding(false); setSpacing(false); addClassName("permission-cell");
        checkbox.addFocusListener(event -> select());
        checkbox.addValueChangeListener(event -> {
            if (!event.isFromClient()) return;
            try { activate(); } finally { checkbox.setValue(this.state.effective()); }
        });
        add(checkbox); setState(state);
        addAttachListener(event -> updated.accept(this));
    }
    public void setState(PermissionCellState state) {
        Objects.requireNonNull(state);
        if (this.state != null && (!this.state.binding().equals(state.binding()) || !this.state.address().equals(state.address())))
            throw new IllegalArgumentException("A cell can only update its own binding and address");
        this.state = state;
        checkbox.setValue(state.effective());
        // Inherited/global/system permissions remain interactive: activating them explains their origin.
        checkbox.setEnabled(true);
        setClassName("permission-cell-direct", state.direct());
        setClassName("permission-cell-inherited", hasOtherSource());
        setClassName("permission-cell-only-inherited", state.effective() && !state.direct());
        setClassName("permission-cell-global", hasGlobalSource());
        setClassName("permission-cell-system", state.sources().stream().anyMatch(s -> s.kind() == PermissionContribution.Kind.SYSTEM_RULE));
        setClassName("permission-cell-dirty", state.dirty());
        String description = context.label() + ": " + description();
        checkbox.setAriaLabel(description); checkbox.setTooltipText(description);
        updated.accept(this);
    }
    public void select() { selected.accept(this); }
    public void activate() {
        select();
        if (state.effective() && !state.direct()) inspect.accept(this);
        else changeDirect(!state.direct());
    }
    public void changeDirect(boolean enabled) { change.accept(enabled); }
    public void focus() { checkbox.focus(); }
    public Context context() { return context; }
    public SubjectRef subject() { return subject; }
    public PermissionCellState state() { return state; }
    public boolean sameCell(PermissionCell other) {
        return other != null && subject.identity().equals(other.subject.identity()) && context.equals(other.context)
            && state.binding().equals(other.state.binding()) && state.address().equals(other.state.address());
    }
    public boolean hasOtherSource() {
        return state.sources().stream().anyMatch(source -> source.subject() == null
            || !source.subject().identity().equals(subject.identity()) || !state.address().equals(source.address()));
    }
    public boolean hasGlobalSource() {
        return state.sources().stream().anyMatch(source -> source.address() != null
            && source.address().authority() == PermissionBinding.Authority.RLS && source.address().valueId() == null);
    }
    public String description() {
        String result;
        if (!state.effective()) result = "доступа нет";
        else if (state.direct()) result = !state.grantingRoles(subject).isEmpty() ? "разрешено лично и ролью"
            : hasOtherSource() ? "разрешено лично и другими источниками" : "разрешено лично";
        else if (!state.grantingRoles(subject).isEmpty()) result = "разрешено ролью";
        else if (hasGlobalSource()) result = "разрешено глобальным назначением";
        else result = "разрешено системным правилом";
        if (hasGlobalSource()) result += ", для всех записей";
        return result + (state.dirty() ? ", не сохранено" : "");
    }
    public static Span unsupported(Context context) {
        var absent = new Span("—"); absent.addClassName("permission-cell-unsupported");
        absent.getElement().setAttribute("aria-label", context.label() + ": операция не поддерживается");
        absent.setTitle("Операция не поддерживается объектом"); return absent;
    }
}
