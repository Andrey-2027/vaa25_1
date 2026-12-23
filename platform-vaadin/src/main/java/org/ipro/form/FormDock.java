package org.ipro.form;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.ComponentUtil;
import com.vaadin.flow.component.dependency.StyleSheet;
import com.vaadin.flow.component.html.Div;

import java.util.Objects;
import java.util.Optional;

/**
 * Универсальный внутренний контейнер компоновки форм ({@code dock}, ADR-0030).
 *
 * <p>Содержит три области: необязательную верхнюю ({@code top}), обязательную центральную
 * ({@code main}, один корневой элемент) и необязательную нижнюю ({@code bottom}). Отвечает
 * только за геометрию и распределение высоты; команды, права, жизненный цикл и оформление
 * полей остаются у формы и её темы. Вложение не добавляет внешних отступов, рамок и панелей.</p>
 *
 * <p>Класс относится к внутренней реализации модуля ({@code INTERNAL}) и не входит в публичный
 * прикладной контракт.</p>
 */
@StyleSheet("context://VAADIN/static/ipro/form-dock.css")
@StyleSheet("context://VAADIN/static/ipro/item-form.css")
public final class FormDock extends Div {

    /** Области контейнера. */
    public enum Area {
        TOP,
        MAIN,
        BOTTOM
    }

    /** Режим расчёта высоты каркаса. */
    public enum HeightMode {
        /** Ограниченная высота контейнера: {@code main} получает весь остаток. */
        FILL,
        /** Автоматическая высота по содержимому без растянутой пустоты. */
        AUTO
    }

    private final Div top = slot("top");
    private final Div main = slot("main");
    private final Div bottom = slot("bottom");

    private boolean topVisible = true;
    private boolean mainVisible = true;
    private boolean bottomVisible = true;
    private Runnable areaVisibilityChanged = () -> { };
    private HeightMode heightMode = HeightMode.FILL;
    private Component mainContent;

    public FormDock(Component mainContent) {
        addClassName("ipro-dock");
        setMain(mainContent);
        add(top, main, bottom);
    }

    /** Привязать каркас к форме без расширения её публичного API (как {@link CommandBar#forForm}). */
    public static void installOn(Component form, FormDock dock) {
        Objects.requireNonNull(form, "form");
        Objects.requireNonNull(dock, "dock");
        ComponentUtil.setData(form, FormDock.class, dock);
    }

    /** Найти установленный каркас формы, если он есть. */
    public static Optional<FormDock> findOn(Component form) {
        Objects.requireNonNull(form, "form");
        return Optional.ofNullable(ComponentUtil.getData(form, FormDock.class));
    }

    /** Получить установленный каркас формы. */
    public static FormDock forForm(Component form) {
        return findOn(form).orElseThrow(() -> new IllegalStateException("FormDock is not installed on this form"));
    }

    /** Добавить компоненты в верхнюю область в порядке объявления. */
    public void addTop(Component... components) {
        Objects.requireNonNull(components, "components");
        for (Component component : components) {
            top.add(Objects.requireNonNull(component, "top component"));
        }
    }

    /** Добавить компоненты в нижнюю область в порядке объявления. */
    public void addBottom(Component... components) {
        Objects.requireNonNull(components, "components");
        for (Component component : components) {
            bottom.add(Objects.requireNonNull(component, "bottom component"));
        }
    }

    /**
     * Заменить единственный корневой элемент центральной области.
     * Повторная передача того же экземпляра ничего не перестраивает.
     */
    public void setMain(Component content) {
        Objects.requireNonNull(content, "main content");
        if (this.mainContent == content && content.getParent().map(parent -> parent == main).orElse(false)) {
            return;
        }
        main.removeAll();
        main.add(content);
        this.mainContent = content;
    }

    /** Текущий корневой элемент центральной области. */
    public Component getMain() {
        return mainContent;
    }

    /** Слот верхней области (только для внутренних адаптеров и тестов). */
    public Div topSlot() {
        return top;
    }

    /** Слот центральной области (только для внутренних адаптеров и тестов). */
    public Div mainSlot() {
        return main;
    }

    /** Слот нижней области (только для внутренних адаптеров и тестов). */
    public Div bottomSlot() {
        return bottom;
    }

    /**
     * Явно скрыть или показать область, сохраняя экземпляры её компонентов.
     * Скрытая область освобождает и свой промежуток; скрытие {@code main} не растягивает
     * {@code top} и {@code bottom}.
     */
    public void setAreaVisible(Area area, boolean visible) {
        Objects.requireNonNull(area, "area");
        if (isAreaVisible(area) == visible) return;
        switch (area) {
            case TOP -> topVisible = visible;
            case MAIN -> mainVisible = visible;
            case BOTTOM -> bottomVisible = visible;
        }
        slotOf(area).setClassName("ipro-dock-hidden", !visible);
        slotOf(area).setVisible(visible);
        areaVisibilityChanged.run();
    }

    /** A nested layout also needs to refresh its parent tab and active lists. */
    public void onAreaVisibilityChanged(Runnable listener) {
        areaVisibilityChanged = Objects.requireNonNull(listener);
    }

    /** Возвращает явный флаг видимости области. */
    public boolean isAreaVisible(Area area) {
        Objects.requireNonNull(area, "area");
        return switch (area) {
            case TOP -> topVisible;
            case MAIN -> mainVisible;
            case BOTTOM -> bottomVisible;
        };
    }

    /** Переключить режим расчёта высоты каркаса. */
    public void setHeightMode(HeightMode mode) {
        this.heightMode = Objects.requireNonNull(mode, "mode");
        setClassName("ipro-dock-auto", mode == HeightMode.AUTO);
    }

    /** Текущий режим расчёта высоты каркаса. */
    public HeightMode getHeightMode() {
        return heightMode;
    }

    /** Синхронизировать режим высоты каркаса по значению CSS-высоты хоста. */
    public void syncHeightModeFrom(String height) {
        boolean auto = height == null || height.isBlank() || "auto".equalsIgnoreCase(height.trim());
        setHeightMode(auto ? HeightMode.AUTO : HeightMode.FILL);
    }

    private Div slotOf(Area area) {
        return switch (area) {
            case TOP -> top;
            case MAIN -> main;
            case BOTTOM -> bottom;
        };
    }

    private static Div slot(String name) {
        Div slot = new Div();
        slot.addClassNames("ipro-dock-slot", "ipro-dock-" + name);
        return slot;
    }
}
