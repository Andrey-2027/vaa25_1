package org.ipro.form;

import com.vaadin.flow.component.HasLabel;
import com.vaadin.flow.component.HasValue;
import com.vaadin.flow.shared.Registration;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.dom.DomEvent;
import org.ipro.fetch.instance.InstanceNameBridge;
import org.ipro.form.SelectionForm;
import org.ipro.metadata.HasDisplayName;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.Map;

public class EntityField<T extends HasDisplayName> extends Div implements HasLabel,
        HasValue<EntityField.EntityValueChangeEvent<T>, T> {

    public record EntityValueChangeEvent<V>(HasValue<?, V> hasValue, V oldValue, V value, boolean fromClient)
            implements HasValue.ValueChangeEvent<V> {
        @Override public HasValue<?, V> getHasValue() { return hasValue; }
        @Override public V getOldValue() { return oldValue; }
        @Override public V getValue() { return value; }
        @Override public boolean isFromClient() { return fromClient; }
    }

    /** More specific than both listener interfaces: old value lambdas keep their source semantics. */
    @FunctionalInterface
    public interface LegacyValueChangeListener<V> extends Consumer<V>,
            HasValue.ValueChangeListener<HasValue.ValueChangeEvent<?>> {
        @Override @SuppressWarnings("unchecked")
        default void valueChanged(HasValue.ValueChangeEvent<?> event) { accept((V) event.getValue()); }
    }

    private final TextField textField;
    private final Icon statusIcon;
    private final Button browseButton;
    private final Span fieldLabel;
    private final String initialPlaceholder;
    private T selectedValue;
    private final SearchFunction<T> searchFunction;
    private LookupSelectionFormFactory<T> selectionFormFactory;
    private boolean dependencyAwareSelection;
    private boolean filterAwareSelection;
    private List<String> lookupPaths = List.of();
    /** Отбор выбора, общий для диалога и автокомплита (Б1); пусто — без ограничений. */
    private Map<String, Object> selectionFilters = Map.of();
    private java.util.function.Supplier<Map<String, Object>> selectionFilterProvider;
    private final Div suggestionPopup;
    private final Div notFoundHint;
    private final Span notFoundMessage;
    private final Span notFoundDetail;
    private boolean notFoundShown = false;
    private Grid<T> suggestionGrid;
    private boolean userEdited = false;
    private boolean suppressValueChange = false;
    private int focusedRowIndex = -1;
    private final List<Consumer<T>> valueChangeListeners = new ArrayList<>();
    private final List<HasValue.ValueChangeListener<? super EntityValueChangeEvent<T>>> hasValueListeners = new ArrayList<>();
    public record ValueChange<V>(V oldValue, V value, ValueChangeSource source) { }
    private final List<Consumer<ValueChange<T>>> changeListeners = new ArrayList<>();

    /** Source-aware events include server assignments; the legacy listener remains user-only. */
    public void addChangeListener(Consumer<ValueChange<T>> listener) { changeListeners.add(java.util.Objects.requireNonNull(listener)); }

    public EntityField(String label, SearchFunction<T> searchFunction) {
        this.searchFunction = searchFunction;
        this.initialPlaceholder = label;
        addClassName("ipro-entity-field");
        getStyle().set("position", "relative");

        fieldLabel = new Span();
        fieldLabel.getElement().getStyle()
                .set("font-size", "var(--lumo-font-size-s)")
                .set("color", "var(--lumo-secondary-text-color)")
                .set("display", "block")
                .set("margin-bottom", "2px");
        setLabel(label);

        textField = new TextField();
        textField.setWidth("350px");
        textField.setValueChangeMode(ValueChangeMode.LAZY);
        textField.setPlaceholder(label);
        textField.setAriaLabel(label);

        statusIcon = new Icon(VaadinIcon.CHECK_CIRCLE);
        statusIcon.getStyle()
                .set("width", "14px")
                .set("height", "14px")
                .set("min-width", "14px")
                .set("flex-shrink", "0");
        statusIcon.setVisible(false);

        Button browseButton = new Button(VaadinIcon.ELLIPSIS_DOTS_H.create(), e -> openSelectionDialog());
        this.browseButton = browseButton;
        browseButton.getElement().setAttribute("aria-label", label == null ? "Выбрать значение" : "Выбрать: " + label);
        browseButton.getElement().setAttribute("data-entity-browse", "");
        browseButton.addThemeVariants(ButtonVariant.LUMO_ICON);

        HorizontalLayout fieldRow = new HorizontalLayout(textField, statusIcon, browseButton);
        fieldRow.addClassName("ipro-entity-field-row");
        fieldRow.setAlignItems(FlexComponent.Alignment.CENTER);
        fieldRow.setSpacing(false);
        fieldRow.setPadding(false);

        VerticalLayout labelAndField = new VerticalLayout(fieldLabel, fieldRow);
        labelAndField.setSpacing(false);
        labelAndField.setPadding(false);

        suggestionPopup = new Div();
        suggestionPopup.getStyle()
                .set("position", "absolute")
                .set("z-index", "1000")
                .set("background", "white")
                .set("border", "1px solid #ccc")
                .set("border-radius", "4px")
                .set("box-shadow", "0 2px 8px rgba(0,0,0,0.15)")
                .set("display", "none")
                .set("overflow-y", "auto")
                .set("top", "100%")
                .set("left", "0")
                .set("width", "350px");

        suggestionGrid = new Grid<>();
        // Подписи и текст поля — единое имя (instance name), а не getDisplayName() напрямую:
        // мигрированная сущность выглядит в lookup так же, как в grid, поиске и аудите.
        suggestionGrid.addColumn(InstanceNameBridge::displayName);
        suggestionGrid.setWidthFull();
        suggestionGrid.setSelectionMode(Grid.SelectionMode.SINGLE);
        suggestionGrid.addThemeVariants();
        suggestionGrid.getElement().getStyle().set("pointer-events", "auto");

        suggestionGrid.addSelectionListener(e -> {
            if (isReadOnly()) return;
            e.getFirstSelectedItem().ifPresent(this::selectSuggestion);
        });

        suggestionGrid.getElement().addEventListener("keydown", event -> {
            String key = extractKey(event);
            if ("Enter".equals(key)) {
                if (focusedRowIndex >= 0 && focusedRowIndex < suggestionGrid.getListDataView().getItemCount()) {
                    T item = suggestionGrid.getListDataView().getItem(focusedRowIndex);
                    if (item != null) {
                        suggestionGrid.asSingleSelect().setValue(item);
                    }
                }
            } else if ("Escape".equals(key)) {
                hideSuggestion();
                textField.focus();
            } else if ("ArrowDown".equals(key)) {
                if (focusedRowIndex < suggestionGrid.getListDataView().getItemCount() - 1) {
                    focusedRowIndex++;
                    highlightRow(focusedRowIndex);
                }
            } else if ("ArrowUp".equals(key)) {
                if (focusedRowIndex > 0) {
                    focusedRowIndex--;
                    highlightRow(focusedRowIndex);
                }
            }
        }).addEventData("event.key");

        // Пустой результат поиска говорит об этом словами (§3.2), а не только красным значком.
        // Блок наложенный, как и список подсказок: раскладка формы не сдвигается.
        notFoundMessage = new Span("Ничего не найдено");
        notFoundDetail = new Span("Поиск ограничен отбором формы");
        notFoundHint = new Div(notFoundMessage, notFoundDetail);
        notFoundHint.getStyle()
                .set("padding", "var(--lumo-space-s) var(--lumo-space-m)")
                .set("font-size", "var(--lumo-font-size-s)")
                .set("color", "var(--lumo-secondary-text-color)")
                .set("display", "none");
        notFoundMessage.getStyle().set("display", "block");
        notFoundDetail.getStyle()
                .set("display", "block")
                .set("font-size", "var(--lumo-font-size-xs)");
        notFoundHint.getElement().setAttribute("role", "status");
        notFoundHint.getElement().setAttribute("aria-live", "polite");

        suggestionPopup.add(suggestionGrid, notFoundHint);

        textField.addBlurListener(e -> {
            // Подсказку «ничего не найдено» убираем при уходе из поля; список вариантов не
            // трогаем: щелчок по строке сначала снимает фокус с поля.
            if (notFoundShown) hideSuggestion();
        });

        textField.getElement().addEventListener("keydown", event -> {
            String key = extractKey(event);
            if ("Escape".equals(key)) {
                hideSuggestion();
            } else if ("Enter".equals(key)) {
                chooseSuggestionOnEnter();
            } else if ("ArrowDown".equals(key)) {
                if (!"none".equals(suggestionPopup.getStyle().get("display"))
                        && suggestionGrid.getListDataView().getItemCount() > 0) {
                    focusedRowIndex = 0;
                    highlightRow(0);
                    suggestionGrid.getElement().executeJs("this.shadowRoot.querySelector('table')?.focus()");
                } else {
                    String value = textField.getValue();
                    if (value != null && !value.isEmpty()) {
                        List<T> matches = runSearch(value);
                        if (!matches.isEmpty()) {
                            showSuggestionPopup(matches);
                            focusedRowIndex = 0;
                            highlightRow(0);
                            suggestionGrid.getElement().executeJs("this.shadowRoot.querySelector('table')?.focus()");
                        }
                    }
                }
            }
        }).addEventData("event.key");

        textField.addValueChangeListener(e -> {
            if (suppressValueChange) return;
            userEdited = true;
            String value = e.getValue();
            if (value == null || value.isEmpty()) {
                T oldValue = selectedValue;
                selectedValue = null;
                setStatusInvalid();
                hideSuggestion();
                fireValueChangeEvent(oldValue, null);
                return;
            }
            List<T> matches = runSearch(value);
            if (matches.size() == 1
                    && InstanceNameBridge.displayName(matches.get(0)).equalsIgnoreCase(value)) {
                T oldValue = selectedValue;
                selectedValue = matches.get(0);
                setStatusValid();
                hideSuggestion();
                fireValueChangeEvent(oldValue, selectedValue);
            } else if (!matches.isEmpty()) {
                T oldValue = selectedValue;
                selectedValue = null;
                setStatusSearching();
                showSuggestionPopup(matches);
                if (oldValue != null) {
                    fireValueChangeEvent(oldValue, null);
                }
            } else {
                T oldValue = selectedValue;
                selectedValue = null;
                setStatusNotFound();
                showNotFoundHint();
                if (oldValue != null) {
                    fireValueChangeEvent(oldValue, null);
                }
            }
        });

        add(labelAndField, suggestionPopup);
    }

    /** Поиск автокомплита с действующим отбором выбора (Б1); без отбора — как раньше. */
    private List<T> runSearch(String term) {
        Map<String, Object> selectionFilters = getSelectionFilters();
        if (searchFunction instanceof LookupSearchFunction<T> lookup)
            return lookup.search(term, selectionFilters, lookupPaths);
        if (selectionFilters.isEmpty()) {
            return searchFunction.search(term);
        }
        return ((FilterableSearchFunction<T>) searchFunction).search(term, selectionFilters);
    }

    private static String extractKey(DomEvent event) {
        var eventData = event.getEventData();
        if (eventData.has("key")) {
            return eventData.get("key").asText("");
        } else if (eventData.has("event.key")) {
            return eventData.get("event.key").asText("");
        }
        return "";
    }

    private void highlightRow(int index) {
        suggestionGrid.getElement().executeJs(
                """
                const rows = this.shadowRoot.querySelectorAll('tr');
                rows.forEach(r => r.style.removeProperty('background-color'));
                if (rows[$0]) {
                    rows[$0].style.backgroundColor = 'var(--lumo-primary-color-10pct)';
                }
                """, index);
    }

    private void showSuggestionPopup(List<T> matches) {
        notFoundShown = false;
        focusedRowIndex = -1;
        notFoundHint.getStyle().set("display", "none");
        suggestionGrid.setVisible(true);
        suggestionGrid.setItems(new ArrayList<>(matches));
        suggestionPopup.setHeight((matches.size() * 40 + 10) + "px");
        suggestionPopup.getStyle().set("display", "block");
    }

    /**
     * Ничего не найдено: вместо списка подсказок — серая строка. Если на поле действует отбор
     * выбора (Б1), добавляется пояснение, что поиск им ограничен. Прежние варианты из списка
     * убираются, чтобы стрелка вниз не уходила в устаревшие строки.
     */
    private void showNotFoundHint() {
        focusedRowIndex = -1;
        suggestionGrid.setItems(new ArrayList<>());
        suggestionGrid.setVisible(false);
        notFoundDetail.setVisible(!getSelectionFilters().isEmpty());
        notFoundHint.getStyle().set("display", "block");
        suggestionPopup.setHeight("auto");
        suggestionPopup.getStyle().set("display", "block");
        notFoundShown = true;
    }

    private void hideSuggestion() {
        notFoundShown = false;
        focusedRowIndex = -1;
        suggestionPopup.getStyle().set("display", "none");
    }

    /** Показана ли подсказка «ничего не найдено» (для проверки в тестах). */
    boolean isNotFoundHintShown() {
        return notFoundShown;
    }

    String notFoundHintText() {
        return notFoundDetail.isVisible()
            ? notFoundMessage.getText() + " " + notFoundDetail.getText()
            : notFoundMessage.getText();
    }

    private void setStatusValid() {
        if (!userEdited) return;
        statusIcon.setIcon(VaadinIcon.CHECK_CIRCLE);
        statusIcon.getStyle().set("color", "green");
        statusIcon.setVisible(true);
        textField.getElement().getThemeList().remove("error");
    }

    private void setStatusInvalid() {
        if (!userEdited) return;
        statusIcon.setVisible(false);
        textField.getElement().getThemeList().remove("error");
    }

    private void setStatusNotFound() {
        if (!userEdited) return;
        statusIcon.setIcon(VaadinIcon.CLOSE_CIRCLE);
        statusIcon.getStyle().set("color", "red");
        statusIcon.setVisible(true);
        textField.getElement().getThemeList().add("error");
    }

    private void setStatusSearching() {
        if (!userEdited) return;
        statusIcon.setIcon(VaadinIcon.SEARCH);
        statusIcon.getStyle().set("color", "gray");
        statusIcon.setVisible(true);
        textField.getElement().getThemeList().remove("error");
    }

    /**
     * Переопределяет дефолтную реализацию {@link HasLabel} (которая просто ставит DOM-атрибут
     * "label", не влияющий на рендер обычного {@code Div}) — реально показывает/скрывает
     * внутренний {@code Span}. {@code null}/пустая строка скрывают его полностью (без
     * зарезервированного пустого места) — нужно, когда подпись вместо этого рисует
     * {@code FormLayout.addFormItem(...)} снаружи (см. {@code ItemForm.addAsFormItem}).
     */
    @Override
    public void setLabel(String label) {
        boolean hasLabel = label != null && !label.isEmpty();
        fieldLabel.setText(hasLabel ? label : "");
        fieldLabel.setVisible(hasLabel);
        if (!hasLabel && textField != null
                && java.util.Objects.equals(textField.getPlaceholder(), initialPlaceholder)) {
            textField.setPlaceholder("");
        }
    }

    @Override
    public String getLabel() {
        return fieldLabel.getText();
    }

    /**
     * Фабрика модального диалога выбора — резолвит колонки/заголовок из
     * {@code @EntityMetadata.selectColumns()} целевой сущности. Устанавливается вызывающим кодом
     * (см. {@code FieldFactory.createEntityField}) сразу после конструктора.
     */
    public void setSelectionFormFactory(Function<Consumer<T>, SelectionForm<T>> selectionFormFactory) {
        if (selectionFilterProvider != null) throw new IllegalStateException("Selection factory cannot carry dynamic filters");
        if (!lookupPaths.isEmpty()) throw new IllegalStateException("Selection factory cannot carry lookup dependencies");
        if (!selectionFilters.isEmpty()) throw new IllegalStateException("Selection factory cannot carry fixed filters");
        this.selectionFormFactory = (onSelect, filters, paths) -> selectionFormFactory.apply(onSelect);
        dependencyAwareSelection = false;
        filterAwareSelection = false;
    }

    public void setSelectionFormFactory(LookupSelectionFormFactory<T> factory) {
        selectionFormFactory = java.util.Objects.requireNonNull(factory);
        dependencyAwareSelection = true;
        filterAwareSelection = true;
    }

    public void setLookupPaths(List<String> paths) {
        var copy = List.copyOf(new java.util.LinkedHashSet<>(paths));
        if (copy.stream().anyMatch(String::isBlank)) throw new IllegalArgumentException("Blank lookup dependency");
        if (!copy.isEmpty() && (!(searchFunction instanceof LookupSearchFunction) || !dependencyAwareSelection))
            throw new IllegalStateException("Field '" + getLabel() + "' requires dependency-aware autocomplete and selection factories");
        lookupPaths = copy;
    }

    public List<String> getLookupPaths() { return lookupPaths; }

    public void setSelectionFilterProvider(java.util.function.Supplier<Map<String, Object>> provider) {
        if (!filterAwareSelection || !(searchFunction instanceof FilterableSearchFunction))
            throw new IllegalStateException("Selection provider requires filter-aware autocomplete and dialog factories");
        selectionFilterProvider = java.util.Objects.requireNonNull(provider);
    }

    /** Evaluated for each autocomplete request and each dialog query. */
    public Map<String, Object> getSelectionFilters() {
        if (selectionFilterProvider == null) return selectionFilters;
        var result = new java.util.LinkedHashMap<>(selectionFilters);
        selectionFilterProvider.get().forEach((path, value) -> {
            if (path != null && !path.isBlank() && value != null) {
                if (result.containsKey(path) && !java.util.Objects.equals(result.get(path), value))
                    throw new IllegalStateException("Conflicting selection parameter '" + path + "'");
                result.put(path, value);
            }
        });
        return java.util.Collections.unmodifiableMap(result);
    }

    /** Changes the fixed filter while retaining the standard factory and its lookup dependencies. */
    public void setSelectionFilter(Map<String, Object> filters) {
        if (filters != null && !filters.isEmpty() && !filterAwareSelection)
            throw new IllegalStateException("Selection factory cannot carry fixed filters; use a filter-aware factory");
        updateSelectionFilters(filters);
    }

    /**
     * Установить фабрику выбора с фиксированными фильтрами (фабрика — обычно
     * {@link SelectionFormAssembler} через {@link SelectionFormFactory}).
     *
     * <p>Тот же отбор действует и в автокомплите (Б1): иначе ограничение обходилось бы вводом
     * с клавиатуры. Для этого функция поиска поля должна быть {@link FilterableSearchFunction};
     * поле с обычной функцией не может применить отбор, и это ошибка конфигурации, а не повод
     * молча потерять ограничение.</p>
     */
    public void setSelectionFilter(Map<String, Object> filters,
                                   SelectionFormFactory<T> assembler) {
        updateSelectionFilters(filters);
        if (assembler instanceof LookupSelectionFormFactory<T> lookup) {
            setSelectionFormFactory(lookup);
        } else {
            if (!lookupPaths.isEmpty()) throw new IllegalStateException("Selection filter factory cannot carry lookup dependencies");
            selectionFormFactory = (onSelect, fixed, paths) -> assembler.create(onSelect, fixed);
            dependencyAwareSelection = false;
            filterAwareSelection = true;
        }
    }

    private void updateSelectionFilters(Map<String, Object> filters) {
        Map<String, Object> copy = new java.util.LinkedHashMap<>();
        if (filters != null) {
            filters.forEach((path, value) -> {
                if (path != null && !path.isBlank() && value != null) copy.put(path, value);
            });
        }
        if (!copy.isEmpty() && !(searchFunction instanceof FilterableSearchFunction)) {
            throw new IllegalStateException("Поле «" + getLabel() + "»: функция поиска не умеет"
                + " применять отбор выбора " + copy.keySet() + ". Автокомплит предлагал бы то,"
                + " что диалог выбора не покажет. Создайте поле с FilterableSearchFunction.");
        }
        this.selectionFilters = java.util.Collections.unmodifiableMap(copy);
    }

    private void openSelectionDialog() {
        if (isReadOnly()) return;
        if (selectionFormFactory == null) {
            throw new IllegalStateException(
                "selectionFormFactory не задан — вызовите setSelectionFormFactory() перед использованием");
        }
        var form = selectionFormFactory.create(this::onSelectedInDialog, getSelectionFilters(), lookupPaths);
        if (selectionFilterProvider != null) form.setFixedFilterProvider(this::getSelectionFilters);
        form.open();
    }

    private void onSelectedInDialog(T selected) {
        if (selected == null || isReadOnly()) return;
        T oldValue = this.selectedValue;
        this.selectedValue = selected;
        this.userEdited = true;
        this.suppressValueChange = true;
        this.textField.setValue(InstanceNameBridge.displayName(selected));
        this.suppressValueChange = false;
        setStatusValid();
        fireValueChangeEvent(oldValue, selected);
    }

    public T getValue() {
        return selectedValue;
    }
    /** Allow a surrounding FormLayout to size the input, including narrow containers. */
    public void setInputWidth(String width) {
        textField.setWidth(width); textField.getStyle().set("min-width", "0").set("flex", "1");
        textField.getParent().ifPresent(row -> row.getElement().getStyle().set("width", "100%").set("min-width", "0"));
        suggestionPopup.getStyle().set("width", width);
    }

    public void setValue(T value) {
        T oldValue = selectedValue;
        this.selectedValue = value;
        userEdited = false;
        suppressValueChange = true;
        if (value != null) {
            textField.setValue(InstanceNameBridge.displayName(value));
        } else {
            textField.clear();
        }
        suppressValueChange = false;
        notifyChange(oldValue, value, ValueChangeSource.HANDLER);
        statusIcon.setVisible(false);
        textField.getElement().getThemeList().remove("error");
        hideSuggestion();
    }

    public void clear() {
        setValue(null);
    }

    public void setReadOnly(boolean readOnly) {
        textField.setReadOnly(readOnly);
        browseButton.setEnabled(!readOnly);
        if (readOnly) hideSuggestion();
    }

    public boolean isReadOnly() {
        return textField.isReadOnly();
    }

    @Override public void setRequiredIndicatorVisible(boolean visible) { textField.setRequiredIndicatorVisible(visible); }
    @Override public boolean isRequiredIndicatorVisible() { return textField.isRequiredIndicatorVisible(); }

    /** Standard Vaadin subscription: server assignments are included, with isFromClient=false. */
    @Override public Registration addValueChangeListener(HasValue.ValueChangeListener<? super EntityValueChangeEvent<T>> listener) {
        java.util.Objects.requireNonNull(listener);
        hasValueListeners.add(listener);
        return () -> hasValueListeners.remove(listener);
    }

    /** Unambiguous standard event API when the receiver is an EntityField rather than HasValue. */
    public Registration addHasValueChangeListener(HasValue.ValueChangeListener<? super EntityValueChangeEvent<T>> listener) {
        return addValueChangeListener(listener);
    }

    /** Compatibility overload chosen for existing value lambdas and method references. */
    public Registration addValueChangeListener(LegacyValueChangeListener<T> listener) {
        java.util.Objects.requireNonNull(listener);
        valueChangeListeners.add(listener);
        return () -> valueChangeListeners.remove(listener);
    }

    /**
     * Добавить слушателя изменения значения. Вызывается при любом изменении selectedValue:
     * - выбор из автокомплита (dropdown)
     * - выбор из SelectionForm (модальный диалог)
     * - успешный ручной ввод (когда найдено ровно одно совпадение)
     * - очистка поля
     *
     * НЕ вызывается при программной установке значения через setValue() — чтобы избежать
     * циклических вызовов при инициализации формы.
     *
     * @param listener Consumer, принимающий новое значение (может быть null)
     */
    public void addValueChangeListener(Consumer<T> listener) {
        valueChangeListeners.add(java.util.Objects.requireNonNull(listener));
    }

    /**
     * Удалить слушателя изменения значения.
     */
    public void removeValueChangeListener(Consumer<T> listener) {
        valueChangeListeners.remove(listener);
    }

    /**
     * Уведомить всех слушателей об изменении значения. Вызывается только при изменении
     * пользователем (userEdited), не при программной установке через setValue().
     */
    private void fireValueChangeEvent(T oldValue, T newValue) {
        if (!userEdited) return;
        if (java.util.Objects.equals(oldValue, newValue)) return;
        notifyChange(oldValue, newValue, ValueChangeSource.USER);
        for (Consumer<T> listener : List.copyOf(valueChangeListeners)) {
            listener.accept(newValue);
        }
    }

    /** Applies a chosen suggestion, whether from the grid or Enter in the text field. */
    private void selectSuggestion(T item) {
        if (item == null || isReadOnly()) return;
        T oldValue = selectedValue;
        selectedValue = item;
        userEdited = true;
        suppressValueChange = true;
        textField.setValue(InstanceNameBridge.displayName(selectedValue));
        suppressValueChange = false;
        setStatusValid();
        hideSuggestion();
        fireValueChangeEvent(oldValue, selectedValue);
    }

    /**
     * Enter in the text field chooses the highlighted suggestion, or the only match when no
     * suggestion is highlighted. Returns false for multiple matches without an active row.
     */
    boolean chooseSuggestionOnEnter() {
        if (isReadOnly() || "none".equals(suggestionPopup.getStyle().get("display"))) return false;
        int count = suggestionGrid.getListDataView().getItemCount();
        int index = focusedRowIndex >= 0 ? focusedRowIndex : count == 1 ? 0 : -1;
        if (index < 0 || index >= count) return false;
        T item = suggestionGrid.getListDataView().getItem(index);
        if (item == null) return false;
        selectSuggestion(item);
        return true;
    }

    private void notifyChange(T oldValue, T value, ValueChangeSource source) {
        if (java.util.Objects.equals(oldValue, value)) return;
        var event = new ValueChange<>(oldValue, value, source);
        for (var listener : List.copyOf(changeListeners)) listener.accept(event);
        var standard = new EntityValueChangeEvent<>(this, oldValue, value, source == ValueChangeSource.USER);
        for (var listener : List.copyOf(hasValueListeners)) listener.valueChanged(standard);
    }
}
