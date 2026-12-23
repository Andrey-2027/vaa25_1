package org.ipro.form.builder;

import org.ipro.form.registry.FormRegistry;
import org.springframework.beans.factory.InitializingBean;

import java.util.List;

/**
 * Находит все бины {@link ListFormCustomization} и регистрирует их варианты в
 * {@link FormRegistry}. Один общий класс на весь проект — конкретные классы-конфиги (по одному
 * на сущность, см. {@code org.ip.views.forms}) ничего не знают про {@code FormRegistry} или
 * жизненный цикл Spring-бинов, только описывают FormFactory/View-класс через
 * {@link ListFormVariants}.
 */
/**
 * Регистрация бина — в {@code FormAutoConfiguration}, без условий: регистратор агрегирует вклады
 * приложения в реестр форм (D3.5.5).
 */
public class ListFormCustomizationRegistrar implements InitializingBean,
        org.springframework.beans.factory.BeanFactoryAware, org.springframework.beans.factory.SmartInitializingSingleton {

    private final FormRegistry formRegistry;
    private final List<ListFormCustomization> customizations;
    private final org.ipro.metadata.MetadataResolver metadata;
    private org.springframework.beans.factory.BeanFactory beanFactory;
    private final java.util.Map<Class<?>, java.util.Map<String, org.ipro.form.builder.layout.ListDetailLayout>> details = new java.util.LinkedHashMap<>();

    public ListFormCustomizationRegistrar(FormRegistry formRegistry,
                                          List<ListFormCustomization> customizations) {
        this(formRegistry, customizations, new org.ipro.metadata.MetadataResolver());
    }

    public ListFormCustomizationRegistrar(FormRegistry formRegistry, List<ListFormCustomization> customizations,
                                          org.ipro.metadata.MetadataResolver metadata) {
        this.formRegistry = formRegistry;
        this.customizations = customizations;
        this.metadata = metadata;
    }
    @Override public void setBeanFactory(org.springframework.beans.factory.BeanFactory factory) { beanFactory = factory; }

    @Override
    public void afterPropertiesSet() {
        for (ListFormCustomization customization : customizations) {
            Class<?> entityClass = customization.entityClass();
            String source = customization.getClass().getName();
            ListFormVariants variants = new ListFormVariants();
            customization.configure(variants);
            if (!variants.getDetails().isEmpty()) {
                var compiled = new java.util.LinkedHashMap<String, org.ipro.form.builder.layout.ListDetailLayout>();
                variants.getDetails().forEach((variant, declaration) -> compiled.put(variant,
                        org.ipro.form.builder.layout.ListDetailLayout.describe(metadata.resolve(entityClass), declaration)));
                if (details.putIfAbsent(entityClass, compiled) != null)
                    throw new IllegalArgumentException("Duplicate list detail configuration: " + entityClass.getName());
                formRegistry.addListCustomizer(entityClass, null, (form, context) -> {
                    var selected = compiled.getOrDefault(context.getParameter("variant"), compiled.get(null));
                    if (selected != null) form.configureDetail(selected, context);
                });
            }
            variants.getColumns().forEach((variant, columns) -> {
                columns.forEach(path -> org.ipro.metadata.ColumnPath.resolve(entityClass, path));
                formRegistry.registerListColumns(entityClass, variant, columns, source);
            });

            variants.getFactories().forEach((variant, factory) ->
                formRegistry.registerListForm(entityClass, variant, factory, source));

            variants.getViewFactories().forEach((variant, factory) ->
                formRegistry.registerListFormView(entityClass, variant, factory, source));

            variants.getViews().forEach((variant, viewClass) ->
                formRegistry.registerListFormView(entityClass, variant, viewClass, source));

            variants.getCommandLayouts().forEach((variant, layout) -> {
                try {
                    layout.validateStructure();
                } catch (IllegalArgumentException invalid) {
                    throw new IllegalArgumentException(source + ": list commands for "
                        + entityClass.getSimpleName() + " variant '" + variant + "': "
                        + invalid.getMessage(), invalid);
                }
                formRegistry.registerListCommandLayout(entityClass, variant, layout, source);
            });

            var fields = new java.util.LinkedHashMap<String, ContextFilterField>();
            customization.contextFilters().forEach(field -> fields.put(field.path(), field));
            for (var field : variants.getFilterPanel()) {
                if (fields.put(field.path(), field) != null)
                    org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                        "{}: duplicate filter '{}': filterPanel overrides contextFilters()", source, field.path());
            }
            for (var field : fields.values()) {
                try {
                    var path = org.ipro.metadata.ColumnPath.resolve(entityClass, field.path());
                    if (field.options().operation() == ContextFilterOptions.Operation.PERIOD
                            && path.getResolvedType() != org.ipro.metadata.annotation.FieldType.DATE
                            && path.getResolvedType() != org.ipro.metadata.annotation.FieldType.DATETIME)
                        throw new IllegalArgumentException("Period requires a date or datetime field");
                } catch (IllegalArgumentException invalid) {
                    throw new IllegalArgumentException(source + ": filter '" + field.path() + "': " + invalid.getMessage(), invalid);
                }
            }
            formRegistry.registerContextFilters(entityClass, java.util.List.copyOf(fields.values()), source);

            variants.getContextFilterRows().forEach((variant, rowFields) ->
                formRegistry.registerVariantContextFilters(entityClass,
                    org.ipro.form.registry.FormType.LIST, variant, rowFields, source));

            variants.getCustomizers().forEach((variant, customizerList) ->
                customizerList.forEach(customizer ->
                    formRegistry.addListCustomizer(entityClass, variant, customizer)));
        }
    }

    @Override public void afterSingletonsInstantiated() {
        details.forEach((entity, variants) -> variants.values().forEach(detail -> validateDetail(detail.nodes(), entity)));
    }

    private static IllegalArgumentException unsupportedDetailNode(org.ipro.form.builder.layout.LayoutNode node) {
        return new IllegalArgumentException("List detail accepts only lists, groups, dock, splits, panels and tabs; got "
                + node.getClass().getSimpleName());
    }
    private void validateDetail(java.util.List<org.ipro.form.builder.layout.LayoutNode> nodes, Class<?> entity) {
        org.ipro.form.builder.layout.LayoutTree.walk(nodes, node -> {
            switch (node) {
                case org.ipro.form.builder.layout.ElementNode ignored -> { }
                case org.ipro.form.builder.layout.PanelNode ignored -> { }
                case org.ipro.form.builder.layout.GroupNode ignored -> { }
                case org.ipro.form.builder.layout.DockNode ignored -> { }
                case org.ipro.form.builder.layout.SplitNode ignored -> { }
                case org.ipro.form.builder.layout.TabSheetNode ignored -> { }
                case org.ipro.form.builder.layout.EmbeddedListNode list -> list.filtersFor(entity);
                case org.ipro.form.builder.layout.QueryListNode list -> {
                    var factory = beanFactory == null ? null : beanFactory.getBeanProvider(
                            org.ipro.form.registry.EmbeddedQueryListFactory.class).getIfAvailable();
                    if (factory == null) throw new IllegalArgumentException("Query list factory is not installed: " + list.key());
                    factory.validate(list, entity);
                }
                case org.ipro.form.builder.layout.FieldNode ignored -> throw unsupportedDetailNode(node);
                case org.ipro.form.builder.layout.DisplayNode ignored -> throw unsupportedDetailNode(node);
                case org.ipro.form.builder.layout.CustomNode ignored -> throw unsupportedDetailNode(node);
                case org.ipro.form.builder.layout.ExternalNode ignored -> throw unsupportedDetailNode(node);
                case org.ipro.form.builder.layout.SectionNode ignored -> throw unsupportedDetailNode(node);
                case org.ipro.form.builder.layout.RemainingFieldsNode ignored -> throw unsupportedDetailNode(node);
            }
        });
    }
}
