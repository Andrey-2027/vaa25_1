package org.ipro.form.registry;

import com.vaadin.flow.component.Component;
import org.ipro.form.FieldFactory;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.form.TableSectionFactory;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.builtin.ListForm;
import org.ipro.form.SelectionForm;
import org.ipro.form.action.ActionId;
import org.ipro.form.builder.ListCommandLayout;
import org.ipro.form.coordinator.FormNavigator;
import org.ipro.metadata.EntityMetadataInfo;
import org.ipro.metadata.FieldMetadataInfo;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.RowMetadataInfo;
import org.ipro.crud.BaseService;
import org.ipro.crud.ServiceLocator;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.filtergrid.grouping.GroupValuesService;
import org.ipro.data.grouping.GroupingValuesProviderFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Резолвер форм — стратегия поиска и создания форм.
 *
 * Иерархия поиска (Form Resolution Strategy, PR-1.4 «strict variants»):
 *   1. variant = null → default кастомная форма, если зарегистрирована, иначе generic;
 *   2. variant != null и зарегистрирован → кастомная форма по варианту;
 *   3. variant != null и НЕ зарегистрирован → IllegalStateException — fallback на
 *      default/generic запрещён, неизвестный key — ошибка конфигурации
 *      (а не тихая подмена формы на менее подходящую).
 *
 * Использование:
 * <pre>
 * // Поиск формы списка
 * ListForm form = formResolver.resolveListForm(
 *     Nomenclature.class,
 *     "archived",           // variant
 *     Map.of("year", 2023)  // parameters
 * );
 * </pre>
 */
@org.springframework.stereotype.Component
public class FormResolver {
    /** Pre-read requirements of a validated description, available before an editor or tab is created. */
    public List<String> itemReadPaths(Class<?> type, String variant, Map<String, Object> parameters) {
        var result = new java.util.LinkedHashSet<>(formRegistry.getItemReadPaths(type, variant));
        if (parameters != null && parameters.get("fields") instanceof List<?> fields) {
            for (Object field : fields) {
                if (field instanceof String path && path.contains("."))
                    result.addAll(org.ipro.form.builder.layout.FormReadDependencies.fetchPaths(type, List.of(path)));
            }
        }
        return List.copyOf(result);
    }
    private java.util.List<org.ipro.form.builder.FormTypeCustomization> typeCustomizations = java.util.List.of();

    public void setTypeCustomizations(java.util.List<org.ipro.form.builder.FormTypeCustomization> customizations) {
        typeCustomizations = java.util.List.copyOf(customizations);
    }

    private final FormRegistry formRegistry;
    private final MetadataResolver metadataResolver;
    private final FieldFactory fieldFactory;
    private final ApplicationContext applicationContext;
    private final TableSectionFactory tableSectionFactory;
    private final SelectionFormAssembler selectionFormAssembler;
    private final ServiceLocator serviceLocator;
    private final org.ipro.crud.LookupService lookupService;
    private final GroupingValuesProviderFactory groupingValuesProviderFactory;

    /**
     * D3.5.3-fix: навигатор для контекстов, которые строит резолвер.
     *
     * <p>Резолвер сам открывает кастомные фабрики ({@code resolveListForm}/{@code resolveItemForm}),
     * поэтому его контекст обязан нести то же, что контекст координатора, — иначе одна и та же
     * фабрика получала бы разные контексты в зависимости от того, кто её вызвал. Навигатор
     * UI-scoped, а резолвер — синглтон, поэтому берём его в момент построения контекста, а не в
     * конструкторе.</p>
     */
    private final ObjectProvider<FormNavigator> formNavigators;
    private EmbeddedListFactory embeddedListFactory;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EmbeddedQueryListFactory embeddedQueryListFactory;

    public void setEmbeddedListFactory(EmbeddedListFactory factory) {
        this.embeddedListFactory = Objects.requireNonNull(factory);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public FormResolver(FormRegistry formRegistry,
                        MetadataResolver metadataResolver,
                        FieldFactory fieldFactory,
                        ApplicationContext applicationContext,
                        TableSectionFactory tableSectionFactory,
                        SelectionFormAssembler selectionFormAssembler,
                        ServiceLocator serviceLocator,
                        GroupingValuesProviderFactory groupingValuesProviderFactory,
                        ObjectProvider<FormNavigator> formNavigators) {
        this.formRegistry = formRegistry;
        this.metadataResolver = metadataResolver;
        this.fieldFactory = fieldFactory;
        this.applicationContext = applicationContext;
        this.tableSectionFactory = tableSectionFactory;
        this.selectionFormAssembler = selectionFormAssembler;
        this.serviceLocator = serviceLocator;
        this.lookupService = applicationContext.getBean(org.ipro.crud.LookupService.class);
        this.groupingValuesProviderFactory = groupingValuesProviderFactory;
        this.formNavigators = formNavigators;
    }

    /** Совместимость со старыми тестами: ручное создание → группировка и навигация недоступны. */
    public FormResolver(FormRegistry formRegistry,
                        MetadataResolver metadataResolver,
                        FieldFactory fieldFactory,
                        ApplicationContext applicationContext,
                        TableSectionFactory tableSectionFactory,
                        SelectionFormAssembler selectionFormAssembler,
                        ServiceLocator serviceLocator) {
        this(formRegistry, metadataResolver, fieldFactory, applicationContext,
            tableSectionFactory, selectionFormAssembler, serviceLocator,
            (GroupingValuesProviderFactory) null, null);
    }

    /**
     * Навигатор активного UI либо {@code null}, если резолвер вызван вне UI.
     *
     * <p>Вне UI навигации нет по определению: ручное создание формы в тесте или фоновой вызов
     * не должны открывать вкладки. Vaadin-скоуп в этом случае бросает {@code IllegalStateException}
     * ({@code UI.getCurrentOrThrow()}), а Spring может бросить {@code BeansException}, если бина нет
     * вовсе, — оба случая означают одно: навигации здесь нет.</p>
     */
    private FormNavigator navigatorOrNull() {
        if (formNavigators == null) {
            return null;
        }
        try {
            return formNavigators.getIfAvailable();
        } catch (BeansException | IllegalStateException noActiveUiOrNoNavigator) {
            return null;
        }
    }

    /**
     * Получить FormRegistry (для доступа к кастомным View).
     */
    public FormRegistry getFormRegistry() {
        return formRegistry;
    }

    /**
     * Найти и создать форму списка (ListForm).
     *
     * @param entityClass класс сущности
     * @param variant имя варианта (null = default)
     * @param parameters параметры для кастомной формы
     * @return ListForm (кастомная или generic)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T extends IdentifiableEntity<Long>, ID> ListForm<T, ID> resolveListForm(
            Class<T> entityClass,
            String variant,
            Map<String, Object> parameters) {

        // 1. Найти кастомную форму по варианту; неизвестный key — ошибка (strict, PR-1.4)
        if (variant != null) {
            FormFactory factory = formRegistry.findListForm(entityClass, variant);
            if (factory != null) {
                Component component = factory.create(buildListFormContext(entityClass, variant,
                    parameters));
                if (component instanceof ListForm) {
                    return prepareListForm(entityClass, variant, (ListForm<T, ID>) component, parameters);
                }
                throw new IllegalStateException(
                    "FormFactory for " + entityClass.getSimpleName() + " LIST variant '" + variant +
                    "' returned " + component.getClass().getName() + " instead of ListForm");
            }
            if (formRegistry.hasListColumns(entityClass, variant)) {
                return prepareListForm(entityClass, variant,
                    createGenericListForm(entityClass, variant, parameters), parameters);
            }
            throw unknownVariant(entityClass, "LIST", variant);
        }

        // 2. Попробовать найти default кастомную форму
        FormFactory factory = formRegistry.findListForm(entityClass, null);
        if (factory != null) {
            Component component = factory.create(buildListFormContext(entityClass, null,
                parameters));
            if (component instanceof ListForm) {
                return prepareListForm(entityClass, null, (ListForm<T, ID>) component, parameters);
            }
            throw new IllegalStateException(
                "FormFactory for " + entityClass.getSimpleName() + " LIST default variant " +
                "returned " + component.getClass().getName() + " instead of ListForm");
        }

        // 3. Создать generic форму из метаданных
        return prepareListForm(entityClass, null,
            createGenericListForm(entityClass, null, parameters), parameters);
    }

    /**
     * Найти и создать форму элемента (ItemForm).
     *
     * @param entityClass класс сущности
     * @param variant имя варианта (null = default)
     * @param id ID записи (null = создание новой)
     * @param parameters параметры для кастомной формы
     *                   Поддерживаемые параметры:
     *                   - "fields" (List<String>) - список имён полей для отображения
     * @return ItemForm (кастомная или generic)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T extends IdentifiableEntity<Long>, ID> ItemForm<T> resolveItemForm(
            Class<T> entityClass,
            String variant,
            ID id,
            Map<String, Object> parameters) {

        // 1. Найти кастомную форму по варианту; неизвестный key — ошибка (strict, PR-1.4)
        if (variant != null) {
            FormFactory factory = formRegistry.findItemForm(entityClass, variant);
            if (factory != null) {
                FormContext context = buildItemFormContext(entityClass, id, parameters);
                Component component = factory.create(context);
                if (component instanceof ItemForm) {
                    ItemForm<T> form = (ItemForm<T>) component;
                    configureHistory(form);
                    prepareDescription(form, entityClass);
                    applyItemCustomizers(entityClass, variant, id, form, parameters);
                    tableSectionFactory.attachTableSections(form, entityClass);
                    return form;
                }
                throw new IllegalStateException(
                    "FormFactory for " + entityClass.getSimpleName() + " ITEM variant '" + variant +
                    "' returned " + component.getClass().getName() + " instead of ItemForm");
            }
            throw unknownVariant(entityClass, "ITEM", variant);
        }

        // 2. Попробовать найти default кастомную форму
        FormFactory factory = formRegistry.findItemForm(entityClass, null);
        if (factory != null) {
            FormContext context = buildItemFormContext(entityClass, id, parameters);
            Component component = factory.create(context);
                if (component instanceof ItemForm) {
                    ItemForm<T> form = (ItemForm<T>) component;
                    configureHistory(form);
                    prepareDescription(form, entityClass);
                    applyItemCustomizers(entityClass, null, id, form, parameters);
                    tableSectionFactory.attachTableSections(form, entityClass);
                    return form;
                }
            throw new IllegalStateException(
                "FormFactory for " + entityClass.getSimpleName() + " ITEM default variant " +
                "returned " + component.getClass().getName() + " instead of ItemForm");
        }

        // 3. Создать generic форму из метаданных
        ItemForm<T> genericForm = createGenericItemForm(entityClass, parameters);
        configureHistory(genericForm);
        applyItemCustomizers(entityClass, null, id, genericForm, parameters);
        tableSectionFactory.attachTableSections(genericForm, entityClass);
        return genericForm;
    }

    private void configureHistory(ItemForm<?> form) {
        form.setRecordHistoryOpener(() -> {
            var provider = applicationContext.getBeanProvider(org.ipro.form.spi.RecordHistoryOpener.class);
            if (provider == null) return null;
            try { return provider.getIfAvailable(); }
            catch (org.springframework.beans.factory.support.ScopeNotActiveException inactive) { return null; }
        });
    }

    private void prepareDescription(ItemForm<?> form, Class<?> entityClass) {
        if (!form.isDescriptionBuilt()) {
            if (embeddedListFactory != null) form.setEmbeddedListFactory(embeddedListFactory);
            if (embeddedQueryListFactory != null) form.setEmbeddedQueryListFactory(embeddedQueryListFactory);
            form.buildDescription(
                org.ipro.form.builder.ItemFormCustomizationRegistrar.descriptionMetadata(metadataResolver, entityClass), fieldFactory);
        }
    }

    /**
     * Найти и создать форму выбора (SelectionForm) для сущности.
     *
     * Стратегия — та же strict, что у List/Item, но default-ветка чаще ведёт в generic:
     * конфигурация колонок Выбора по умолчанию живёт на самой целевой сущности
     * ({@code @EntityMetadata.selectColumns()}), а варианты — в реестре
     * (см. {@code SelectionFormCustomization}).
     *
     * @param entityClass класс сущности для выбора
     * @param onSelect колбэк при выборе записи
     * @return готовый SelectionForm
     */
    public <T extends IdentifiableEntity<Long>, ID> SelectionForm<T> resolveSelectionForm(
            Class<T> entityClass, Consumer<T> onSelect) {
        return resolveSelectionForm(entityClass, null, onSelect, Map.of());
    }

    public <T extends IdentifiableEntity<Long>, ID> SelectionForm<T> resolveSelectionForm(
            Class<T> entityClass, Consumer<T> onSelect, org.ipro.filtergrid.filter.SeedFilter seed) {
        return resolveSelectionForm(entityClass, null, onSelect,
            seed == null ? Map.of() : Map.of(seed.path(), seed.value()));
    }

    public <T extends IdentifiableEntity<Long>, ID> SelectionForm<T> resolveSelectionForm(
            Class<T> entityClass, Consumer<T> onSelect, Map<String, Object> filters) {
        return resolveSelectionForm(entityClass, null, onSelect, filters);
    }

    /**
     * Форма выбора по именованному варианту.
     *
     * @param variant имя варианта (null = default): сначала ищется кастомная фабрика
     *                в реестре, затем data-вариант (набор колонок); неизвестный key —
     *                {@code IllegalStateException} (fallback запрещён, как у List/Item)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T extends IdentifiableEntity<Long>, ID> SelectionForm<T> resolveSelectionForm(
            Class<T> entityClass, String variant, Consumer<T> onSelect, Map<String, Object> filters) {
        Map<String, Object> effectiveFilters = filters == null ? Map.of() : filters;

        if (variant != null) {
            FormFactory factory = formRegistry.findSelectionForm(entityClass, variant);
            if (factory != null) {
                Component component = factory.create(
                    buildListFormContext(entityClass, variant, effectiveFilters));
                if (component instanceof SelectionForm) {
                    SelectionForm<T> form = (SelectionForm<T>) component;
                    attachSelectionContextFilters(form, entityClass, variant, effectiveFilters);
                    return form;
                }
                throw new IllegalStateException(
                    "FormFactory for " + entityClass.getSimpleName() + " SELECTION variant '" + variant +
                    "' returned " + component.getClass().getName() + " instead of SelectionForm");
            }
            SelectionFormAssembler.ResolvedSelection resolved =
                org.ipro.form.builder.SelectionColumnResolver.resolve(
                    metadataResolver, formRegistry, entityClass, variant);
            if (resolved == null) throw unknownVariant(entityClass, "SELECTION", variant);
            SelectionForm<T> form = selectionFormAssembler.assemble(
                entityClass, onSelect, effectiveFilters, resolved, variant);
            attachSelectionContextFilters(form, entityClass, variant, effectiveFilters);
            return form;
        }

        FormFactory factory = formRegistry.findSelectionForm(entityClass, null);
        if (factory != null) {
            Component component = factory.create(
                buildListFormContext(entityClass, null, effectiveFilters));
            if (component instanceof SelectionForm) {
                SelectionForm<T> form = (SelectionForm<T>) component;
                attachSelectionContextFilters(form, entityClass, null, effectiveFilters);
                return form;
            }
            throw new IllegalStateException(
                "FormFactory for " + entityClass.getSimpleName() + " SELECTION default variant " +
                "returned " + component.getClass().getName() + " instead of SelectionForm");
        }

        SelectionForm<T> form = selectionFormAssembler.assemble(entityClass, onSelect, effectiveFilters);
        attachSelectionContextFilters(form, entityClass, null, effectiveFilters);
        return form;
    }

    /**
     * Тот же ряд контекст-фильтров, что у списка этой сущности (идентичность):
     * декларация одна ({@code FormRegistry.getContextFilters}), панель строится
     * при каждом открытии на свежем диалоге.
     */
    private <T extends IdentifiableEntity<Long>> void attachSelectionContextFilters(
            SelectionForm<T> form, Class<T> entityClass, String variant,
            Map<String, Object> fixedFilters) {
        org.ipro.form.builder.SelectionContextFilters.attach(form, entityClass, variant, fixedFilters,
            formRegistry, metadataResolver, lookupService, selectionFormAssembler);
    }

    /** Открыть выбор с несколькими фиксированными ограничениями связи. */
    public <T extends IdentifiableEntity<Long>, ID> SelectionForm<T> resolveSelectionFormWithSeeds(
            Class<T> entityClass, Consumer<T> onSelect,
            java.util.Collection<org.ipro.filtergrid.filter.SeedFilter> seeds) {
        Map<String, Object> filters = new java.util.LinkedHashMap<>();
        if (seeds != null) {
            for (var seed : seeds) if (seed != null) filters.put(seed.path(), seed.value());
        }
        return selectionFormAssembler.<T, ID>assemble(entityClass, onSelect, filters);
    }

    /**
     * Строит FormContext для кастомных ITEM-фабрик, зарегистрированных через
     * {@code ItemFormCustomization}/{@code ItemFormVariants} — всегда кладёт типизированные
     * metadataResolver/fieldFactory, которые фабрике нужны, чтобы самой резолвить метаданные
     * и создавать поля.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private <T extends IdentifiableEntity<Long>> FormContext buildListFormContext(Class<T> entityClass, String variant,
                                                                          Map<String, Object> parameters) {
        BaseService<T, ?> service = findService(entityClass);
        return FormContext.builder(entityClass)
            .parameters(parameters)
            .metadataResolver(metadataResolver)
            .fieldFactory(fieldFactory)
            .entityLookup(lookupService)
            .service(service)
            .formNavigator(navigatorOrNull())
            .embeddedListFactory(embeddedListFactory)
            .embeddedQueryListFactory(embeddedQueryListFactory)
            .parameter("variant", variant)
            .build();
    }

    /**
     * Контекст кастомной ITEM-формы: те же типизированные инфраструктурные поля, что
     * и у LIST-контекста. Зависимости фабрики приходят конструктором Spring-бина
     * customization, а не из контекста: D3.5.1 убрал {@code ApplicationContext}
     * из публичного UI API.
     */
    private <ID> FormContext buildItemFormContext(Class<?> entityClass, ID id, Map<String, Object> parameters) {
        return FormContext.builder(entityClass)
            .id(id)
            .parameters(parameters)
            .metadataResolver(metadataResolver)
            .fieldFactory(fieldFactory)
            .entityLookup(lookupService)
            .formNavigator(navigatorOrNull())
            .embeddedListFactory(embeddedListFactory)
            .embeddedQueryListFactory(embeddedQueryListFactory)
            .build();
    }

    // === Создание generic форм из метаданных ===

    @SuppressWarnings({"unchecked", "rawtypes"})
    private <T extends IdentifiableEntity<Long>, ID> ListForm<T, ID> createGenericListForm(
            Class<T> entityClass, String variant,
            Map<String, Object> parameters) {
        EntityMetadataInfo meta = metadataResolver.resolve(entityClass);
        BaseService<T, ID> service = findService(entityClass);
        var columns = resolveListColumns(entityClass, variant);
        ListForm<T, ID> form;
        if (groupingValuesProviderFactory == null || typeCustomizations.stream()
                .anyMatch(customization -> customization.supports(entityClass) && !customization.supportsGrouping())) {
            form = new ListForm<>(meta, service, null, columns);
        } else {
            GroupValuesService<T> gvs = groupingValuesProviderFactory.create(entityClass);
            form = new ListForm<>(meta, service, gvs, columns);
        }
        return form;
    }

    /**
     * Разрешить слои настроек команд списка. Семейство применяется после платформы, затем
     * default-конфигурация сущности, именованный вариант и экземпляр. UI не создаётся.
     */
    public ListCommandLayout resolveListCommands(Class<?> entityClass, String variant) {
        return resolveListCommands(entityClass, variant, null);
    }

    /** Разрешить слои с необязательным экземплярным слоем. */
    public ListCommandLayout resolveListCommands(Class<?> entityClass, String variant,
                                                 ListCommandLayout instance) {
        var registries = applicationContext.getBeansOfType(org.ipro.form.action.ActionRegistry.class).values();
        return resolveListCommands(entityClass, variant, instance, id ->
            ListCommandLayout.isPlatformKey(id) || registries.stream().anyMatch(registry -> registry.resolve(
                org.ipro.form.action.ActionSurface.LIST_TOOLBAR, entityClass, variant, id).isPresent()));
    }

    /**
     * Разрешить слои с явным предикатом известных действий без создания редакторов/форм.
     */
    public ListCommandLayout resolveListCommands(Class<?> entityClass, String variant,
                                                 ListCommandLayout instance,
                                                 Predicate<ActionId> knownActions) {
        Objects.requireNonNull(entityClass, "entityClass");
        ListCommandLayout resolved = ListCommandLayout.platformDefaults();
        for (var customization : typeCustomizations) {
            if (!customization.supports(entityClass)) continue;
            var builder = ListCommandLayout.builder();
            customization.configureListCommands(entityClass, builder);
            resolved = builder.build().overlayOn(resolved);
        }
        ListCommandLayout defaultLayout = formRegistry.getListCommandLayout(entityClass, null);
        if (defaultLayout != null) {
            resolved = defaultLayout.overlayOn(resolved);
        }
        if (variant != null) {
            ListCommandLayout variantLayout = formRegistry.getListCommandLayout(entityClass, variant);
            if (variantLayout != null) {
                resolved = variantLayout.overlayOn(resolved);
            }
        }
        if (instance != null) {
            resolved = instance.overlayOn(resolved);
        }
        if (knownActions != null) {
            resolved.validate(knownActions, "list commands " + entityClass.getSimpleName()
                + " variant '" + variant + "'");
        }
        return resolved;
    }

    /** Data-only resolution, also used by startup validation; never constructs a component. */
    public List<org.ipro.metadata.ColumnPath> resolveListColumns(Class<?> entityClass, String variant) {
        EntityMetadataInfo meta = metadataResolver.resolve(entityClass);
        List<String> declared = formRegistry.getListColumns(entityClass, variant);
        List<org.ipro.metadata.ColumnPath> columns = declared == null || declared.isEmpty()
            ? meta.getListColumnPaths()
            : declared.stream().map(path -> org.ipro.metadata.ColumnPath.resolve(entityClass, path)).toList();
        var declarations = metadataResolver.getFormColumnDeclarations();
        if (variant != null && declarations != null) {
            var resolved = declarations.resolveColumns(meta,
                org.ipro.metadata.FormColumnDeclarations.Kind.LIST, variant);
            if (resolved != null) columns = resolved;
        }
        return applyFamilyColumnProperties(entityClass, variant, columns);
    }

    private List<org.ipro.metadata.ColumnPath> applyFamilyColumnProperties(Class<?> entityClass, String variant,
            List<org.ipro.metadata.ColumnPath> columns) {
        for (var customization : typeCustomizations) {
            if (!customization.supports(entityClass)) continue;
            var properties = org.ipro.metadata.FormColumnDeclarations.auto();
            customization.configureListColumns(entityClass, properties);
            columns = properties.applyTo(columns, customization.getClass().getName() + " for " + entityClass.getName()
                + " variant '" + variant + "'");
        }
        var declarations = metadataResolver.getFormColumnDeclarations();
        var declaration = declarations == null ? null : declarations.find(entityClass,
            org.ipro.metadata.FormColumnDeclarations.Kind.LIST, variant);
        return declaration == null ? columns : org.ipro.metadata.FormColumnDeclarations.applyProperties(
            columns, declaration.properties(), declaration.source());
    }

    /**
     * Применяет общий контекст открытия ко всем ListForm, включая кастомные фабрики,
     * затем — поведенческие кастомайзеры (сначала default сущности, затем вариантные).
     */
    private <T extends IdentifiableEntity<Long>, ID> ListForm<T, ID> prepareListForm(
            Class<T> entityClass, String variant,
            ListForm<T, ID> form, Map<String, Object> parameters) {
        form.setFormVariant(variant);
        // Настройки команд разрешаются до кастомайзеров: экземплярный слой, добавленный
        // фабрикой/кастомайзером, накладывается поверх, а не теряется.
        form.setCommandLayout(resolveListCommands(entityClass, variant));
        form.setOpeningParameters(parameters);
        form.setMetadataResolver(metadataResolver);
        var lookupProvider = applicationContext.getBeanProvider(org.ipro.crud.LookupService.class);
        form.setLookupService(lookupProvider == null ? null : lookupProvider.getIfAvailable());
        form.setSelectionFormProvider((source, onSelect) -> resolveSelectionForm(source, onSelect));
        // Generic grids already received these values before construction. Factories also get
        // family policy before display; keep their own composition and their reset target.
        var current = form.getActiveColumns();
        var properties = applyFamilyColumnProperties(entityClass, variant, current).stream()
            .map(path -> path.toSpec(entityClass)).toList();
        if (!properties.equals(current.stream().map(path -> path.toSpec(entityClass)).toList())) {
            form.setColumnProperties(properties, "Resolved form properties for " + entityClass.getName());
        }
        Map<String, Object> seedValues = new java.util.LinkedHashMap<>();
        Object rawFilters = parameters == null ? null : parameters.get("contextFilters");
        if (rawFilters instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    seedValues.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }
        if (parameters != null) {
            for (var seed : org.ipro.filtergrid.filter.SeedFilter.allFromParameters(parameters)) {
                if (seed.path() != null && !seed.path().isBlank() && seed.value() != null) {
                    seedValues.put(seed.path(), seed.value());
                }
            }
        }
        if (!seedValues.isEmpty()) {
            form.setOpeningContextFilters(seedValues);
        }
        FormContext familyContext = buildListFormContext(entityClass, variant, parameters);
        typeCustomizations.stream().filter(customization -> customization.supports(entityClass))
            .forEach(customization -> customization.customizeList(form, familyContext));
        java.util.List<org.ipro.form.builder.ListFormCustomizer> customizers =
            new java.util.ArrayList<>(formRegistry.getListCustomizers(entityClass, null));
        if (variant != null) {
            customizers.addAll(formRegistry.getListCustomizers(entityClass, variant));
        }
        if (!customizers.isEmpty()) {
            FormContext ctx = buildListFormContext(entityClass, variant, parameters);
            for (org.ipro.form.builder.ListFormCustomizer customizer : customizers) {
                customizer.customize(form, ctx);
            }
        }
        form.setContextFilters(formRegistry.resolveListContextFilters(entityClass, variant));
        return form;
    }

    /**
     * Поведенческие кастомайзеры карточки: после сборки (generic или фабрика),
     * но ДО подключения табличных частей. Сначала default сущности, затем вариантные.
     */
    private <T extends IdentifiableEntity<Long>, ID> void applyItemCustomizers(
            Class<T> entityClass, String variant, ID id,
            ItemForm<T> form, Map<String, Object> parameters) {
        FormContext familyContext = buildItemFormContext(entityClass, id, parameters);
        typeCustomizations.stream().filter(customization -> customization.supports(entityClass))
            .forEach(customization -> customization.customizeItem(form, familyContext));
        java.util.List<org.ipro.form.builder.ItemFormCustomizer> customizers =
            new java.util.ArrayList<>(formRegistry.getItemCustomizers(entityClass, null));
        if (variant != null) {
            customizers.addAll(formRegistry.getItemCustomizers(entityClass, variant));
        }
        if (customizers.isEmpty()) return;
        FormContext ctx = buildItemFormContext(entityClass, id, parameters);
        for (org.ipro.form.builder.ItemFormCustomizer customizer : customizers) {
            customizer.customize(form, ctx);
        }
    }

    @SuppressWarnings("unchecked")
    private <T extends IdentifiableEntity<Long>> ItemForm<T> createGenericItemForm(
            Class<T> entityClass,
            Map<String, Object> parameters) {

        if (!MetadataResolver.isApplicable(entityClass)) {
            RowMetadataInfo rowMeta = metadataResolver.resolveRowMetadata(entityClass);
            List<String> rowFields = parameters != null ? (List<String>) parameters.get("fields") : null;
            List<FieldMetadataInfo> formFields = rowFields == null ? rowMeta.getFormFields()
                : rowMeta.getFormFields().stream().filter(f -> rowFields.contains(f.getName())).toList();
            return new ItemForm<>(entityClass, formFields, fieldFactory);
        }

        EntityMetadataInfo meta = metadataResolver.resolve(entityClass);

        // Проверяем параметр "fields" для фильтрации полей
        List<String> fields = parameters != null ? (List<String>) parameters.get("fields") : null;

        return new ItemForm<>(meta, fieldFactory, fields);
    }

    // === Поиск сервисов ===

    private <T extends IdentifiableEntity<Long>, ID> BaseService<T, ID> findService(Class<T> entityClass) {
        return serviceLocator.findService(entityClass);
    }

    private static IllegalStateException unknownVariant(Class<?> entityClass, String formType, String variant) {
        return new IllegalStateException(
            "Unknown " + formType + " variant '" + variant + "' for " + entityClass.getName() +
            " — fallback to default/generic is forbidden (strict variants). " +
            "Check that the variant is registered in the corresponding form customization.");
    }
}
