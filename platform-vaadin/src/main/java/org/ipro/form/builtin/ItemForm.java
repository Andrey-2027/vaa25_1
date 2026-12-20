package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.ComponentUtil;
import com.vaadin.flow.shared.Registration;
import com.vaadin.flow.component.HasLabel;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.notification.NotificationVariant;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import org.ipro.form.CommandBar;
import org.ipro.form.CommandPanel;
import org.ipro.form.FormCommand;
import org.ipro.form.FormKeyboard;
import org.ipro.form.FormSaveHandler;
import org.ipro.form.FormSaveResult;
import org.ipro.form.BindingDescriptor;
import org.ipro.form.FieldFactory;
import org.ipro.form.FieldRenderer;
import org.ipro.form.FormBinding;
import org.ipro.form.FormBindingRegistry;
import org.ipro.form.action.ReadOnlyReason;
import org.ipro.form.action.ActionId;
import org.ipro.form.action.CrudAction;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.ipro.form.builder.layout.CustomNode;
import org.ipro.form.builder.layout.DisplayNode;
import org.ipro.form.builder.layout.FieldNode;
import org.ipro.form.builder.layout.ItemFormLayout;
import org.ipro.form.builder.layout.LayoutNode;
import org.ipro.form.builder.layout.PanelNode;
import org.ipro.form.builder.layout.RemainingFieldsNode;
import org.ipro.form.builder.layout.SectionNode;
import org.ipro.form.builder.layout.ElementNode;
import org.ipro.form.builder.layout.Layout;
import org.ipro.form.builder.layout.FormAdjust;
import org.ipro.form.builder.FormBehavior;
import org.ipro.form.builder.layout.TabDefinition;
import org.ipro.form.builder.layout.TabSheetNode;
import org.ipro.metadata.ColumnPath;
import org.ipro.metadata.EntityMetadataInfo;
import org.ipro.metadata.FieldMetadataInfo;
import org.ipro.metadata.HasDisplayName;
import org.ipro.form.EntityField;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.telemetry.api.OperationScope;
import org.ipro.telemetry.core.TelemetryBridge;


import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Универсальная форма элемента. Генерируется из EntityMetadataInfo (или, для строк
 * табличных частей, напрямую из списка FieldMetadataInfo — см. конструктор без метаданных).
 *
 * Содержит:
 *   - FormLayout с полями, автоматически созданными FieldFactory
 *   - FormBindingRegistry с биндингами для каждого поля
 *   - 0..N табличных частей (ItemTable) — см. addTableSection(). Одна секция — без
 *     закладок; 2 и более — автоматически переключается на TabSheet
 *   - Footer для кнопок "Сохранить"/"Отмена" (добавляются через withDefaultButtons или вручную)
 *
 * Использование:
 * <pre>
 * EntityMetadataInfo meta = resolver.resolve(Nomenclature.class);
 * ItemForm&lt;Nomenclature&gt; form = new ItemForm&lt;&gt;(meta, fieldFactory);
 * form.setEntity(nomenclature);  // для редактирования
 * // или
 * form.setEntityFactory(() -&gt; new Nomenclature());  // для нового
 * form.withDefaultButtons();
 * </pre>
 *
 * Табличные части подключаются автоматически через TableSectionFactory (см.
 * FormResolver/ItemFormWrapperView) — вызывающему коду вручную создавать ItemTable не нужно.
 */
public class ItemForm<T extends IdentifiableEntity<Long>> extends VerticalLayout
        implements org.ipro.form.Dirtyable,
                   org.ipro.form.Savable {

    private EntityMetadataInfo metadata; // null для legacy-форм строк табличных частей
    private final java.util.List<Consumer<T>> entityStateListeners = new java.util.ArrayList<>();

    public void addEntityStateListener(Consumer<T> listener) {
        entityStateListeners.add(listener);
        listener.accept(entity);
    }
    private Class<T> entityClass;
    private FieldFactory fieldFactory;
    private final FormBindingRegistry registry = new FormBindingRegistry();
    private List<FieldMetadataInfo> layoutFields = List.of();
    private List<String> readPaths = List.of();
    private org.ipro.form.RelatedFields relatedFields;
    public record FieldChange(String field, Object oldValue, Object value, org.ipro.form.ValueChangeSource source) { }
    private final java.util.Map<String, List<Consumer<FieldChange>>> fieldChangeListeners = new java.util.LinkedHashMap<>();
    private final java.util.Set<Component> observedInputs = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private int savedStateDepth;

    public final void addFieldChangeListener(String field, Consumer<FieldChange> listener) {
        listenToFieldChanges(field, listener);
    }

    /** A removable behavior subscription owned by one opening. */
    public final Registration listenToFieldChanges(String field, Consumer<FieldChange> listener) {
        var binding = registry.getBinding(field).orElseThrow(() -> new IllegalArgumentException("Unknown behavior field '" + field + "'"));
        observe(binding);
        var listeners = fieldChangeListeners.computeIfAbsent(field, key -> new ArrayList<>());
        listeners.add(java.util.Objects.requireNonNull(listener));
        return () -> listeners.remove(listener);
    }

    private void observe(org.ipro.form.FormBinding binding) {
        Component component = binding.getComponent();
        if (!observedInputs.add(component)) return;
        if (component instanceof org.ipro.form.EntityField<?> reference) {
            reference.addChangeListener(event -> fieldChanged(binding.getFieldName(), event.oldValue(), event.value(), event.source()));
        } else if (component instanceof com.vaadin.flow.component.HasValue<?, ?> input) {
            input.addValueChangeListener(event -> fieldChanged(binding.getFieldName(), event.getOldValue(), event.getValue(),
                event.isFromClient() ? org.ipro.form.ValueChangeSource.USER : org.ipro.form.ValueChangeSource.HANDLER));
        } else throw new IllegalArgumentException("Element is not a value field: " + binding.getFieldName());
    }

    private void fieldChanged(String field, Object oldValue, Object value, org.ipro.form.ValueChangeSource source) {
        if (java.util.Objects.equals(oldValue, value)) return;
        if (isLoadingValues()) source = savedStateDepth > 0 ? org.ipro.form.ValueChangeSource.SAVED_STATE
            : org.ipro.form.ValueChangeSource.INITIAL_LOAD;
        var change = new FieldChange(field, oldValue, value, source);
        embeddedFieldChangeDepth++;
        if (source == org.ipro.form.ValueChangeSource.USER || source == org.ipro.form.ValueChangeSource.HANDLER)
            embeddedChangedFields.add(field);
        boolean success = false;
        try {
            if (relatedFields != null) relatedFields.changed(change);
            for (var listener : List.copyOf(fieldChangeListeners.getOrDefault(field, List.of()))) listener.accept(change);
            success = true;
        } finally {
            embeddedFieldChangeDepth--;
            if (embeddedFieldChangeDepth == 0 && !deliveringLoadedHandlers) {
                if (success) refreshEmbeddedContext(); else embeddedChangedFields.clear();
            }
        }
    }

    public final List<String> getReadPaths() { return readPaths; }
    private final java.util.Set<String> explicitlyPlacedFields = new java.util.HashSet<>();
    private FormLayout formLayout;
    private HorizontalLayout footer;
    /** Командная панель карточки (над бейджем режима); по ней же тесты и хосты: {@code CommandBar.forForm}. */
    private final CommandPanel commands = new CommandPanel();
    /** «Записать и закрыть» из {@link #withDefaultCommands()}; null, пока стандартные команды не подключены. */
    private FormCommand saveAndCloseCommand;
    private FormCommand writeCommand;
    private FormCommand closeCommand;
    private Registration saveShortcut;
    private boolean descriptionForm;
    private boolean initialized;
    private boolean initialFocusRequested;
    private int loadingValues;
    private final List<Runnable> loadedHandlers = new ArrayList<>();
    private final org.ipro.form.builder.ExternalFormSupport<T> externalFields =
        new org.ipro.form.builder.ExternalFormSupport<>(this, registry);

    protected final <V, C extends Component & com.vaadin.flow.component.HasValue<?, V>>
            org.ipro.form.builder.External<T, V, C> external(String key,
                org.ipro.form.builder.ValueType<V> type, Supplier<C> factory) {
        return externalFields.external(key, type, factory);
    }

    protected final org.ipro.form.builder.FormLifecycle<T> lifecycle(FormBehavior behavior) {
        return externalFields.lifecycle(behavior);
    }

    /** Must be selected before building. Runtime callbacks and unsafe custom factories are skipped. */
    public final void enablePreviewMode() {
        if (initialized) throw new IllegalStateException("Preview mode must be selected before build");
        externalFields.preview();
    }
    public final void refreshExternalAccess() { externalFields.refreshAccess(); }
    /** Actual destruction, distinct from temporary detach/reattach. */
    public final void disposeOpening() { externalFields.dispose(); }

    /**
     * Режим, запрошенный через {@link #setReadOnly(boolean)} / {@link #setReadOnly(ReadOnlyReason)}.
     * Хранится на форме, а не выводится из реестра биндингов: реестр без биндингов сообщает
     * {@code false} даже после {@code setReadOnly(true)}, и кнопка сохранилась бы в read-only-форме
     * без metadata-полей (E1.0a).
     */
    private boolean readOnlyMode;
    private Object openingCatalogOwner;
    private org.ipro.metadata.CatalogOwnerDescriptor catalogOwner() {
        return metadata == null ? null : org.ipro.form.CatalogOwnerForms.ownerOf(entityClass);
    }
    private void refreshOwnerLock() {
        var owner = catalogOwner();
        if (owner != null) registry.getBinding(owner.property()).ifPresent(b ->
            b.setLocked(openingCatalogOwner != null || entity != null && entity.getId() != null));
    }
    private void requireSameOpeningOwner(T value) {
        var owner = catalogOwner();
        if (owner != null && openingCatalogOwner instanceof IdentifiableEntity<?> expected && value != null) {
            Object actual = metadata.getFieldByName(owner.property()).getValue(value);
            if (!(actual instanceof IdentifiableEntity<?> reference) || !expected.getId().equals(reference.getId()))
                throw new IllegalArgumentException("Entity does not match the opening catalog owner");
        }
    }

    /**
     * Кнопки «Сохранить», созданные {@link #addSaveButton()}: единственный источник
     * истины о том, какие кнопки обязаны подчиняться read-only. Определять их по
     * тексту «Сохранить» нельзя — текст не является идентификатором действия.
     */
    private final List<Button> saveButtons = new ArrayList<>();

    /**
     * Причина текущего режима просмотра (E1.5, §2.5 плана E1): {@code null} в режиме редактирования.
     * Типизированная, а не строка: бейдж о правах показывается только для отказа в правах, а не для
     * типа, который просто не умеет менять запись.
     */
    private ReadOnlyReason readOnlyReason;

    /** Бейдж "Только просмотр" (Фаза 4): текст причины, если запись открыта без прав. */
    private Span readOnlyNotice;

    // Read-only поля по пути через точку (см. renderDisplayField) — обновляются при setEntity(),
    // отдельно от FormBindingRegistry, т.к. FormBinding требует реального FieldMetadataInfo
    // сущности, а путь через точку на него не ложится.
    private final List<Consumer<T>> displayRefreshers = new ArrayList<>();

    private T entity;

    /** Табличные части: хранением, отображением и коммитом владеет хост. */
    private ItemSectionHost<T> sections;
    private Supplier<T> entityFactory;
    private Runnable onSave;
    private FormSaveResult<T> lastSaveResult;
    private long saveSequence;
    private FormSaveResult.CommittedUiFailure<T> recovery;
    private FormSaveResult.Uncertain<T> uncertain;
    private Long recoveryId;
    private FormSaveResult.Phase applicationPhase = FormSaveResult.Phase.APPLY;
    private Runnable onWrite;
    private Runnable onCancel;
    private FormSaveHandler<T> saveHandler;

    /** История изменений записи (этап 10): кнопкой владеет хост, см. {@link ItemHistory}. */
    private ItemHistory<T> history;
    private Supplier<org.ipro.form.spi.RecordHistoryOpener> recordHistoryOpener = () -> null;

    /** Infrastructure extension; does not change entity bindings or persistence state. */
    public final void setRecordHistoryOpener(Supplier<org.ipro.form.spi.RecordHistoryOpener> opener) {
        recordHistoryOpener = java.util.Objects.requireNonNull(opener);
        if (history != null) history.update();
    }

    /** New API: an empty shell. The resolver builds it after the subclass constructor returns. */
    protected ItemForm() { descriptionForm = true; }

    protected ItemFormLayout layout(Layout l) { return l.of(l.remainingFields()); }
    protected void adjust(FormAdjust a) { }
    protected void behavior(FormBehavior b) { }
    protected void parameters(org.ipro.form.builder.FormParameters p) { }
    private org.ipro.form.registry.EmbeddedListFactory embeddedListFactory;
    private org.ipro.form.registry.EmbeddedQueryListFactory embeddedQueryListFactory;
    public final void setEmbeddedQueryListFactory(org.ipro.form.registry.EmbeddedQueryListFactory factory) {
        if (initialized) throw new IllegalStateException("Query list factory must be supplied before form assembly");
        embeddedQueryListFactory = java.util.Objects.requireNonNull(factory);
    }
    private final List<EmbeddedListHost> embeddedLists = new ArrayList<>();
    private final java.util.Set<String> embeddedChangedFields = new java.util.LinkedHashSet<>();
    private int embeddedFieldChangeDepth;
    private boolean deliveringLoadedHandlers;
    private final List<Runnable> embeddedTabVisibility = new ArrayList<>();
    private final java.util.Set<Component> hiddenLayoutElements = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private boolean synchronizingEmbeddedLists;

    /** Infrastructure is installed by the resolver before evaluating a new-API description. */
    public final void setEmbeddedListFactory(org.ipro.form.registry.EmbeddedListFactory factory) {
        if (initialized) throw new IllegalStateException("Embedded list factory must be supplied before form assembly");
        embeddedListFactory = java.util.Objects.requireNonNull(factory);
    }

    protected final org.ipro.form.registry.EmbeddedListFactory embeddedListFactory() {
        return java.util.Objects.requireNonNull(embeddedListFactory, "Embedded list factory is not installed");
    }
    private org.ipro.form.builder.FormParameters openingParameters;

    /** Called by the annotated-form factory before layout, behavior or editor creation. */
    public final void setOpeningParameters(java.util.Map<String, Object> supplied) {
        if (!descriptionForm || initialized) throw new IllegalStateException("Opening parameters require an empty new-API form");
        var declaration = new org.ipro.form.builder.FormParameters();
        parameters(declaration);
        declaration.bind(supplied);
        openingParameters = declaration;
    }

    public final <V> V getOpeningParameter(org.ipro.form.builder.FormParameter<V> parameter) {
        if (openingParameters == null) setOpeningParameters(java.util.Map.of());
        return openingParameters.get(parameter);
    }

    /** Component-free description evaluation on an empty instance (also used at startup). */
    @SuppressWarnings("unchecked")
    public final ItemFormLayout describeLayout(EntityMetadataInfo info) {
        if (!descriptionForm || initialized || getChildren().findAny().isPresent())
            throw new IllegalStateException("Description requires an empty new-API form: " + getClass().getName());
        entityClass = (Class<T>) info.getEntityClass();
        metadata = info;
        layoutFields = List.copyOf(info.getFormFields());
        try {
            Layout declaration = new Layout(info, getClass().getName());
            declaration.verifyResult(java.util.Objects.requireNonNull(layout(declaration), "layout result"));
            externalFields.beginDescription();
            declaration.validateExternalPlacement(field -> externalFields.validate(field, metadata));
            externalFields.validateAllPlaced();
            declaration.expandRemaining();
            adjust(new FormAdjust(declaration));
            ItemFormLayout result = declaration.compile();
            explicitlyPlacedFields.clear();
            externalFields.beginDescription();
            validateLayout(result.nodes(), new java.util.HashSet<>(), new java.util.HashSet<>(), new int[1]);
            if (getChildren().findAny().isPresent()) throw new IllegalStateException("layout/adjust must not create UI children");
            return result;
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("Form " + getClass().getName() + ": " + failure.getMessage(), failure);
        }
    }

    public final boolean isDescriptionBuilt() { return initialized; }
    public final boolean isDescriptionForm() { return descriptionForm; }

    /** Startup-only callback reference check; no editors or handlers are created. */
    public final void validateDescriptionBehavior(ItemFormLayout definition) {
        if (initialized) throw new IllegalStateException("Startup validation requires an empty form");
        explicitlyPlacedFields.clear();
        externalFields.beginDescription();
        validateLayout(definition.nodes(), new java.util.HashSet<>(), new java.util.HashSet<>(), new int[1]);
        if (openingParameters == null) setOpeningParameters(java.util.Map.of());
        behavior(FormBehavior.forDescription(explicitlyPlacedFields.stream().filter(name -> !name.contains(".")).collect(java.util.stream.Collectors.toSet()), openingParameters));
        if (getChildren().findAny().isPresent()) throw new IllegalStateException("Behavior declaration must not create children");
    }

    /** Idempotent resolver boundary, before customizers, section attachment and population. */
    public final void buildDescription(EntityMetadataInfo info, FieldFactory factory) {
        if (initialized) return;
        if (openingParameters == null) setOpeningParameters(java.util.Map.of());
        ItemFormLayout definition = describeLayout(info);
        fieldFactory = factory;
        buildLayout(definition);
        if (externalFields.isPreview()) setReadOnly(ReadOnlyReason.requested());
        setHeight("auto");
        behavior(externalFields.isPreview()
            ? FormBehavior.forDescription(explicitlyPlacedFields, openingParameters) : new FormBehavior(this));
        addAttachListener(event -> event.getUI().beforeClientResponse(this, context -> {
            if (initialFocusRequested) return;
            initialFocusRequested = true;
            for (var binding : registry.getAll()) {
                Component component = binding.getComponent();
                if (component.isAttached() && focusEditor(component)) break;
            }
        }));
    }

    private boolean focusEditor(Component component) {
        for (Component ancestor = component; ancestor != null; ancestor = ancestor.getParent().orElse(null))
            if (!ancestor.isVisible()) return false;
        if (component instanceof com.vaadin.flow.component.HasEnabled enabled && !enabled.isEnabled()) return false;
        if (component instanceof com.vaadin.flow.component.Focusable<?> focusable) { focusable.focus(); return true; }
        return component.getChildren().anyMatch(this::focusEditor);
    }

    public final boolean isLoadingValues() { return loadingValues > 0; }
    public final void addLoadedHandler(Runnable handler) { loadedHandlers.add(java.util.Objects.requireNonNull(handler)); }
    private void loaded() {
        if (loadingValues == 0) {
            applicationPhase = FormSaveResult.Phase.STATE_CALLBACK;
            try {
                deliveringLoadedHandlers = true;
                try { if (!externalFields.isPreview()) loadedHandlers.forEach(Runnable::run); }
                finally { deliveringLoadedHandlers = false; embeddedChangedFields.clear(); }
                synchronizeEmbeddedLists();
                externalFields.completeLoad();
            } catch (RuntimeException | Error failure) {
                externalFields.failedApplication(failure);
                throw failure;
            }
        }
    }

    /** One saved snapshot includes the header, returned rows and the clean baseline. */
    public final void applySavedState(Runnable apply) {
        loadingValues++;
        savedStateDepth++;
        boolean success = false;
        try { apply.run(); success = true; }
        finally {
            savedStateDepth--; loadingValues--;
            if (success) loaded(); else externalFields.failedApplication();
        }
    }

    /**
     * Создать форму со всеми полями из метаданных.
     */
    public ItemForm(EntityMetadataInfo metadata, FieldFactory fieldFactory) {
        this(metadata, fieldFactory, (List<String>) null);
    }

    /**
     * Создать форму с фильтрацией полей.
     *
     * @param metadata метаданные сущности
     * @param fieldFactory фабрика полей
     * @param fieldNames список имён полей для отображения (null = все поля)
     *
     * Пример:
     * <pre>
     * // Только поля "code", "name", "description"
     * ItemForm&lt;Nomenclature&gt; form = new ItemForm&lt;&gt;(
     *     meta,
     *     fieldFactory,
     *     List.of("code", "name", "description")
     * );
     * </pre>
     */
    @SuppressWarnings("unchecked")
    public ItemForm(EntityMetadataInfo metadata, FieldFactory fieldFactory, List<String> fieldNames) {
        this(
            (Class<T>) metadata.getEntityClass(),
            metadata.getFormFields(),
            fieldFactory,
            metadata,
            fieldNames == null || fieldNames.isEmpty()
                ? new ItemFormLayout(List.of(new RemainingFieldsNode()))
                : fieldsLayout(filterFields(metadata.getFormFields(), fieldNames))
        );
    }

    /**
     * Создать форму с произвольным layout'ом (панели/вкладки/кастомные компоненты) вместо
     * плоского списка полей — конструируется напрямую из record'ов {@code FieldNode}/
     * {@code PanelNode}/{@code TabSheetNode}/{@code CustomNode}, без отдельного builder'а.
     * Табличные части подключаются после конструктора; SectionNode задаёт их место.
     * Секции без такого узла остаются внизу формы.
     *
     * Пример:
     * <pre>
     * ItemFormLayout layout = new ItemFormLayout(List.of(
     *     new FieldNode("code"),
     *     new PanelNode(List.of(new FieldNode("date"), new FieldNode("numReg"))),
     *     new FieldNode("comment")
     * ));
     * </pre>
     */
    @SuppressWarnings("unchecked")
    public ItemForm(EntityMetadataInfo metadata, FieldFactory fieldFactory, ItemFormLayout layout) {
        this((Class<T>) metadata.getEntityClass(), metadata.getFormFields(), fieldFactory, metadata, layout);
    }

    /**
     * Создать форму без EntityMetadataInfo — напрямую из класса и списка полей.
     * Используется ItemTable для диалога добавления/редактирования строки табличной части,
     * у которой нет @EntityMetadata (только @TableSectionMetadata + @FieldMetadata на полях).
     *
     * getMetadata() для формы, созданной этим конструктором, возвращает null —
     * вызывающий код не должен на него полагаться (это не generic ItemForm сущности,
     * а форма строки).
     */
    public ItemForm(Class<T> entityClass, List<FieldMetadataInfo> formFields, FieldFactory fieldFactory) {
        this(entityClass, formFields, fieldFactory, null, fieldsLayout(formFields));
    }

    private ItemForm(Class<T> entityClass,
                      List<FieldMetadataInfo> formFields,
                      FieldFactory fieldFactory,
                      EntityMetadataInfo metadata,
                      ItemFormLayout layout) {
        this.entityClass = entityClass;
        this.metadata = metadata;
        this.fieldFactory = fieldFactory;
        this.layoutFields = List.copyOf(formFields);
        buildLayout(layout);
    }

    private void buildLayout(ItemFormLayout layout) {
        readPaths = org.ipro.form.builder.layout.FormReadDependencies.readPaths(entityClass, layout);
        explicitlyPlacedFields.clear();
        externalFields.beginDescription();
        validateLayout(layout.nodes(), new java.util.HashSet<>(), new java.util.HashSet<>(), new int[1]);
        initCommon();

        this.formLayout = new FormLayout();
        formLayout.setWidthFull();
        formLayout.setResponsiveSteps(
            new FormLayout.ResponsiveStep("0", 1, FormLayout.ResponsiveStep.LabelsPosition.ASIDE)
        );

        for (LayoutNode node : layout.nodes()) {
            renderNode(node, formLayout);
        }
        registry.getAll().forEach(this::observe);
        relatedFields = new org.ipro.form.RelatedFields(this, layout);

        add(formLayout, sections.getContainer(), footer);
        setFlexGrow(1, formLayout);
        setFlexGrow(1, sections.getContainer());
        initialized = true;
    }

    /** Compatibility constructors translate their field lists into the same layout tree. */
    private static ItemFormLayout fieldsLayout(List<FieldMetadataInfo> fields) {
        return new ItemFormLayout(fields.stream().map(field -> (LayoutNode) new FieldNode(field.getName())).toList());
    }

    /** Общая инициализация для всех входов построения дерева. */
    private void initCommon() {
        addAttachListener(event -> synchronizeEmbeddedLists());
        footer = new AutoHideFooter();
        readOnlyNotice = new Span();
        sections = new ItemSectionHost<>(() -> entity);
        setSizeFull();
        setPadding(true);
        setSpacing(true);

        footer.setWidthFull();
        footer.setJustifyContentMode(FlexComponent.JustifyContentMode.END);
        footer.setPadding(false);
        footer.setSpacing(true);

        readOnlyNotice.getStyle().set("color", "var(--lumo-error-text-color)");
        readOnlyNotice.getStyle().set("font-size", "var(--lumo-font-size-s)");
        readOnlyNotice.setVisible(false);
        ComponentUtil.setData(this, CommandBar.class, commands.bar());
        add(commands.bar());
        add(readOnlyNotice);

        history = new ItemHistory<>(entityClass, () -> entity, commands,
            () -> recordHistoryOpener.get(), message -> Notification.show(message));
        history.update();
        addAttachListener(event -> history.update());
    }

    private static List<FieldMetadataInfo> filterFields(List<FieldMetadataInfo> allFields, List<String> fieldNames) {
        if (fieldNames == null || fieldNames.isEmpty()) {
            return allFields;
        }
        return allFields.stream()
            .filter(field -> fieldNames.contains(field.getName()))
            .toList();
    }

    // === Рендер произвольного layout'а (ItemFormLayout / LayoutNode) ===
    //
    // Каждый узел добавляется НЕПОСРЕДСТВЕННО в целевой FormLayout (а не возвращается как
    // отдельный Component), потому что для "заголовок слева, поле справа" в одну строку нужен
    // FormLayout.addFormItem(component, label) — а не component.setLabel(...) сам по себе:
    // FormLayout.ResponsiveStep(..., ASIDE) управляет позицией заголовка только у обёртки
    // FormItem, не у "родного" label компонента (проверено на реальной странице через
    // getBoundingClientRect — без addFormItem высота поля ~73px = заголовок сверху + поле
    // снизу, с addFormItem — одна строка).

    private void renderNode(LayoutNode node, FormLayout target) {
        switch (node) {
            case FieldNode(String fieldName, String labelOverride) -> renderField(fieldName, labelOverride, target);
            case DisplayNode(String key, String label, Function<Object, String> formatter) ->
                renderDisplayNode(key, label, formatter, target);
            case PanelNode panel -> target.add(renderPanel(panel));
            case TabSheetNode(List<TabDefinition> tabs) -> target.add(renderTabSheet(tabs));
            case CustomNode custom -> target.add(externalFields.isPreview() && !custom.previewSafe()
                ? new Span("Предпросмотр блока недоступен: не объявлена безопасная фабрика") : custom.createComponent());
            case org.ipro.form.builder.layout.ExternalNode external -> {
                Component editor = externalFields.render(external);
                String label = registry.getBinding(external.field().key()).orElseThrow().getDescriptor().label();
                Span marker = addAsFormItem(target, editor, label, true);
                if (marker != null) externalFields.requiredIndicator(external, marker::setVisible);
            }
            case RemainingFieldsNode remaining -> layoutFields.stream()
                .filter(field -> !field.isHidden())
                .filter(field -> !explicitlyPlacedFields.contains(field.getName()))
                .filter(field -> !remaining.excludedFields().contains(field.getName()))
                .sorted(java.util.Comparator.comparingInt(FieldMetadataInfo::getOrder))
                .forEach(field -> renderField(field.getName(), null, target));
            case SectionNode section -> target.add(externalFields.isPreview()
                ? new Span("Данные раздела недоступны в предпросмотре") : sections.placeSection(section.rowClass()));
            case org.ipro.form.builder.layout.EmbeddedListNode list -> target.add(
                externalFields.isPreview() ? new Span("Список недоступен в предпросмотре") : renderEmbeddedList(list, true, false));
            case org.ipro.form.builder.layout.QueryListNode list -> target.add(externalFields.isPreview()
                ? new Span("Список недоступен в предпросмотре") : renderQueryList(list, true, false));
            case ElementNode element -> renderElement(element, target);
        }
    }

    private void renderElement(ElementNode element, FormLayout target) {
        long count = target.getChildren().count();
        if (externalFields.isPreview() && (element.content() instanceof org.ipro.form.builder.layout.EmbeddedListNode
                || element.content() instanceof org.ipro.form.builder.layout.QueryListNode))
            renderNode(element.content(), target);
        else if (element.content() instanceof org.ipro.form.builder.layout.EmbeddedListNode list)
            target.add(renderEmbeddedList(list, element.visible(), element.readOnly()));
        else if (element.content() instanceof org.ipro.form.builder.layout.QueryListNode list)
            target.add(renderQueryList(list, element.visible(), element.readOnly()));
        else if (element.content() instanceof FieldNode field)
            renderField(field.fieldName(), field.labelOverride(), target, element.selectionVariant(), element.editorFactory());
        else renderNode(element.content(), target);
        Component root = target.getChildren().skip(count).findFirst().orElseThrow();
        root.setId(element.id());
        if (!element.visible()) { root.setVisible(false); hiddenLayoutElements.add(root); }
        if (element.width() != null && !(element.content() instanceof FieldNode))
            root.getElement().getStyle().set("width", element.width()).set("max-width", "100%");
        if (element.content() instanceof FieldNode field) {
            registry.getBinding(field.fieldName()).ifPresent(binding -> {
                if (!element.lookupPaths().isEmpty()) {
                    if (!(binding.getComponent() instanceof EntityField<?> reference))
                        throw new IllegalArgumentException("Lookup dependencies require EntityField: " + element.id());
                    reference.setLookupPaths(org.ipro.form.builder.layout.FormReadDependencies.fetchPaths(
                        layoutField(field.fieldName()).getLookupEntity(), element.lookupPaths()));
                }
                if (element.readOnly()) binding.setDeclaredReadOnly(true);
                if (!element.visible()) binding.getComponent().setVisible(false);
                if (element.width() != null) {
                    binding.getComponent().getElement().getStyle().set("width", element.width()).set("max-width", "100%");
                    if (binding.getComponent() instanceof EntityField<?> reference) reference.setInputWidth("100%");
                }
            });
        }
        if (element.content() instanceof org.ipro.form.builder.layout.ExternalNode external) {
            registry.getBinding(external.field().key()).ifPresent(binding -> {
                if (element.readOnly()) binding.setDeclaredReadOnly(true);
            });
        }
    }

    /** Resolve declarations before creating any components, including fields on later tabs. */
    private void validateLayout(List<LayoutNode> nodes, java.util.Set<String> ids,
                                java.util.Set<Class<?>> rowClasses, int[] remainingCount) {
        for (LayoutNode node : nodes) {
            switch (node) {
                case FieldNode field -> explicitlyPlacedFields.add(field.fieldName());
                case org.ipro.form.builder.layout.ExternalNode external -> {
                    externalFields.validate(external.field(), metadata);
                    explicitlyPlacedFields.add(external.field().key());
                }
                case RemainingFieldsNode remaining -> {
                    if (++remainingCount[0] > 1)
                        throw new IllegalArgumentException("Only one RemainingFieldsNode is allowed in " + entityClass.getSimpleName());
                    for (String name : remaining.excludedFields()) {
                        if (layoutField(name) == null)
                            throw new IllegalArgumentException("Unknown remaining-fields exclusion '" + name + "' in " + entityClass.getSimpleName());
                    }
                }
                case PanelNode panel -> {
                    validateLayoutId(panel.id(), ids);
                    validateLayout(panel.children(), ids, rowClasses, remainingCount);
                }
                case TabSheetNode sheet -> {
                    for (TabDefinition tab : sheet.tabs()) {
                        validateLayoutId(tab.id(), ids);
                        validateLayout(tab.children(), ids, rowClasses, remainingCount);
                    }
                }
                case SectionNode section -> {
                    if (!rowClasses.add(section.rowClass()))
                        throw new IllegalArgumentException("Duplicate section position: " + section.rowClass().getName());
                }
                case ElementNode element -> {
                    validateLayoutId(element.id(), ids);
                    validateLayout(List.of(element.content()), ids, rowClasses, remainingCount);
                }
                default -> { }
            }
        }
    }

    private void validateLayoutId(String id, java.util.Set<String> ids) {
        if (id != null && !ids.add(id))
            throw new IllegalArgumentException("Duplicate layout id '" + id + "' in " + entityClass.getSimpleName());
    }

    private void renderField(String fieldName, String labelOverride, FormLayout target) {
        renderField(fieldName, labelOverride, target, null);
    }

    private void renderField(String fieldName, String labelOverride, FormLayout target, String selectionVariant) {
        renderField(fieldName, labelOverride, target, selectionVariant, null);
    }

    private void renderField(String fieldName, String labelOverride, FormLayout target, String selectionVariant,
            Supplier<? extends Component> editorFactory) {
        if (fieldName.contains(".")) {
            renderDisplayField(fieldName, target);
            return;
        }
        FieldMetadataInfo field = layoutField(fieldName);
        if (field == null) {
            throw new IllegalArgumentException(
                "Поле '" + fieldName + "' не найдено в метаданных " + entityClass.getSimpleName() +
                " — проверьте, что на поле есть @FieldMetadata и имя указано верно.");
        }
        Component component = editorFactory != null ? fieldFactory.bindEditor(field,
            java.util.Objects.requireNonNull(editorFactory.get(), "Editor factory returned null: " + fieldName), registry)
            : selectionVariant == null ? fieldFactory.createField(field, registry)
            : fieldFactory.createField(field, registry, selectionVariant);
        String label = field.getLabel();
        if (labelOverride != null) {
            // label-оверрайд живёт в BindingDescriptor: подпись формы и сообщение
            // required-валидации берутся из одного места (спецификация «Часть D.5»).
            label = labelOverride;
            registry.getBinding(field.getName()).ifPresent(
                b -> registry.replace(b.withLabel(labelOverride)));
        }
        addAsFormItem(target, component, label);
    }

    private FieldMetadataInfo layoutField(String name) {
        return layoutFields.stream().filter(field -> java.util.Objects.equals(name, field.getName()))
            .findFirst().orElseGet(() -> metadata == null ? null : metadata.getFieldByName(name));
    }

    /**
     * Read-only поле для пути через точку (например, "receivingWorkshop.name") — вывод
     * реквизита связанной сущности, без редактирования. Использует тот же {@link ColumnPath},
     * что и колонки Списка/Выбора, и тот же {@link FieldRenderer} для форматирования значения.
     * Не проходит через {@link org.ipro.form.FormBindingRegistry} (нет реального
     * {@code FieldMetadataInfo}, к которому можно было бы что-то записать обратно) — обновляется
     * отдельно, из {@link #setEntity}, см. {@link #displayRefreshers}.
     */
    private void renderDisplayField(String path, FormLayout target) {
        ColumnPath columnPath = ColumnPath.resolve(entityClass, path);
        FieldRenderer renderer = FieldRenderer.forType(columnPath.getResolvedType());

        TextField display = new TextField();
        display.setReadOnly(true);
        displayRefreshers.add(entity -> display.setValue(renderer.apply(columnPath.getValue(entity))));

        target.addFormItem(display, columnPath.getLabel());
    }

    /**
     * Read-only поле-вывод из {@link DisplayNode} (спецификация «Часть D.5», PR-1.2):
     * значение — {@code formatter.apply(entity)} при каждом {@code setEntity()}
     * (см. {@link #displayRefreshers}), в registry не регистрируется.
     */
    private void renderDisplayNode(String key, String label, Function<Object, String> formatter,
                                   FormLayout target) {
        TextField display = new TextField();
        display.setReadOnly(true);
        displayRefreshers.add(entity -> display.setValue(formatter.apply(entity)));
        target.addFormItem(display, label);
    }

    /**
     * Добавляет компонент как FormItem (заголовок слева, поле справа), если компонент
     * поддерживает {@link HasLabel} — очищая его собственный label, чтобы не было дублирования
     * ({@code EntityField} тоже реализует HasLabel, специально ради этого — см. его
     * setLabel()). Остальные компоненты добавляются как есть, без FormItem. Используется и
     * плоским (generic из метаданных), и кастомным (ItemFormLayout) режимом.
     */
    private void addAsFormItem(FormLayout target, Component component, String label) {
        addAsFormItem(target, component, label, false);
    }

    private Span addAsFormItem(FormLayout target, Component component, String label, boolean external) {
        if (external || component instanceof HasLabel) {
            if (component instanceof HasLabel hasLabel) hasLabel.setLabel(null);
            if (external && !(component instanceof HasLabel)) {
                // FormItem links native Vaadin fields itself. A bare HasValue may not
                // expose the client-side validation methods used to discover that field.
                component.getElement().setAttribute("aria-label", label);
                Span labelView = new Span(label);
                Span marker = new Span(" *");
                marker.getStyle().set("color", "var(--lumo-error-text-color)");
                marker.getElement().setAttribute("aria-hidden", "true");
                marker.setVisible(false);
                labelView.add(marker);
                target.addFormItem(component, labelView);
                return marker;
            }
            if (external) {
                target.addFormItem(component, label);
                return null;
            }
            if (component instanceof EntityField<?> entityField && entityField.isRequiredIndicatorVisible()) {
                // EntityField — составной Div: FormItem ищет required у первого field-элемента
                // и не видит внутренний input. Показываем ту же метку в подписи FormItem.
                Span labelView = new Span(label == null ? "" : label);
                Span marker = new Span(" *");
                marker.getStyle().set("color", "var(--lumo-error-text-color)");
                marker.getElement().setAttribute("aria-hidden", "true");
                labelView.add(marker);
                target.addFormItem(component, labelView);
            } else {
                target.addFormItem(component, label);
            }
        } else {
            target.add(component);
        }
        return null;
    }

    /**
     * Панель — несколько полей в одну строку. Ниже 500px схлопывается в 1 колонку (мобильная
     * ширина), выше — все дочерние узлы в ряд, каждое со своим "заголовок слева, поле справа".
     */
    private Component renderPanel(PanelNode node) {
        List<LayoutNode> children = node.children();
        FormLayout panel = new FormLayout();
        panel.setWidthFull();
        panel.setResponsiveSteps(
            new FormLayout.ResponsiveStep("0", 1, FormLayout.ResponsiveStep.LabelsPosition.ASIDE),
            new FormLayout.ResponsiveStep("500px", Math.max(1, children.size()), FormLayout.ResponsiveStep.LabelsPosition.ASIDE)
        );
        for (LayoutNode child : children) {
            renderNode(child, panel);
        }
        Component result = panel;
        if (node.title() != null && !node.title().isBlank()) {
            VerticalLayout group = new VerticalLayout(new com.vaadin.flow.component.html.H4(node.title()), panel);
            group.setWidthFull();
            group.setPadding(false);
            result = group;
        }
        if (node.id() != null) result.setId(node.id());
        return result;
    }

    private Component renderTabSheet(List<TabDefinition> tabs) {
        com.vaadin.flow.component.tabs.TabSheet layoutTabSheet = new com.vaadin.flow.component.tabs.TabSheet();
        layoutTabSheet.setWidthFull();
        for (TabDefinition tab : tabs) {
            int embeddedBefore = embeddedLists.size();
            FormLayout tabContent = new FormLayout();
            if (tab.id() != null) tabContent.setId(tab.id());
            if (tab.width() != null) tabContent.setWidth(tab.width());
            tabContent.setWidthFull();
            tabContent.setResponsiveSteps(
                new FormLayout.ResponsiveStep("0", 1, FormLayout.ResponsiveStep.LabelsPosition.ASIDE)
            );
            for (LayoutNode child : tab.children()) {
                renderNode(child, tabContent);
            }
            var tabButton = layoutTabSheet.add(tab.title(), tabContent);
            tabButton.setVisible(tab.visible());
            if (!tab.visible()) tabContent.setVisible(false);
            boolean containsEmbeddedList = embeddedLists.size() > embeddedBefore;
            embeddedTabVisibility.add(() -> {
                boolean visible = tab.visible() && (!containsEmbeddedList
                    || tabContent.getChildren().anyMatch(this::visibleLayoutContent));
                tabButton.setVisible(visible);
                tabContent.setVisible(visible);
            });
        }
        Runnable refreshSelection = () -> {
            var firstVisible = java.util.stream.IntStream.range(0, layoutTabSheet.getTabCount())
                .mapToObj(layoutTabSheet::getTabAt).filter(Component::isVisible).findFirst();
            layoutTabSheet.setVisible(firstVisible.isPresent() && !hiddenLayoutElements.contains(layoutTabSheet));
            var selected = layoutTabSheet.getSelectedTab();
            if (firstVisible.isPresent() && (selected == null || !selected.isVisible()))
                layoutTabSheet.setSelectedTab(firstVisible.get());
        };
        embeddedTabVisibility.forEach(Runnable::run);
        embeddedTabVisibility.add(refreshSelection);
        refreshSelection.run();
        layoutTabSheet.addSelectedChangeListener(event -> activateEmbeddedLists());
        return layoutTabSheet;
    }

    private Component renderEmbeddedList(org.ipro.form.builder.layout.EmbeddedListNode definition,
                                         boolean visible, boolean readOnly) {
        var host = new EmbeddedListHost(definition, entityClass, this::embeddedListFactory,
            this::embeddedFilterValue, visible, readOnly);
        embeddedLists.add(host);
        host.onVisibilityChanged(() -> {
            if (!synchronizingEmbeddedLists) {
                embeddedTabVisibility.forEach(Runnable::run);
            }
        });
        return host;
    }

    private Object embeddedFilterValue(String path) {
        String[] parts = path.split("\\.", 2);
        var binding = registry.getBinding(parts[0]).orElseThrow();
        Object value = binding.getValue();
        if (value == null || parts.length == 1) return value;
        return ColumnPath.resolve(layoutField(parts[0]).getJavaType(), parts[1]).getValue(value);
    }

    private Component renderQueryList(org.ipro.form.builder.layout.QueryListNode definition, boolean visible, boolean readOnly) {
        var host = new EmbeddedListHost(definition, entityClass,
                () -> java.util.Objects.requireNonNull(embeddedQueryListFactory, "Query list factory is not installed"),
                this::embeddedFilterValue, visible, readOnly);
        embeddedLists.add(host);
        host.onVisibilityChanged(() -> {
            if (!synchronizingEmbeddedLists) embeddedTabVisibility.forEach(Runnable::run);
        });
        return host;
    }

    private void synchronizeEmbeddedLists() {
        if (embeddedLists.isEmpty() || synchronizingEmbeddedLists) return;
        synchronizingEmbeddedLists = true;
        try {
            embeddedLists.forEach(host -> { host.parentChanged(entity); host.contextChanged(); });
            embeddedTabVisibility.forEach(Runnable::run);
        } finally { synchronizingEmbeddedLists = false; }
        activateEmbeddedLists();
    }

    private boolean visibleLayoutContent(Component component) {
        if (!component.isVisible()) return false;
        if (component instanceof FormLayout) return component.getChildren().anyMatch(this::visibleLayoutContent);
        return true;
    }

    private void refreshEmbeddedContext() {
        var changed = java.util.Set.copyOf(embeddedChangedFields);
        embeddedChangedFields.clear();
        boolean affected = false;
        for (var host : embeddedLists) {
            if (changed.stream().anyMatch(host::usesSource)) { host.contextChanged(); affected = true; }
        }
        if (affected) activateEmbeddedLists();
    }

    private void activateEmbeddedLists() {
        if (synchronizingEmbeddedLists || !initialized || embeddedLists.isEmpty()) return;
        if (isAttached() && isVisible()) activateEmbeddedListsIn(formLayout);
    }

    private void activateEmbeddedListsIn(Component component) {
        if (!component.isVisible()) return;
        if (component instanceof EmbeddedListHost host) { host.activate(); return; }
        if (component instanceof com.vaadin.flow.component.tabs.TabSheet sheet) {
            if (sheet.getSelectedTab() != null) activateEmbeddedListsIn(sheet.getComponent(sheet.getSelectedTab()));
            return;
        }
        component.getChildren().forEach(this::activateEmbeddedListsIn);
    }

    // === Табличные части ===

    /**
     * Ограничивает состав табличных частей, которые подключит {@code TableSectionFactory}
     * при {@code attachTableSections(form, entityClass)}: прикрепляются только секции с
     * row-классом из переданного списка.
     *
     * <p>Для варианта «только материалы» (PR-1.5) скрытая секция не attach-ится вообще —
     * она не участвует ни в validateTableSections(), ни в commitTableSections(),
     * вкладка для неё не создаётся.</p>
     *
     * <p>По умолчанию (null) прикрепляются все секции из {@code @TableSections}, как раньше.</p>
     *
     * @param rowClasses row-классы секций к подключению; null = все секции
     */
    public void setSectionFilter(Collection<Class<?>> rowClasses) {
        sections.setSectionFilter(rowClasses);
    }

    public List<Class<?>> getSectionFilter() {
        return sections.getSectionFilter();
    }

    /**
     * Секции, которые должны открыться в режиме «только просмотр» (PR-1.5, решение №7,
     * драйвер «по роли»): применяется TableSectionFactory при attach — кнопки
     * Добавить/Изменить/Удалить секции не появляются, шапка и остальные секции
     * остаются редактируемыми.
     *
     * @param rowClasses row-классы секций в read-only; null/пусто = нет read-only секций
     */
    public void setReadOnlySections(Collection<Class<?>> rowClasses) {
        sections.setReadOnlySections(rowClasses);
    }

    public boolean isSectionReadOnly(Class<?> rowClass) {
        return sections.isSectionReadOnly(rowClass);
    }

    /**
     * Подключает табличную часть к форме. Вызывается TableSectionFactory сразу после
     * конструктора, один раз на каждую секцию сущности, в порядке TableSectionMetadataInfo.getOrder() —
     * вручную вызывать не нужно.
     *
     * Режим отображения зависит от количества уже подключённых секций:
     *   - 1 секция — как раньше: заголовок (H4) + грид прямо под полями шапки, без закладок.
     *   - 2+ секции — переключение на TabSheet: при добавлении второй секции первая
     *     (уже показанная без закладок) переносится в первую вкладку, и дальше каждая
     *     новая секция — новая вкладка.
     */
    public void addTableSection(String title, ItemTable<?, T> table) {
        sections.addTableSection(title, table);
    }

    /** Reject section placeholders that do not belong to this entity before attaching tables. */
    public void validateSectionLayout(Collection<Class<?>> declaredRowClasses) {
        sections.validateLayout(declaredRowClasses);
    }

    public List<ItemTable<?, T>> getTableSections() {
        return sections.getTableSections();
    }

    /**
     * Проверить фактическое подключение секции к этой форме.
     * Состав определяется созданными ItemTable, а не только sectionFilter.
     */
    public boolean hasAttachedSection(Class<?> rowClass) {
        return sections.hasAttachedSection(rowClass);
    }

    /**
     * Классы фактически подключённых секций в порядке их отображения.
     */
    public java.util.Set<Class<?>> attachedSectionClasses() {
        return sections.attachedSectionClasses();
    }

    /**
     * Получить безопасный снимок секции. Отсутствующая в варианте форма секция
     * возвращается как {@link org.ipro.form.SectionPayload#absent()}, а не как
     * пустая команда очистки.
     */
    public <R extends IdentifiableEntity<Long>> org.ipro.form.SectionPayload<R> sectionPayload(
            Class<R> rowClass) {
        return sections.sectionPayload(rowClass);
    }

    /**
     * Типизированный доступ к табличной части по классу строки.
     *
     * Поиск по точному {@link ItemTable#getRowClass()}. Если табличная часть не найдена —
     * {@link IllegalArgumentException}; если нашлось несколько с одним классом строки —
     * {@link IllegalStateException} (ошибка конфигурации).
     *
     * @param rowClass класс строки (например, ReceivingDocumentItem.class)
     */
    public <R extends IdentifiableEntity<Long>> ItemTable<R, T> tableSection(Class<R> rowClass) {
        return sections.tableSection(rowClass);
    }

    /**
     * Предварительная UI-кросс-валидация табличных частей (см.
     * TableSectionService.validateRows()). Metadata-driven aggregate save повторяет
     * authoritative validation внутри транзакции; этот метод оставлен для раннего
     * отображения ошибок и transition compatibility.
     */
    public List<String> validateTableSections() {
        return sections.validateTableSections(entity);
    }

    /**
     * Переходная синхронизация строк с БД для уже сохранённого родителя.
     * Metadata-driven aggregate save вместо этого возвращает persisted rows и применяет
     * их без отдельного второго persistence шага.
     */
    public void commitTableSections(T savedEntity) {
        sections.commitTableSections(savedEntity);
    }

    // === Entity lifecycle ===

    /**
     * Установить сущность для редактирования. Поля заполняются значениями.
     * Если entity == null — поля очищаются (для режима "новая запись").
     * Также сбрасывает базовую точку отсчёта для isDirty() (см. FormBindingRegistry.isDirty())
     * и перезагружает строки табличных частей для этого родителя.
     */
    public void setEntity(T entity) {
        externalFields.checkCanOpen();
        loadingValues++;
        boolean success = false;
        try {
        requireSameOpeningOwner(entity);
        this.entity = entity;
        if (externalFields.isActive() && this.entity == null) this.entity = newInstance();
        externalFields.beginOpening(this.entity);
        entityStateListeners.forEach(listener -> listener.accept(entity));
        T populatingEntity = this.entity != null ? this.entity : newInstance();
        registry.readAllFromEntity(populatingEntity);
        refreshOwnerLock();
        for (Consumer<T> refresher : displayRefreshers) {
            refresher.accept(populatingEntity);
        }
        sections.setParent(this.entity);
        history.update();

        success = true;

        } catch (RuntimeException | Error failure) {
            externalFields.failedApplication(failure); throw failure;
        } finally { loadingValues--; if (success) loaded(); else externalFields.failedApplication(); }
    }

    /**
     * Получить текущую сущность. Если entity не был установлен,
     * создаётся новый экземпляр через entityFactory или рефлексию.
     * Применяет все биндинги (значения из UI → поля сущности).
     */
    /**
     * Creates and installs the entity for create mode.
     *
     * <p>The entity is retained by the form and supplied to every table
     * section as its unsaved parent. Rows can therefore be created and
     * validated before the first header save.</p>
     *
     * @return the newly created or already initialized form entity
     */
    public T initializeNewEntity() {
        return initializeNewEntity(null);
    }

    /**
     * Creates and installs the entity for create mode, presetting fields from
     * {@code initialValues} (имя поля → значение) — например, журнал, выбранный в
     * контекст-фильтрах списка, из которого открыто создание.
     *
     * <p>Значения ставятся ДО чтения в UI: форма открывается с заполненным полем,
     * снимок чистый (предустановка — не пользовательский ввод, диалога о несохранённом
     * при закрытии не будет). Только прямые поля с биндингом; путь через точку и
     * неизвестное поле — {@code IllegalArgumentException} сразу, а не тихая потеря.</p>
     */
    public T initializeNewEntity(Map<String, Object> initialValues) {
        externalFields.checkCanOpen();
        loadingValues++;
        boolean success = false;
        try {
        var owner = catalogOwner();
        Object requestedOwner = org.ipro.form.CatalogOwnerForms.openingOwner(entityClass, initialValues);
        if (openingCatalogOwner != null && owner != null && initialValues != null
                && initialValues.containsKey(owner.property()) && requestedOwner == null)
            throw new IllegalArgumentException("The opening catalog owner cannot be cleared");
        if (requestedOwner instanceof IdentifiableEntity<?> requested) {
            if (openingCatalogOwner instanceof IdentifiableEntity<?> opening && !opening.getId().equals(requested.getId()))
                throw new IllegalArgumentException("The opening catalog owner cannot be replaced");
            if (owner != null && entity != null && entity.getId() != null) {
                Object previous = metadata.getFieldByName(owner.property()).getValue(entity);
                if (!(previous instanceof IdentifiableEntity<?> persisted) || !persisted.getId().equals(requested.getId()))
                    throw new IllegalArgumentException("A persisted catalog owner cannot be replaced");
            }
        }
        if (entity == null) {
            entity = newInstance();
        }
        applyInitialValues(entity, initialValues);
        if (owner != null && initialValues != null && initialValues.containsKey(owner.property())) {
            openingCatalogOwner = requestedOwner;
        }
        requireSameOpeningOwner(entity);
        externalFields.beginOpening(entity);
        registry.readAllFromEntity(entity);
        refreshOwnerLock();
        for (Consumer<T> refresher : displayRefreshers) {
            refresher.accept(entity);
        }
        sections.setParent(entity);
        history.update();
        success = true; return entity;

        } catch (RuntimeException | Error failure) {
            externalFields.failedApplication(failure); throw failure;
        } finally { loadingValues--; if (success) loaded(); else externalFields.failedApplication(); }
    }

    private void applyInitialValues(T entity, Map<String, Object> initialValues) {
        if (initialValues == null || initialValues.isEmpty()) return;
        for (var entry : initialValues.entrySet()) {
            String name = entry.getKey();
            if (name == null || name.isBlank() || name.contains(".")) {
                throw new IllegalArgumentException(
                    "initialValues: only direct field names supported, got '" + name + "'");
            }
            FormBinding binding = registry.getBinding(name).orElseThrow(() ->
                new IllegalArgumentException("initialValues: no field '" + name + "' on " +
                    entityClass.getName() + " — check the field name"));
            FieldMetadataInfo info = binding.getFieldInfo();
            if (info == null) {
                throw new IllegalArgumentException("initialValues: field '" + name +
                    "' is not metadata-bound and cannot be preset");
            }
            info.setValue(entity, entry.getValue());
        }
    }

    /**
     * Post-save: устанавливает уже сохранённую сущность (с проставленными id) обратно
     * в форму — поля заполняются, display-поля пересчитываются, но табличные части НЕ
     * перечитываются через setParent (это стёрло бы состояние строк).
     *
     * НЕ вызывать через {@link #setEntity(Object)} после сохранения: setEntity →
     * {@code table.setParent(saved)} → повторный запрос строк из БД (ItemTable).
     * Строки для уже сохранённой шапки восстанавливаются отдельно — через
     * {@code tableSection(...).applyPersistedRows(...)} (см. harvest/re-apply adapter).
     */
    public void applyPersistedEntity(T saved) {
        loadingValues++;
        savedStateDepth++;
        boolean success = false;
        try {
        requireSameOpeningOwner(saved);
        externalFields.saved(saved);
        this.entity = saved;
        entityStateListeners.forEach(listener -> listener.accept(saved));
        registry.readAllFromEntity(saved);
        refreshOwnerLock();
        for (Consumer<T> refresher : displayRefreshers) {
            refresher.accept(saved);
        }
        // таблицы: parent через setParent НЕ выставляем — строки придут через applyPersistedRows
        history.update();

        success = true;

        } finally {
            savedStateDepth--; loadingValues--;
            if (success) loaded(); else externalFields.failedApplication();
        }
    }
    public T getEntity() {
        if (entity == null) {
            entity = newInstance();
        }
        registry.applyAllToEntity(entity);
        return entity;
    }

    /**
     * Текущая сущность без применения биндингов (peek).
     */
    public T peekEntity() {
        return entity;
    }

    /**
     * Обновить точку отсчёта для isDirty() до текущего состояния UI. Вызывать после успешного
     * сохранения (когда форма остаётся открытой — например, вкладка Workspace, а не диалог).
     */
    public void commitSnapshot() {
        registry.markClean();
    }

    /**
     * Установить фабрику для создания новых экземпляров.
     * Если не задана — используется рефлексия (getDeclaredConstructor).
     */
    public void setEntityFactory(Supplier<T> factory) {
        this.entityFactory = factory;
    }

    @SuppressWarnings("unchecked")
    private T newInstance() {
        if (entityFactory != null) {
            return entityFactory.get();
        }
        try {
            return (T) entityClass.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new IllegalStateException(
                "Cannot create instance of " + entityClass.getName() +
                ". Provide entityFactory via setEntityFactory().", e);
        }
    }

    // === Dirtyable / Savable ===

    /**
     * Раньше сравнивался deep clone сущности (через сериализацию) с текущим состоянием — но это
     * молча не работало ни для одной сущности проекта, потому что {@code IdentifiableEntity} не
     * наследует {@code Serializable}: клонирование падало, снимок оказывался тем же объектом, и
     * сравнение всегда было "не изменилось". Теперь isDirty() сравнивает текущие значения
     * UI-компонентов с тем, что было загружено — через {@link FormBindingRegistry#isDirty()} —
     * не зависит от сериализуемости/equals() сущности.
     */
    @Override
    public boolean isDirty() {
        if (isRecoveryRequired()) return true;
        if (sections.isDirty()) return true;
        return registry.isDirty();
    }

    @Override
    public String getCloseConfirmMessage() {
        if (uncertain != null) return "Исход записи неизвестен. Повторная запись заблокирована. "
            + "Проверьте данные отдельно. Закрытие формы не откатывает возможную запись; текущий ввод будет потерян.";
        if (recovery != null) return "Данные уже записаны, но обновление формы не завершено. "
            + "Перечитайте карточку. При уходе текущий ввод, включая изменения после ошибки, будет потерян.";
        return "Есть несохранённые изменения. Закрыть без сохранения?";
    }

    /**
     * Сохранить форму через {@link FormSaveHandler} (спецификация «Часть C.1»).
     *
     * <p>Сначала валидирует поля и табличные части; при ошибках возвращает
     * {@link FormSaveResult.Failure} без обращения к обработчику. Исключения
     * до подтверждения результата превращаются в {@code Failure}/{@code Conflict},
     * сбой подтверждения транзакции — в {@code Uncertain}. Подтверждённая запись
     * с ошибкой применения возвращает {@code CommittedUiFailure}.
     * Закрытием владеет host, читающий {@link FormSaveResult#success()}.</p>
     *
     * @return результат сохранения (успех/сообщения об ошибках)
     */
    public FormSaveResult<T> save() {
        saveSequence++;
        if (uncertain != null) return lastSaveResult = uncertain;
        if (recovery != null) return lastSaveResult = recovery;
        if (!readOnlyMode && lastSaveResult instanceof FormSaveResult.Success<T> && !isDirty()) return lastSaveResult;
        lastSaveResult = saveAttempt();
        if (lastSaveResult instanceof FormSaveResult.CommittedUiFailure<T> failure) {
            recovery = failure;
            recoveryId = failure.saved().getId();
        }
        if (lastSaveResult instanceof FormSaveResult.Uncertain<T> unknown) uncertain = unknown;
        return lastSaveResult;
    }

    /** Apply exactly once, only after the transaction-owning service proxy returned. */
    public final FormSaveResult<T> completeCommittedSave(T saved, Runnable apply) {
        java.util.Objects.requireNonNull(saved);
        java.util.Objects.requireNonNull(saved.getId(), "Committed entity requires an id");
        applicationPhase = FormSaveResult.Phase.APPLY;
        try {
            apply.run();
            recovery = null;
            recoveryId = null;
            return new FormSaveResult.Success<>(saved);
        } catch (RuntimeException failure) {
            recovery = new FormSaveResult.CommittedUiFailure<>(saved, applicationPhase, failure);
            recoveryId = saved.getId();
            return recovery;
        }
    }

    public final boolean isRecoveryRequired() { return recovery != null || uncertain != null; }
    public final Long recoveryRecordId() { return recoveryId; }

    /** Caller supplies a fresh, access-checked canonical header; reloads attached rows, never writes/repeats prepare. */
    public final FormSaveResult<T> recoverPersistedState(T canonical) {
        if (recovery == null) throw new IllegalStateException("No committed UI failure to recover");
        if (canonical == null || !recoveryId.equals(canonical.getId()))
            throw new IllegalArgumentException("Recovery requires the committed record");
        return lastSaveResult = completeCommittedSave(canonical, () -> applySavedState(() -> {
            applyPersistedEntity(canonical);
            sections.setParent(canonical);
            commitSnapshot();
        }));
    }

    private FormSaveResult<T> saveAttempt() {
        if (readOnlyMode) {
            // Карточка открыта только для просмотра: сохранение — не отказ прав (серверный запрет
            // остаётся последней линией), а отсутствующее действие. Программный клик по кнопке
            // отсекает addSaveButton, но закрытие вкладки («Сохранить и закрыть») идёт другим
            // путём — и не должно доходить до обработчика вовсе.
            return new FormSaveResult.Failure<>(List.of(readOnlySaveMessage()), null);
        }
        if (saveHandler == null) {
            return new FormSaveResult.Failure<>(
                List.of("Не настроен обработчик сохранения (setSaveHandler)"), null);
        }
        List<String> errors = new ArrayList<>();
        errors.addAll(validate());
        errors.addAll(validateTableSections());
        if (!errors.isEmpty()) {
            return new FormSaveResult.Failure<>(errors, null);
        }
        try {
            FormSaveHandler.requireCommitBoundary();
            var owner = catalogOwner();
            if (owner != null && openingCatalogOwner instanceof IdentifiableEntity<?> target) {
                return org.ipro.data.CatalogOwnerContext.call(owner.targetTypeId(), (Long)target.getId(), () -> saveHandler.save(this));
            }
            return saveHandler.save(this);
        } catch (ObjectOptimisticLockingFailureException | jakarta.persistence.OptimisticLockException ex) {
            // Конфликт @Version: данные формы верны, но устарели — отдельный исход,
            // не Failure (хост оставляет форму открытой и предлагает перечитать).
            return new FormSaveResult.Conflict<>(
                List.of("Запись изменена другим пользователем. Перечитайте данные "
                    + "и повторите сохранение."), ex);
        } catch (org.springframework.transaction.TransactionSystemException
                | org.springframework.transaction.HeuristicCompletionException ex) {
            // A commit/rollback infrastructure failure cannot be advertised as a rollback.
            return new FormSaveResult.Uncertain<>(ex);
        } catch (RuntimeException ex) {
            return new FormSaveResult.Failure<>(
                List.of(saveFailureMessage(ex)), ex);
        }
    }

    private static String saveFailureMessage(RuntimeException error) {
        if (org.ipro.form.coordinator.AccessDenialPresentation.find(error) != null) {
            // Hosts use Failure.cause for richer diagnostics. Other consumers get safe text.
            return "Недостаточно прав для сохранения. Обратитесь к администратору.";
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            // 23505 — unique violation в PostgreSQL/H2. Другие integrity errors,
            // например NOT NULL (23502), не должны называться дублированием ключа.
            if (cause instanceof org.springframework.dao.DuplicateKeyException
                    || cause instanceof java.sql.SQLException sql && "23505".equals(sql.getSQLState())) {
                return "Запись с такими ключевыми значениями уже существует. "
                    + "Измените ключ или откройте существующую запись.";
            }
        }
        return "Ошибка сохранения: " + error.getMessage();
    }

    @Override
    public boolean doSave() {
        OperationScope scope = null;
        try {
            // ui-намерение пользователя; авторитетное бизнес-событие save:<aggregate>
            // эмитит ровно один раз aggregate save service (metadata-driven либо custom).
            scope = TelemetryBridge.beginOperation("ui:save-intent:" + entityClass.getSimpleName());
            if (onSave != null) {
                long before = saveSequence;
                onSave.run();
                return saveSequence != before && lastSaveResult != null && lastSaveResult.success()
                    && !isRecoveryRequired();
            }
            return save().success();
        } catch (RuntimeException ex) {
            if (scope != null) {
                scope.fail(ex);
            }
            throw ex;
        } finally {
            if (scope != null) {
                scope.close();
            }
        }
    }

    // === Валидация ===

    public boolean isValid() {
        return registry.isValid();
    }

    public List<String> validate() {
        return registry.validate();
    }

    // === Read-only режим ===

    /**
     * Переключает форму в режим только для чтения (read-only).
     *
     * В режиме read-only:
     *   - Все поля становятся неизменяемыми
     *   - Кнопки «Сохранить», созданные {@link #addSaveButton()}, не отображаются
     *   - Кнопка «Отмена» остаётся видимой для закрытия формы
     *
     * <p>Порядок вызовов не важен: {@code setReadOnly(true)} до или после
     * {@link #withDefaultButtons()} даёт один и тот же результат — видимой
     * «Сохранить» в форме нет (E1.0a).</p>
     *
     * <p>Причина режима при этом нейтральная ({@link ReadOnlyReason#typeReadOnly()}): этот
     * вызов означает «так попросил код», а не «права отказали». Когда причину знает host
     * (права, тип без {@code UPDATE}, явный просмотр), он называет её через
     * {@link #setReadOnly(ReadOnlyReason)}.</p>
     *
     * Пример использования:
     * <pre>
     * ItemForm&lt;Nomenclature&gt; form = new ItemForm&lt;&gt;(meta, fieldFactory);
     * form.setEntity(entity);
     * form.setReadOnly(true);  // только просмотр
     * form.withDefaultButtons();
     * </pre>
     *
     * @param readOnly true = только просмотр, false = редактирование
     */
    public void setReadOnly(boolean readOnly) {
        setReadOnly(readOnly ? ReadOnlyReason.typeReadOnly() : null);
    }

    /**
     * Режим просмотра с названной причиной (E1.5).
     *
     * <p>Причина — не подпись, а часть состояния формы: по ней host и тесты отличают отказ в
     * правах от типа, который не умеет менять запись, и бейдж показывается только для отказа в
     * правах ({@link ReadOnlyReason#showsNotice()}). Сообщение о правах там, где права никто не
     * отказывал, — ложь в интерфейсе, а не осторожность.</p>
     *
     * @param reason причина режима просмотра; {@code null} — режим редактирования
     */
    public void setReadOnly(ReadOnlyReason reason) {
        boolean wasReadOnly = readOnlyMode;
        readOnlyMode = reason != null || externalFields.isPreview();
        this.readOnlyReason = reason;
        registry.setReadOnly(readOnlyMode);
        refreshOwnerLock();
        saveButtons.forEach(button -> button.setVisible(!readOnlyMode));
        if (saveAndCloseCommand != null) {
            saveAndCloseCommand.setVisible(!readOnlyMode);
            updateSaveShortcut();
        }
        updateWriteCommand();
        sections.setReadOnly(readOnlyMode);
        setReadOnlyNotice(reason == null ? "" : reason.noticeText());
        if (wasReadOnly != readOnlyMode) externalFields.refreshAccess();
    }

    /**
     * Проверить, находится ли форма в режиме read-only.
     *
     * <p>Учитывает и запрошенный режим, и состояние самого реестра биндингов: форма без полей
     * сообщала {@code false} даже после {@code setReadOnly(true)} (E1.0a), из-за чего host,
     * спрашивающий «карточка только для чтения?», получал противоположный ответ.</p>
     */
    public boolean isReadOnly() {
        return readOnlyMode || registry.isReadOnly();
    }

    /**
     * @return причина текущего режима просмотра либо {@code null}, если форма редактируется.
     */
    public ReadOnlyReason readOnlyReason() {
        return readOnlyReason;
    }

    /**
     * Бейдж "Только просмотр" (Фаза 4): текст вверху формы. Показывается только для причины
     * {@link ReadOnlyReason.Kind#ACCESS_DENIED} — остальные виды режима просмотра нейтральны, и
     * объяснять их правами значило бы сообщать пользователю то, чего не было.
     */
    private void setReadOnlyNotice(String text) {
        readOnlyNotice.setText(text == null ? "" : text);
        readOnlyNotice.setVisible(text != null && !text.isEmpty());
    }

    // === Доступ к внутренностям ===

    public FormBindingRegistry getBindingRegistry() {
        return registry;
    }

    /**
     * Метаданные сущности. Возвращает null для форм строк табличных частей
     * (созданных через конструктор ItemForm(Class, List, FieldFactory)) — такие формы
     * не привязаны к @EntityMetadata, только к @TableSectionMetadata.
     */
    public EntityMetadataInfo getMetadata() {
        return metadata;
    }

    public Class<T> getEntityClass() {
        return entityClass;
    }

    /**
     * Получить Vaadin-компонент поля по имени.
     *
     * @param fieldName имя поля
     * @return Component поля
     * @throws IllegalStateException если поле не найдено
     */
    public Component getField(String fieldName) {
        return registry.getBinding(fieldName)
            .orElseThrow(() -> new IllegalStateException(
                "Field '" + fieldName + "' not found in " + entityClass.getSimpleName()))
            .getComponent();
    }

    /**
     * То же самое, что {@link #getField(String)}, но возвращает типизированный
     * {@link EntityField} — компонент, который FieldFactory создаёт для полей
     * ENTITY_REFERENCE (с @Lookup). EntityField — кастомный компонент (Div) со своим
     * value-API и стандартным Vaadin HasValue. Старые value-слушатели остаются пользовательскими.
     * Бросает IllegalStateException сразу с понятным сообщением, если поле не EntityField.
     * E — тип значения поля, должен реализовывать {@code HasDisplayName} (граница
     * {@link EntityField}).
     */
    @SuppressWarnings("unchecked")
    public <E extends HasDisplayName> EntityField<E> entityField(String fieldName) {
        Component component = getField(fieldName);
        if (!(component instanceof EntityField)) {
            throw new IllegalStateException(
                "Field '" + fieldName + "' (" + component.getClass().getSimpleName() +
                ") is not an EntityField");
        }
        return (EntityField<E>) component;
    }

    /**
     * То же самое, что {@link #getField(String)}, но с явным типом значения поля — чтобы в
     * вызывающем коде (кастомизации форм) не нужен был сырой каст
     * {@code (HasValue<?, ?>) form.getField(name)} на каждый cross-field listener.
     * Подходит для "простых" полей (текст/число/дата/enum — настоящие HasValue). Для полей
     * ENTITY_REFERENCE также поддерживаются; {@link #entityField(String)} даёт дополнительные
     * настройки поиска и диалога EntityField.
     * Бросает IllegalStateException сразу с понятным сообщением, если поле не HasValue —
     * лучше явная ошибка при разработке, чем непонятный ClassCastException где-то внутри.
     */
    @SuppressWarnings("unchecked")
    public <V> com.vaadin.flow.component.HasValue<?, V> getEntityField(String fieldName, Class<V> valueType) {
        Component component = getField(fieldName);
        if (!(component instanceof com.vaadin.flow.component.HasValue)) {
            throw new IllegalStateException(
                "Field '" + fieldName + "' (" + component.getClass().getSimpleName() +
                ") is not a HasValue component");
        }
        return (com.vaadin.flow.component.HasValue<?, V>) component;
    }

    /** Main field area, available immediately after every constructor, including custom trees. */
    public FormLayout getFormLayout() {
        return formLayout;
    }

    public HorizontalLayout getFooter() {
        return footer;
    }

    // === Кнопки в footer ===

    /**
     * Установить обработчик сохранения (новый путь, «Часть C.1»).
     *
     * <p>Точка входа — {@link #save()}: валидация + вызов обработчика,
     * результат приходит как {@link FormSaveResult}. Владелец закрытия —
     * только host (Dialog/Workspace).</p>
     */
    public void setSaveHandler(FormSaveHandler<T> saveHandler) {
        this.saveHandler = saveHandler;
    }

    /**
     * Подключить внешнее поле к binding/lifecycle без метаданных (спецификация «Часть D.4», PR-1.1).
     *
     * <p>Регистрирует {@link FormBinding#forExternal(BindingDescriptor, Component, Function, BiConsumer, Supplier, Consumer, Predicate, Consumer)}:
     * поле участвует в сохранении (applyAllToEntity), загрузке (readAllFromEntity), dirty,
     * required-валидации и read-only — как обычное metadata-поле. Для editable-компонентов
     * используйте этот метод, НЕ {@code CustomNode}.</p>
     *
     * @return этот экземпляр формы (fluent)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <V> ItemForm<T> bindExternal(BindingDescriptor descriptor, Component component,
                                        Function<T, V> read, BiConsumer<T, V> write,
                                        Supplier<V> readComponent, Consumer<V> writeComponent,
                                        Predicate<V> isEmpty, Consumer<Boolean> setReadOnly) {
        registry.add(FormBinding.forExternal(descriptor, component,
            e -> read.apply((T) e),
            (e, v) -> write.accept((T) e, (V) v),
            (Supplier<Object>) () -> readComponent.get(),
            v -> writeComponent.accept((V) v),
            v -> isEmpty.test((V) v),
            setReadOnly));
        return this;
    }

    /**
     * @deprecated Переходная совместимость (PR-0.6). Новый путь — {@link #setSaveHandler(FormSaveHandler)}
     * и {@link #save()}: исход сохранения инкапсулирован в {@link FormSaveResult},
     * host-владелец сам решает закрытие. Планируется удаление после миграции
     * оставшихся call sites (ItemTable.openRowDialog).
     */
    @Deprecated
    public void setOnSave(Runnable onSave) {
        this.onSave = onSave;
    }

    public void setOnCancel(Runnable onCancel) {
        this.onCancel = onCancel;
        if (closeCommand != null) closeCommand.setVisible(onCancel != null);
    }

    /** Команда закрытия карточки. Хозяин подключает её отдельно от команд сохранения. */
    public ItemForm<T> withCloseCommand() {
        if (closeCommand == null) {
            closeCommand = commands.add(itemCommandId("close"), "Закрыть", VaadinIcon.CLOSE_SMALL,
                () -> { if (this.onCancel != null) this.onCancel.run(); }, 30).iconOnly();
        }
        closeCommand.setVisible(onCancel != null);
        return this;
    }

    /** Сохранение без закрытия. Исход, уведомления и обновление заголовка обрабатывает хозяин. */
    public void setOnWrite(Runnable onWrite) {
        this.onWrite = onWrite;
        updateWriteCommand();
    }

    private void updateWriteCommand() {
        if (writeCommand != null) writeCommand.setVisible(!readOnlyMode && onWrite != null);
    }

    public Runnable getOnSave() {
        return onSave;
    }

    public Runnable getOnCancel() {
        return onCancel;
    }

    /**
     * Добавить кнопку "Сохранить" в footer.
     *
     * <p>Кнопка подчиняется режиму формы: если read-only включён до добавления, кнопка
     * создаётся невидимой, а её обработчик не запускается даже при программном клике
     * (E1.0a).</p>
     */
    public Button addSaveButton() {
        Button btn = new Button("Сохранить", VaadinIcon.CHECK.create(), e -> {
            if (readOnlyMode) {
                return;
            }
            if (onSave != null) {
                if (e.isFromClient()) org.ipro.vaadin.telemetry.VaadinPresence.observedAction(this);
                onSave.run();
            }
        });
        btn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        btn.setVisible(!readOnlyMode);
        saveButtons.add(btn);
        footer.add(btn);
        return btn;
    }

    /**
     * Добавить кнопку "Отмена" в footer.
     */
    public Button addCancelButton() {
        Button btn = new Button("Отмена", e -> {
            if (onCancel != null) onCancel.run();
        });
        footer.add(btn);
        return btn;
    }

    /** Сообщение отказа сохранить в режиме просмотра — с названной причиной режима, если она есть. */
    private String readOnlySaveMessage() {
        String cause = readOnlyReason == null ? "" : readOnlyReason.message();
        return cause.isEmpty()
            ? "Форма открыта только для просмотра"
            : "Форма открыта только для просмотра: " + cause;
    }

    /**
     * Стандартные команды карточки на командной панели сверху (Д-ДФ10): «Записать и закрыть»
     * (primary, Ctrl+Enter; в режиме просмотра скрыта — порядок вызовов {@code setReadOnly} и
     * этого метода не важен), «Записать» без закрытия при наличии обработчика.
     * «Закрыть» подключается независимо через {@link #withCloseCommand()}.
     * Служебные команды («История», «Скопировать ссылку», «Разработка») регистрируют сама форма
     * и её хосты в «Ещё».
     */
    public ItemForm<T> withDefaultCommands() {
        if (saveAndCloseCommand == null) {
            saveAndCloseCommand = commands.addPrimary(CrudAction.SAVE.id(), "Записать и закрыть",
                VaadinIcon.CHECK, this::runSaveAndClose, 0);
            saveAndCloseCommand.setVisible(!readOnlyMode);
            updateSaveShortcut();
        }
        if (writeCommand == null) {
            writeCommand = commands.add(itemCommandId("write"), "Записать", VaadinIcon.DISC,
                () -> { if (!readOnlyMode && onWrite != null) onWrite.run(); }, 10);
        }
        updateWriteCommand();
        return this;
    }

    /** Команда панели карточки; ключ — часть {@link ActionId} вида {@code item.<key>}. */
    public FormCommand addCommand(String key, String title, VaadinIcon icon, Runnable handler) {
        if ("reports".equals(key)) {
            return commands.add(itemCommandId(key), title, icon, handler, 20);
        }
        return commands.add(itemCommandId(key), title, icon, handler);
    }

    /** Команда только для «Ещё»; кнопки на панели у неё нет. */
    public FormCommand addMenuCommand(String key, String title, Runnable handler) {
        return commands.addMenu(itemCommandId(key), title, handler);
    }

    private static ActionId itemCommandId(String key) {
        java.util.Objects.requireNonNull(key, "key");
        return ActionId.of("item." + key);
    }

    /** «Записать и закрыть»: исход и закрытие решает хост через {@link #setOnSave(Runnable)}. */
    private void runSaveAndClose() {
        if (readOnlyMode) {
            return;
        }
        if (onSave != null) {
            onSave.run();
        }
    }

    /** Ctrl+Enter = «Записать и закрыть», если команда подключена и доступна. */
    void ctrlEnter() {
        if (saveAndCloseCommand != null) {
            runSaveAndClose();
        }
    }

    private void updateSaveShortcut() {
        if (!readOnlyMode && saveShortcut == null) {
            saveShortcut = FormKeyboard.confirm(this, true, this::ctrlEnter);
        } else if (readOnlyMode && saveShortcut != null) {
            saveShortcut.remove();
            saveShortcut = null;
        }
    }

    /**
     * @deprecated Кнопки подвала заменены командной панелью (Д-ДФ10): метод делегирует
     * {@link #withDefaultCommands()}; «Отмены» больше нет — закрывают ✕ и Esc.
     */
    @Deprecated
    public ItemForm<T> withDefaultButtons() {
        return withDefaultCommands();
    }

    /** Подвал формы для своих компонентов кастомайзеров: пока пуст — скрыт. Платформа туда ничего не кладёт. */
    private static final class AutoHideFooter extends HorizontalLayout {
        AutoHideFooter() {
            setVisible(false);
        }

        private void sync() {
            setVisible(getComponentCount() > 0);
        }

        @Override
        public void add(Component... components) {
            super.add(components);
            sync();
        }

        @Override
        public void add(Collection<Component> components) {
            super.add(components);
            sync();
        }

        @Override
        public void addComponentAsFirst(Component component) {
            super.addComponentAsFirst(component);
            sync();
        }

        @Override
        public void addComponentAtIndex(int index, Component component) {
            super.addComponentAtIndex(index, component);
            sync();
        }

        @Override
        public void remove(Component... components) {
            super.remove(components);
            sync();
        }

        @Override
        public void remove(Collection<Component> components) {
            super.remove(components);
            sync();
        }

        @Override
        public void removeAll() {
            super.removeAll();
            sync();
        }
    }

    // === Notification helpers ===

    private void showError(String message) {
        Notification.show(message, 5000, Notification.Position.MIDDLE)
            .addThemeVariants(NotificationVariant.LUMO_ERROR);
    }

    private void showSuccess(String message) {
        Notification.show(message, 2000, Notification.Position.BOTTOM_START)
            .addThemeVariants(NotificationVariant.LUMO_SUCCESS);
    }
}
