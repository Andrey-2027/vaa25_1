package org.ipro.form.builder.layout;

import com.vaadin.flow.component.Component;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.metadata.ColumnPath;
import org.ipro.metadata.EntityMetadataInfo;
import org.ipro.metadata.FieldMetadataInfo;

import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;

/** A component-free, per-opening description. Only compilation produces immutable layout nodes. */
public final class Layout {
    private final EntityMetadataInfo metadata;
    private final String source;
    private final List<Element> roots = new ArrayList<>();
    private final Set<String> acknowledged = new HashSet<>();
    private boolean declared;
    private ItemFormLayout token;

    private int horizontalSeq;
    private int verticalSeq;
    private int dockSeq;
    private int splitSeq;
    private int fieldsSeq;

    public Layout(EntityMetadataInfo metadata) { this(metadata, metadata.getEntityClass().getName()); }
    public Layout(EntityMetadataInfo metadata, String source) {
        this.metadata = Objects.requireNonNull(metadata);
        this.source = Objects.requireNonNull(source);
    }

    public Element field(String name) { return new Element(Kind.FIELD, name, false); }

    /**
     * Упорядоченная заглушка нескольких полей сущности. Раскрывается до {@code adjust()} в
     * отдельные элементы {@link #field(String)} с идентификаторами по именам полей.
     */
    public Element fields(String... names) {
        if (names == null || names.length == 0) {
            throw error("fields(...)", "fields() requires at least one field name; use field(name) or adjust(...)");
        }
        var seen = new LinkedHashSet<String>();
        for (String name : names) {
            if (name == null || name.isBlank()) {
                throw error("fields(...)", "Blank field name in fields(...)");
            }
            if (!seen.add(name)) {
                throw error("fields(" + name + ")", "Duplicate field '" + name + "' in fields(...)");
            }
        }
        var element = new Element(Kind.FIELDS, "$fields:" + (++fieldsSeq), true);
        element.fieldNames.addAll(seen);
        return element;
    }

    public Element external(org.ipro.form.builder.External<?, ?, ?> field) {
        var element = new Element(Kind.EXTERNAL, Objects.requireNonNull(field).key(), false);
        element.external = field;
        return element;
    }

    public SelectionValue value(String path) { return new SelectionValue.FieldValue(path); }
    public SelectionValue self() { return new SelectionValue.Self(); }

    public Element display(String path) { return new Element(Kind.DISPLAY, path, false); }
    public Element display(String id, Function<Object, String> formatter) {
        var element = display(id);
        element.formatter = Objects.requireNonNull(formatter);
        return element;
    }

    public Element custom(String id, Supplier<? extends Component> factory) {
        var element = new Element(Kind.CUSTOM, id, false);
        element.factory = Objects.requireNonNull(factory);
        return element;
    }

    /**
     * @deprecated Используйте {@link #horizontal(Element...)} или {@link #vertical(Element...)}.
     * Сохраняется на время миграции; удаление планируется отдельным изменением после инвентаризации.
     */
    @Deprecated
    public Element panel(String id) { return new Element(Kind.PANEL, id, false); }

    public Element horizontal(Element... children) {
        var element = new Element(Kind.HORIZONTAL, "$horizontal:" + (++horizontalSeq), true);
        element.horizontalMode = GroupNode.HorizontalMode.FILL;
        return appendChildren(element, children);
    }

    public Element horizontal(String id, Element... children) {
        var element = new Element(Kind.HORIZONTAL, id, false);
        element.horizontalMode = GroupNode.HorizontalMode.FILL;
        return appendChildren(element, children);
    }

    public Element vertical(Element... children) {
        var element = new Element(Kind.VERTICAL, "$vertical:" + (++verticalSeq), true);
        return appendChildren(element, children);
    }

    public Element vertical(String id, Element... children) {
        var element = new Element(Kind.VERTICAL, id, false);
        return appendChildren(element, children);
    }

    public Element dock() {
        return new Element(Kind.DOCK, "$dock:" + (++dockSeq), true);
    }

    public Element dock(String id) {
        return new Element(Kind.DOCK, id, false);
    }

    public Element horizontalSplit(int percent) {
        return createSplit("$split:" + (++splitSeq), true, GroupOrientation.HORIZONTAL, percent);
    }

    public Element horizontalSplit(String id, int percent) {
        return createSplit(id, false, GroupOrientation.HORIZONTAL, percent);
    }

    /** Доступно в деталях списка; в карточке элемента публикация зависит от решения LG-06. */
    Element verticalSplit(int percent) {
        return createSplit("$split:" + (++splitSeq), true, GroupOrientation.VERTICAL, percent);
    }

    /** Доступно в деталях списка; в карточке элемента публикация зависит от решения LG-06. */
    Element verticalSplit(String id, int percent) {
        return createSplit(id, false, GroupOrientation.VERTICAL, percent);
    }

    private Element createSplit(String id, boolean synthetic, GroupOrientation orientation, int percent) {
        var element = new Element(Kind.SPLIT, id, synthetic);
        element.splitOrientation = orientation;
        validateSplitPosition(id, percent);
        element.splitPosition = percent;
        return element;
    }

    private Element appendChildren(Element group, Element... children) {
        if (children != null && children.length > 0) {
            group.add(children);
        }
        return group;
    }

    public Element tabs(String id) { return new Element(Kind.TABS, id, false); }
    public Element tab(String id) { return new Element(Kind.TAB, id, false); }

    public Element section(Class<? extends IdentifiableEntity<Long>> rowClass) {
        var element = new Element(Kind.SECTION, Objects.requireNonNull(rowClass).getName(), false);
        element.rowClass = rowClass;
        return element;
    }

    public Element remainingFields() { return new Element(Kind.REMAINING, "$remaining", true); }

    public Element list(Class<? extends IdentifiableEntity<Long>> entityClass) {
        return list("$list:" + Objects.requireNonNull(entityClass).getName(), entityClass);
    }

    /** Explicit id permits several independently configured lists of the same entity. */
    public Element list(String id, Class<? extends IdentifiableEntity<Long>> entityClass) {
        var element = new Element(Kind.LIST, id, false);
        element.listEntity = Objects.requireNonNull(entityClass);
        return element;
    }

    public Element queryList(String id, String key) {
        var element = new Element(Kind.QUERY_LIST, id, false);
        element.queryKey = Objects.requireNonNull(key);
        return element;
    }

    public ItemFormLayout of(Element... elements) {
        if (declared) throw error("of", "layout.of may be called only once");
        declared = true;
        if (elements != null) {
            for (Element element : elements) {
                if (element == null) throw error("of", "Layout element must not be null");
                roots.add(element);
            }
        }
        token = new ItemFormLayout(List.of());
        return token; // Materialized only after expand + adjust + validation.
    }

    public void verifyResult(ItemFormLayout result) {
        if (result != token || !declared) throw error("layout", "layout must return l.of(...)");
    }

    /** Internal description boundary: validate structure and original external placement before adjust. */
    public void validateExternalPlacement(java.util.function.Consumer<org.ipro.form.builder.External<?, ?, ?>> validator) {
        validateBeforeExpansion(true);
        walk(roots, element -> {
            if (element.kind == Kind.EXTERNAL) validator.accept(element.external);
        });
    }

    /** Pre-expansion structural checks: ownership, cycles/reuse, dock/split panes, placeholder parents, collisions. */
    private void validateBeforeExpansion(boolean formFields) {
        var ids = new HashSet<String>();
        var derivedPaneIds = new HashSet<String>();
        var splitExplicitIds = new ArrayList<Element>();

        walk(roots, element -> {
            if (element.owner() != this) {
                throw error(element.id, "Element belongs to another layout");
            }
            if (!ids.add(element.id)) {
                throw error(element.id, "Duplicate element id '" + element.id + "'");
            }
            if (element.kind == Kind.DOCK) {
                if (!element.mainDeclared || element.dockMain.size() != 1) {
                    throw error(element.id, "dock requires main(element) with exactly one root element");
                }
                Element mainChild = element.dockMain.getFirst();
                if (mainChild.kind == Kind.REMAINING || mainChild.kind == Kind.FIELDS) {
                    throw error(element.id, "dock.main cannot directly hold " + mainChild.kind.name().toLowerCase(Locale.ROOT)
                            + "; wrap it in vertical(...)");
                }
            }
            if (element.kind == Kind.SPLIT) {
                if (!formFields && element.splitOrientation == null) {
                    throw error(element.id, "Split orientation is required");
                }
                if (formFields && element.splitOrientation == GroupOrientation.VERTICAL) {
                    throw error(element.id, "verticalSplit is not available in card layout (pending LG-06)");
                }
                if (!element.firstPaneDeclared || !element.secondPaneDeclared) {
                    String expected = element.splitOrientation == GroupOrientation.HORIZONTAL
                            ? "left(...) and right(...)" : "top(...) and bottom(...)";
                    throw error(element.id, "Split requires both panes: " + expected);
                }
                if (element.firstPane.isEmpty() || element.secondPane.isEmpty()) {
                    throw error(element.id, "Split pane declaration must not be empty");
                }
                if (!element.syntheticId) {
                    splitExplicitIds.add(element);
                }
            }
            if (element.kind == Kind.REMAINING) {
                validateRemainingParent(element);
            }
            if (element.kind == Kind.FIELDS) {
                if (!formFields) {
                    throw error(element.id, "fields(...) is not allowed in list detail layout");
                }
                for (String name : element.fieldNames) {
                    requirePath(name);
                }
            }
        });

        for (Element split : splitExplicitIds) {
            for (String suffix : paneSuffixes(split.splitOrientation)) {
                String derived = split.id + ":" + suffix;
                if (ids.contains(derived) || !derivedPaneIds.add(derived)) {
                    throw error(derived, "Element id collides with split pane address '" + derived + "'");
                }
            }
        }
    }

    private void validateRemainingParent(Element remaining) {
        Element parent = parentElementOrNull(remaining);
        if (parent == null) {
            return; // Root is allowed.
        }
        if (parent.kind == Kind.HORIZONTAL) {
            throw error(remaining.id, "remainingFields() is not allowed directly inside horizontal(...); wrap it in vertical(remainingFields())");
        }
        if (parent.kind == Kind.DOCK && parent.dockMain.contains(remaining)) {
            throw error(remaining.id, "remainingFields() is not allowed directly inside dock.main(...); wrap it in vertical(remainingFields())");
        }
        if (parent.kind == Kind.TABS) {
            throw error(remaining.id, "remainingFields() is not allowed directly inside tabs(...); place it inside a tab(...)");
        }
    }

    public void expandRemaining() {
        if (!declared) of(remainingFields());
        validateBeforeExpansion(true);

        // Step 3: expand every fields("a", "b", ...) placeholder before collecting explicit fields.
        var fieldGroups = new ArrayList<Element>();
        walk(roots, element -> {
            if (element.kind == Kind.FIELDS) fieldGroups.add(element);
        });
        for (Element group : fieldGroups) {
            List<Element> parent = parentOf(group);
            int index = parent.indexOf(group);
            parent.remove(index);
            var expanded = group.fieldNames.stream().map(this::field).toList();
            parent.addAll(index, expanded);
        }

        // Step 4: collect explicit fields across the entire tree, then expand remainingFields().
        var explicit = new HashSet<String>();
        var remaining = new ArrayList<Element>();
        walk(roots, element -> {
            if (element.kind == Kind.FIELD) explicit.add(element.id);
            if (element.kind == Kind.REMAINING) remaining.add(element);
        });
        if (remaining.size() > 1) {
            throw error("$remaining", "Only one remainingFields() is allowed");
        }
        if (!remaining.isEmpty()) {
            var placeholder = remaining.getFirst();
            placeholder.excluded.forEach(this::requireField);
            List<Element> parent = parentOf(placeholder);
            int index = parent.indexOf(placeholder);
            parent.remove(index);
            var fields = metadata.getFormFields().stream()
                    .filter(field -> !explicit.contains(field.getName()) && !placeholder.excluded.contains(field.getName()))
                    .map(field -> field(field.getName())).toList();
            parent.addAll(index, fields);
        }
    }

    public Element element(String id) {
        if (id == null || id.isBlank()) {
            throw error("element", "Element id must not be blank");
        }
        if (findPaneTarget(id) != null) {
            throw error(id, "Split pane '" + id + "' cannot be addressed directly; use placeInto(\"" + id + "\")");
        }
        var matches = new ArrayList<Element>();
        walk(roots, element -> {
            if (element.id.equals(id)) matches.add(element);
        });
        if (matches.size() == 1 && matches.getFirst().syntheticId) {
            throw error(id, "Anonymous container '" + id + "' is not addressable in adjust; assign an explicit id in layout()");
        }
        if (matches.size() != 1) {
            throw error(id, "Expected one element '" + id + "', found " + matches.size());
        }
        return matches.getFirst();
    }

    public ItemFormLayout compile() {
        return compile(true);
    }

    ItemFormLayout compileDetail() {
        validateBeforeExpansion(false);
        return compile(false);
    }

    private ItemFormLayout compile(boolean formFields) {
        var ids = new HashSet<String>();
        var derivedPaneIds = new HashSet<String>();
        var explicitSplits = new ArrayList<Element>();
        var fields = new HashSet<String>();

        walk(roots, element -> {
            if (element.owner() != this) {
                throw error(element.id, "Element belongs to another layout");
            }
            if (!ids.add(element.id)) {
                throw error(element.id, "Duplicate element id '" + element.id + "'");
            }
            if (element.kind == Kind.FIELDS || element.kind == Kind.REMAINING) {
                throw error(element.id, "Unexpanded placeholder '" + element.id + "'; call expandRemaining() before compile()");
            }
            if (!formFields && (element.kind == Kind.FIELD || element.kind == Kind.EXTERNAL
                    || element.kind == Kind.DISPLAY || element.kind == Kind.CUSTOM || element.kind == Kind.SECTION)) {
                throw error(element.id, "List detail accepts only lists, groups, dock, splits, panels and tabs");
            }
            if (element.kind == Kind.DOCK) {
                if (!element.mainDeclared || element.dockMain.size() != 1) {
                    throw error(element.id, "dock requires exactly one root element in main(...)");
                }
            }
            if (element.kind == Kind.SPLIT) {
                if (formFields && element.splitOrientation == GroupOrientation.VERTICAL) {
                    throw error(element.id, "verticalSplit is not available in card layout (pending LG-06)");
                }
                if (!element.firstPaneDeclared || !element.secondPaneDeclared) {
                    String expected = element.splitOrientation == GroupOrientation.HORIZONTAL
                            ? "left(...) and right(...)" : "top(...) and bottom(...)";
                    throw error(element.id, "Split requires both panes: " + expected);
                }
                validateSplitPosition(element.id, element.splitPosition);
                if (!element.syntheticId) {
                    explicitSplits.add(element);
                }
            }
            if (element.kind == Kind.FIELD) {
                requirePath(element.id);
                fields.add(element.id);
                if (element.selectionVariant != null && (metadata.getFieldByName(element.id) == null
                        || !metadata.getFieldByName(element.id).hasLookup()))
                    throw error(element.id, "Selection variant requires a reference field: " + element.id);
            }
            if (element.kind == Kind.EXTERNAL) {
                if (metadata.getFieldByName(element.id) != null)
                    throw error(element.id, "External key conflicts with metadata: " + element.id);
                FormReadDependencies.fetchPaths(metadata.getEntityClass(), element.external.readPaths());
                if (element.selectionVariant != null)
                    throw error(element.id, "External editor owns its selection variant: " + element.id);
            }
            if (element.kind == Kind.DISPLAY && element.formatter == null) requirePath(element.id);
            FormReadDependencies.fetchPaths(metadata.getEntityClass(), element.readPaths);
            if (!element.lookupPaths.isEmpty()) {
                var field = metadata.getFieldByName(element.id);
                if (element.kind != Kind.FIELD || field == null || !field.hasLookup())
                    throw error(element.id, "Lookup dependencies require a reference field: " + element.id);
                FormReadDependencies.fetchPaths(field.getLookupEntity(), element.lookupPaths);
            }
            if (element.kind == Kind.TAB) {
                Element parent = parentElementOrNull(element);
                if (parent == null || parent.kind != Kind.TABS)
                    throw error(element.id, "Tab must belong to tabs: " + element.id);
            }
            if (element.kind == Kind.TABS && element.children.stream().anyMatch(child -> child.kind != Kind.TAB))
                throw error(element.id, "tabs accepts only tab elements: " + element.id);
            if (element.kind != Kind.FIELD && element.kind != Kind.EXTERNAL && element.kind != Kind.LIST
                    && element.kind != Kind.QUERY_LIST && (element.readOnly || element.readOnlyDeclared || element.selectionVariant != null))
                throw error(element.id, "readOnly/selectionVariant do not apply to " + element.kind.name().toLowerCase(Locale.ROOT) + ": " + element.id);
            if (element.kind == Kind.LIST) {
                if (element.selectionVariant != null)
                    throw error(element.id, "Use setVariant for embedded list: " + element.id);
                try { embeddedList(element).filtersFor(metadata.getEntityClass()); }
                catch (RuntimeException failure) {
                    throw error(element.id, failure.getMessage(), failure);
                }
            }
            if (element.kind == Kind.QUERY_LIST) {
                if (element.selectionVariant != null)
                    throw error(element.id, "Use setVariant for query list: " + element.id);
                queryListNode(element).sourceTypes(metadata.getEntityClass());
            }
            if (element.editorFactory != null) {
                if (element.kind != Kind.FIELD || element.id.contains("."))
                    throw error(element.id, "Custom editor requires a direct field: " + element.id);
                if (element.selectionVariant != null)
                    throw error(element.id, "Custom editor owns its selection factory/variant: " + element.id);
            }
        });

        for (Element split : explicitSplits) {
            for (String suffix : paneSuffixes(split.splitOrientation)) {
                String derived = split.id + ":" + suffix;
                if (ids.contains(derived) || !derivedPaneIds.add(derived)) {
                    throw error(derived, "Element id collides with split pane address '" + derived + "'");
                }
            }
        }

        prepareRelations();
        var inputs = new LinkedHashMap<String, Element>();
        walk(roots, element -> { if (element.kind == Kind.FIELD) inputs.put(element.id, element); });
        walk(roots, element -> {
            if (element.kind != Kind.LIST && element.kind != Kind.QUERY_LIST) return;
            for (SelectionValue value : element.listFilters.values()) {
                if (value instanceof SelectionValue.FieldValue field) {
                    try { requireSource(field.path(), inputs); }
                    catch (RuntimeException failure) {
                        throw error(element.id, failure.getMessage(), failure);
                    }
                    if (!element.readPaths.contains(field.path())) element.readPaths.add(field.path());
                }
            }
        });

        // Explicitly hidden fields stay bound; explicit remove acknowledges the omission.
        for (FieldMetadataInfo field : formFields ? metadata.getFormFields() : java.util.List.<FieldMetadataInfo>of()) {
            if (field.isRequired() && !fields.contains(field.getName()) && !acknowledged.contains(field.getName()))
                org.slf4j.LoggerFactory.getLogger(Layout.class).warn("Required field '{}' omitted from {}",
                    field.getName(), source);
        }
        return new ItemFormLayout(nodes(roots));
    }

    /** Validate bindings after remainingFields/adjust and derive the selected source's read needs. */
    private void prepareRelations() {
        var inputs = new LinkedHashMap<String, Element>();
        walk(roots, element -> { if (element.kind == Kind.FIELD) inputs.put(element.id, element); });
        walk(roots, element -> {
            if (element.selectionFilters.isEmpty() && element.fillFrom == null) return;
            if (element.kind != Kind.FIELD || metadata.getFieldByName(element.id) == null)
                throw error(element.id, "Related properties require a direct field: " + element.id);
            var target = metadata.getFieldByName(element.id);
            for (var filter : element.selectionFilters.entrySet()) {
                if (!target.hasLookup()) throw error(element.id, "Selection filter requires a reference: " + element.id);
                Class<?> expected = ColumnPath.resolve(target.getLookupEntity(), filter.getKey()).getJavaType();
                if (!element.lookupPaths.contains(filter.getKey())) element.lookupPaths.add(filter.getKey());
                switch (filter.getValue()) {
                    case SelectionValue.Constant constant -> {
                        if (constant.value() instanceof Collection<?> values)
                            values.forEach(value -> requireCompatible(expected, value == null ? null : value.getClass(), element.id));
                        else requireCompatible(expected, constant.value() == null ? null : constant.value().getClass(), element.id);
                    }
                    case SelectionValue.Self self -> requireCompatible(expected, metadata.getEntityClass(), element.id);
                    case SelectionValue.FieldValue value -> requireCompatible(expected,
                        requireSource(value.path(), inputs).getJavaType(), element.id);
                }
            }
            if (element.fillFrom != null) {
                var path = requireSource(element.fillFrom, inputs);
                requireCompatible(target.getJavaType(), path.getJavaType(), element.id, false);
            }
        });
    }

    private ColumnPath requireSource(String path, Map<String, Element> inputs) {
        if (path == null || path.isBlank()) throw error("relation", "Blank related source path");
        String root = path.split("\\.", 2)[0];
        var sourceElement = inputs.get(root);
        if (sourceElement == null || root.contains(".")) throw error(path, "Related source is not bound: " + path);
        ColumnPath resolved = ColumnPath.resolve(metadata.getEntityClass(), path);
        if (path.contains(".")) {
            var field = metadata.getFieldByName(root);
            String tail = path.substring(path.indexOf('.') + 1);
            if (field != null && field.hasLookup() && !sourceElement.lookupPaths.contains(tail)) {
                sourceElement.lookupPaths.add(tail);
            }
        }
        return resolved;
    }

    private static void requireCompatible(Class<?> expected, Class<?> actual, String field) {
        requireCompatible(expected, actual, field, true);
    }

    private static void requireCompatible(Class<?> expected, Class<?> actual, String field, boolean numericComparison) {
        if (actual == null) return;
        expected = org.springframework.util.ClassUtils.resolvePrimitiveIfNecessary(expected);
        actual = org.springframework.util.ClassUtils.resolvePrimitiveIfNecessary(actual);
        if (!expected.isAssignableFrom(actual)
                && !(numericComparison && Number.class.isAssignableFrom(expected) && Number.class.isAssignableFrom(actual)))
            throw new IllegalArgumentException("Related value type " + actual.getName() + " does not match "
                + expected.getName() + " for " + field);
    }

    private void requireField(String name) {
        if (metadata.getFieldByName(name) == null) throw error(name, "Unknown field '" + name + "'");
    }

    private void requirePath(String path) { ColumnPath.resolve(metadata.getEntityClass(), path); }

    private void validateSplitPosition(String id, int percent) {
        if (percent < SplitNode.MIN_POSITION || percent > SplitNode.MAX_POSITION) {
            throw error(id, "Split position must be between " + SplitNode.MIN_POSITION + " and "
                    + SplitNode.MAX_POSITION + " inclusive, got " + percent);
        }
    }

    private IllegalArgumentException error(String nodeId, String reason) {
        return new IllegalArgumentException(source + " [" + nodeId + "]: " + reason);
    }

    private IllegalArgumentException error(String nodeId, String reason, Throwable cause) {
        return new IllegalArgumentException(source + " [" + nodeId + "]: " + reason, cause);
    }

    private List<LayoutNode> nodes(List<Element> elements) {
        return elements.stream().map(this::node).toList();
    }

    private LayoutNode node(Element element) {
        LayoutNode content = switch (element.kind) {
            case FIELD -> new FieldNode(element.id, element.label);
            case EXTERNAL -> new ExternalNode(element.external, element.label);
            case DISPLAY -> {
                var path = element.formatter == null ? ColumnPath.resolve(metadata.getEntityClass(), element.id) : null;
                yield new DisplayNode(element.id, element.label != null ? element.label : path == null ? element.id : path.getLabel(),
                        element.formatter != null ? element.formatter : value ->
                                org.ipro.form.FieldRenderer.forType(path.getResolvedType()).apply(path.getValue(value)));
            }
            case CUSTOM -> element.previewSafe ? CustomNode.forPreview(element.factory) : new CustomNode(element.factory);
            case PANEL -> new PanelNode(null, element.title, nodes(element.children));
            case HORIZONTAL -> new GroupNode(null, element.title, GroupOrientation.HORIZONTAL,
                    element.horizontalMode, nodes(element.children));
            case VERTICAL -> new GroupNode(null, element.title, GroupOrientation.VERTICAL,
                    null, nodes(element.children));
            case DOCK -> new DockNode(null, nodes(element.dockTop),
                    node(element.dockMain.getFirst()), nodes(element.dockBottom));
            case SPLIT -> new SplitNode(null, element.title, element.splitOrientation,
                    element.splitPosition, element.height, nodes(element.firstPane), nodes(element.secondPane));
            case SECTION -> new SectionNode(element.rowClass);
            case LIST -> embeddedList(element);
            case QUERY_LIST -> queryListNode(element);
            case TABS -> new TabSheetNode(element.children.stream().map(tab ->
                    new TabDefinition(tab.id, tab.title == null ? tab.id : tab.title, nodes(tab.children), tab.visible, tab.width)).toList());
            case TAB, REMAINING, FIELDS -> throw error(element.id, "Unexpected element: " + element.id);
        };
        var readPaths = new ArrayList<>(element.readPaths);
        if (element.kind == Kind.DISPLAY && element.formatter == null) readPaths.add(element.id);
        return new ElementNode(element.id, content, element.visible, element.readOnly, element.width,
                element.selectionVariant, element.lookupPaths, readPaths,
                new FieldRelations(element.selectionFilters, element.clearInvalidSelection, element.fillFrom,
                        element.fillOnlyIfEmpty, element.allowEmptySelectionSource),
                element.editorFactory, element.syntheticId);
    }

    private EmbeddedListNode embeddedList(Element element) {
        return new EmbeddedListNode(element.listEntity, element.listVariant, element.listFilters,
                element.listCommands, element.gridOnly);
    }

    private QueryListNode queryListNode(Element element) {
        return new QueryListNode(element.queryKey, element.listVariant, element.listFilters, element.gridOnly);
    }

    private static List<List<Element>> childLists(Element element) {
        return switch (element.kind) {
            case DOCK -> List.of(element.dockTop, element.dockMain, element.dockBottom);
            case SPLIT -> List.of(element.firstPane, element.secondPane);
            default -> List.of(element.children);
        };
    }

    private static List<String> paneSuffixes(GroupOrientation orientation) {
        return orientation == GroupOrientation.HORIZONTAL ? List.of("left", "right") : List.of("top", "bottom");
    }

    private static void walk(List<Element> elements, java.util.function.Consumer<Element> action) {
        walk(elements, action, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static void walk(List<Element> elements, java.util.function.Consumer<Element> action, Set<Element> visited) {
        for (Element element : elements) {
            if (!visited.add(element)) throw new IllegalArgumentException("Cyclic or reused element: " + element.id);
            action.accept(element);
            for (List<Element> list : childLists(element)) {
                walk(list, action, visited);
            }
        }
    }

    private List<Element> parentOf(Element target) {
        if (roots.contains(target)) return roots;
        var parents = new ArrayList<List<Element>>();
        walk(roots, element -> {
            for (List<Element> list : childLists(element)) {
                if (list.contains(target)) parents.add(list);
            }
        });
        if (parents.size() != 1) throw error(target.id, "Element is not in this layout: " + target.id);
        return parents.getFirst();
    }

    private Element parentElementOrNull(Element target) {
        if (roots.contains(target)) return null;
        var result = new ArrayList<Element>();
        walk(roots, element -> {
            for (List<Element> list : childLists(element)) {
                if (list.contains(target)) result.add(element);
            }
        });
        if (result.size() != 1) throw error(target.id, "Missing parent of " + target.id);
        return result.getFirst();
    }

    private record PaneTarget(Element split, List<Element> pane) { }

    private PaneTarget findPaneTarget(String address) {
        int colon = address.lastIndexOf(':');
        if (colon <= 0 || colon == address.length() - 1) {
            return null;
        }
        String splitId = address.substring(0, colon);
        String suffix = address.substring(colon + 1);
        SplitNode.PaneRole role = SplitNode.PaneRole.forSuffix(suffix);
        if (role == null) {
            return null;
        }
        var matches = new ArrayList<Element>();
        walk(roots, element -> {
            if (element.kind == Kind.SPLIT && !element.syntheticId && element.id.equals(splitId)) {
                matches.add(element);
            }
        });
        if (matches.size() != 1) {
            return null;
        }
        Element split = matches.getFirst();
        if (role.orientation() != split.splitOrientation) {
            String allowed = split.splitOrientation == GroupOrientation.HORIZONTAL ? ":left or :right" : ":top or :bottom";
            throw error(address, "Pane '" + suffix + "' does not match " + split.splitOrientation.name().toLowerCase(Locale.ROOT)
                    + " split '" + split.id + "'; use " + split.id + allowed);
        }
        return new PaneTarget(split, role.isFirst() ? split.firstPane : split.secondPane);
    }

    private enum Kind {
        FIELD, FIELDS, EXTERNAL, DISPLAY, CUSTOM, PANEL, HORIZONTAL, VERTICAL, DOCK, SPLIT,
        TABS, TAB, SECTION, REMAINING, LIST, QUERY_LIST
    }

    public final class Element {
        private final Kind kind;
        private final String id;
        private final boolean syntheticId;
        private final List<Element> children = new ArrayList<>();
        private final List<Element> dockTop = new ArrayList<>();
        private final List<Element> dockMain = new ArrayList<>();
        private final List<Element> dockBottom = new ArrayList<>();
        private final List<Element> firstPane = new ArrayList<>();
        private final List<Element> secondPane = new ArrayList<>();
        private boolean topDeclared, mainDeclared, bottomDeclared;
        private boolean firstPaneDeclared, secondPaneDeclared;
        private GroupNode.HorizontalMode horizontalMode;
        private GroupOrientation splitOrientation;
        private int splitPosition;
        private String height;
        private final List<String> fieldNames = new ArrayList<>();
        private final Set<String> excluded = new HashSet<>();
        private String label, title, width, selectionVariant;
        private final List<String> lookupPaths = new ArrayList<>(), readPaths = new ArrayList<>();
        private final Map<String, SelectionValue> selectionFilters = new LinkedHashMap<>();
        private boolean clearInvalidSelection = true, fillOnlyIfEmpty, allowEmptySelectionSource = true;
        private String fillFrom;
        private boolean visible = true, readOnly, readOnlyDeclared, previewSafe, gridOnly;
        private Supplier<? extends Component> factory;
        private Supplier<? extends Component> editorFactory;
        private Function<Object, String> formatter;
        private org.ipro.form.builder.External<?, ?, ?> external;
        private Class<? extends IdentifiableEntity<Long>> rowClass;
        private Class<? extends IdentifiableEntity<Long>> listEntity;
        private String listVariant;
        private String queryKey;
        private final Map<String, SelectionValue> listFilters = new LinkedHashMap<>();
        private org.ipro.form.builder.ListCommandLayout listCommands = org.ipro.form.builder.ListCommandLayout.builder().build();

        private Element(Kind kind, String id, boolean syntheticId) {
            this.kind = kind;
            this.syntheticId = syntheticId;
            if (id == null || id.isBlank()) throw error("id", "Element id must not be blank");
            this.id = id;
        }

        private Layout owner() { return Layout.this; }

        private void rejectFieldsPlaceholder(String operation) {
            if (kind == Kind.FIELDS) {
                throw error(id, "Cannot call " + operation + " on fields(...) placeholder; use field(name) or adjust(...)");
            }
        }

        public Element add(Element... values) {
            rejectFieldsPlaceholder("add");
            if (kind == Kind.DOCK) {
                throw error(id, "Use top(...), main(...), bottom(...) on dock instead of add(...)");
            }
            if (kind == Kind.SPLIT) {
                String expected = splitOrientation == GroupOrientation.HORIZONTAL ? "left(...)/right(...)" : "top(...)/bottom(...)";
                throw error(id, "Use " + expected + " on split instead of add(...)");
            }
            if (kind != Kind.PANEL && kind != Kind.TABS && kind != Kind.TAB
                    && kind != Kind.HORIZONTAL && kind != Kind.VERTICAL) {
                throw error(id, "Element cannot contain children: " + id);
            }
            if (values != null) {
                for (Element value : values) {
                    if (value == null) throw error(id, "Child element must not be null");
                    children.add(value);
                }
            }
            return this;
        }

        public Element compact() {
            rejectFieldsPlaceholder("compact");
            if (kind != Kind.HORIZONTAL) {
                throw error(id, "compact() applies only to horizontal groups");
            }
            horizontalMode = GroupNode.HorizontalMode.COMPACT;
            return this;
        }

        public Element fill() {
            rejectFieldsPlaceholder("fill");
            if (kind != Kind.HORIZONTAL) {
                throw error(id, "fill() applies only to horizontal groups");
            }
            horizontalMode = GroupNode.HorizontalMode.FILL;
            return this;
        }

        public Element top(Element... elements) {
            rejectFieldsPlaceholder("top");
            if (kind == Kind.DOCK) {
                if (topDeclared) throw error(id, "dock.top(...) may be called only once");
                requireNonEmptyArea("top", elements);
                topDeclared = true;
                Collections.addAll(dockTop, elements);
                return this;
            }
            if (kind == Kind.SPLIT) {
                if (splitOrientation != GroupOrientation.VERTICAL) {
                    throw error(id, "top(...) applies to verticalSplit; use left(...)/right(...) for horizontalSplit");
                }
                if (firstPaneDeclared) throw error(id, "verticalSplit.top(...) may be called only once");
                requireNonEmptyArea("top", elements);
                firstPaneDeclared = true;
                Collections.addAll(firstPane, elements);
                return this;
            }
            throw error(id, "top(...) applies only to dock or verticalSplit");
        }

        public Element main(Element element) {
            rejectFieldsPlaceholder("main");
            if (kind != Kind.DOCK) {
                throw error(id, "main(...) applies only to dock");
            }
            if (mainDeclared) {
                throw error(id, "dock.main(...) may be called only once");
            }
            if (element == null) {
                throw error(id, "dock.main(...) requires a non-null element");
            }
            mainDeclared = true;
            dockMain.add(element);
            return this;
        }

        public Element bottom(Element... elements) {
            rejectFieldsPlaceholder("bottom");
            if (kind == Kind.DOCK) {
                if (bottomDeclared) throw error(id, "dock.bottom(...) may be called only once");
                requireNonEmptyArea("bottom", elements);
                bottomDeclared = true;
                Collections.addAll(dockBottom, elements);
                return this;
            }
            if (kind == Kind.SPLIT) {
                if (splitOrientation != GroupOrientation.VERTICAL) {
                    throw error(id, "bottom(...) applies to verticalSplit; use left(...)/right(...) for horizontalSplit");
                }
                if (secondPaneDeclared) throw error(id, "verticalSplit.bottom(...) may be called only once");
                requireNonEmptyArea("bottom", elements);
                secondPaneDeclared = true;
                Collections.addAll(secondPane, elements);
                return this;
            }
            throw error(id, "bottom(...) applies only to dock or verticalSplit");
        }

        public Element left(Element... elements) {
            rejectFieldsPlaceholder("left");
            if (kind != Kind.SPLIT) {
                throw error(id, "left(...) applies only to horizontalSplit");
            }
            if (splitOrientation != GroupOrientation.HORIZONTAL) {
                throw error(id, "left(...) applies to horizontalSplit; use top(...)/bottom(...) for verticalSplit");
            }
            if (firstPaneDeclared) {
                throw error(id, "horizontalSplit.left(...) may be called only once");
            }
            requireNonEmptyArea("left", elements);
            firstPaneDeclared = true;
            Collections.addAll(firstPane, elements);
            return this;
        }

        public Element right(Element... elements) {
            rejectFieldsPlaceholder("right");
            if (kind != Kind.SPLIT) {
                throw error(id, "right(...) applies only to horizontalSplit");
            }
            if (splitOrientation != GroupOrientation.HORIZONTAL) {
                throw error(id, "right(...) applies to horizontalSplit; use top(...)/bottom(...) for verticalSplit");
            }
            if (secondPaneDeclared) {
                throw error(id, "horizontalSplit.right(...) may be called only once");
            }
            requireNonEmptyArea("right", elements);
            secondPaneDeclared = true;
            Collections.addAll(secondPane, elements);
            return this;
        }

        public Element setPosition(int percent) {
            rejectFieldsPlaceholder("setPosition");
            if (kind != Kind.SPLIT) {
                throw error(id, "setPosition(...) applies only to splits");
            }
            validateSplitPosition(id, percent);
            splitPosition = percent;
            return this;
        }

        public Element setHeight(String value) {
            rejectFieldsPlaceholder("setHeight");
            if (kind != Kind.SPLIT) {
                throw error(id, "setHeight(...) applies only to splits");
            }
            if (value == null || value.isBlank()) {
                throw error(id, "Split height must not be blank");
            }
            height = value;
            return this;
        }

        public Element gridOnly() {
            rejectFieldsPlaceholder("gridOnly");
            if (kind != Kind.LIST && kind != Kind.QUERY_LIST) {
                throw error(id, "gridOnly() applies only to list() and queryList()");
            }
            gridOnly = true;
            return this;
        }

        private void requireNonEmptyArea(String area, Element... elements) {
            if (elements == null || elements.length == 0) {
                throw error(id, area + "(...) requires at least one element");
            }
            for (Element element : elements) {
                if (element == null) {
                    throw error(id, area + "(...) element must not be null");
                }
            }
        }

        public Element setLabel(String value) { rejectFieldsPlaceholder("setLabel"); label = value; return this; }
        public Element setTitle(String value) { rejectFieldsPlaceholder("setTitle"); title = value; return this; }
        public Element setVisible(boolean value) { rejectFieldsPlaceholder("setVisible"); visible = value; return this; }

        /** Opt in only for a custom factory that uses local, side-effect-free preview data. */
        public Element setPreviewSafe(boolean value) {
            rejectFieldsPlaceholder("setPreviewSafe");
            if (kind != Kind.CUSTOM) throw error(id, "Preview safety applies to custom blocks: " + id);
            previewSafe = value;
            return this;
        }

        public Element setReadOnly(boolean value) {
            rejectFieldsPlaceholder("setReadOnly");
            if (kind == Kind.HORIZONTAL || kind == Kind.VERTICAL || kind == Kind.DOCK
                    || kind == Kind.SPLIT || kind == Kind.PANEL) {
                throw error(id, "Group/container setReadOnly is not supported; set readOnly on individual fields, external editors, lists, sections or the whole form");
            }
            readOnly = value;
            readOnlyDeclared = true;
            return this;
        }

        public Element setWidth(String value) { rejectFieldsPlaceholder("setWidth"); width = value; return this; }
        public Element setSelectionVariant(String value) { rejectFieldsPlaceholder("setSelectionVariant"); selectionVariant = value; return this; }

        public Element setVariant(String value) {
            rejectFieldsPlaceholder("setVariant");
            if (kind != Kind.LIST && kind != Kind.QUERY_LIST) throw error(id, "Variant requires a list: " + id);
            if (value != null && value.isBlank()) throw error(id, "Blank embedded list variant: " + id);
            listVariant = value;
            return this;
        }

        public Element setFilter(String path, Object value) {
            rejectFieldsPlaceholder("setFilter");
            requireList();
            if (path == null || path.isBlank()) throw error(id, "Blank embedded list filter: " + id);
            listFilters.put(path, value instanceof SelectionValue parameter ? parameter : new SelectionValue.Constant(value));
            return this;
        }

        public Element setParameter(String name, Object value) {
            rejectFieldsPlaceholder("setParameter");
            if (kind != Kind.QUERY_LIST) throw error(id, "Parameters require a query list: " + id);
            if (name == null || name.isBlank()) throw error(id, "Blank query parameter");
            listFilters.put(name, value instanceof SelectionValue binding ? binding : new SelectionValue.Constant(value));
            return this;
        }

        public Element commands(java.util.function.Consumer<org.ipro.form.builder.ListCommandLayout.Builder> configuration) {
            rejectFieldsPlaceholder("commands");
            requireList();
            var builder = org.ipro.form.builder.ListCommandLayout.builder();
            Objects.requireNonNull(configuration).accept(builder);
            listCommands = builder.build().overlayOn(listCommands);
            return this;
        }

        private void requireList() {
            if (kind != Kind.LIST) throw error(id, "Embedded list property requires a list: " + id);
        }

        /** A fresh HasValue editor per opening. Its value type is the metadata field's model type. */
        public <C extends Component & com.vaadin.flow.component.HasValue<?, ?>> Element setEditor(Supplier<C> factory) {
            rejectFieldsPlaceholder("setEditor");
            editorFactory = Objects.requireNonNull(factory);
            return this;
        }

        /** Paths relative to the selected value; used by both lookup channels and when opening a saved row. */
        public Element setLookupPaths(String... paths) {
            rejectFieldsPlaceholder("setLookupPaths");
            lookupPaths.clear();
            lookupPaths.addAll(List.of(paths));
            return this;
        }

        /** Explicit input paths for a formatter/custom element, relative to the edited entity. */
        public Element dependsOn(String... paths) {
            rejectFieldsPlaceholder("dependsOn");
            readPaths.addAll(List.of(paths));
            return this;
        }

        public Element setSelectionFilter(String path, Object value) {
            rejectFieldsPlaceholder("setSelectionFilter");
            if (path == null || path.isBlank()) throw error(id, "Blank selection path");
            selectionFilters.put(path, value instanceof SelectionValue parameter ? parameter : new SelectionValue.Constant(value));
            return this;
        }

        public Element setClearInvalidSelection(boolean value) { rejectFieldsPlaceholder("setClearInvalidSelection"); clearInvalidSelection = value; return this; }

        /** False turns a missing source into an empty choice set; true keeps the default unrestricted choice. */
        public Element setAllowEmptySelectionSource(boolean value) { rejectFieldsPlaceholder("setAllowEmptySelectionSource"); allowEmptySelectionSource = value; return this; }

        public Element setFillFrom(String path) { rejectFieldsPlaceholder("setFillFrom"); fillFrom = path; return this; }
        public Element setFillOnlyIfEmpty(boolean value) { rejectFieldsPlaceholder("setFillOnlyIfEmpty"); fillOnlyIfEmpty = value; return this; }

        public Element except(String... names) {
            rejectFieldsPlaceholder("except");
            if (kind != Kind.REMAINING) throw error(id, "except applies to remainingFields");
            excluded.addAll(Arrays.asList(names));
            return this;
        }

        public void remove() {
            rejectFieldsPlaceholder("remove");
            walk(List.of(this), element -> { if (element.kind == Kind.FIELD) acknowledged.add(element.id); });
            parentOf(this).remove(this);
        }

        public Element placeFirst() {
            rejectFieldsPlaceholder("placeFirst");
            var parent = parentOf(this);
            parent.remove(this);
            parent.addFirst(this);
            return this;
        }

        public Element placeAfter(String anchor) { return placeRelative(anchor, 1); }
        public Element placeBefore(String anchor) { return placeRelative(anchor, 0); }

        private Element placeRelative(String anchor, int offset) {
            rejectFieldsPlaceholder(offset == 0 ? "placeBefore" : "placeAfter");
            Element other = element(anchor);
            if (other == this || contains(other)) throw error(id, "Cyclic placement: " + id);
            Element otherParent = parentElementOrNull(other);
            var target = parentOf(other);
            if (otherParent != null && otherParent.kind == Kind.DOCK && target == otherParent.dockMain) {
                throw error(anchor, "Cannot insert siblings into dock.main '" + otherParent.id + "'; wrap multiple elements in vertical(...)");
            }
            parentOf(this).remove(this);
            target.add(target.indexOf(other) + offset, this);
            return this;
        }

        private boolean contains(Element candidate) {
            var found = new boolean[1];
            for (List<Element> list : childLists(this)) {
                walk(list, child -> { if (child == candidate) found[0] = true; });
            }
            return found[0];
        }

        public Element placeInto(String container) {
            rejectFieldsPlaceholder("placeInto");
            if (container == null || container.isBlank()) {
                throw error(id, "Target container id must not be blank");
            }
            PaneTarget paneTarget = findPaneTarget(container);
            if (paneTarget != null) {
                if (paneTarget.split() == this || contains(paneTarget.split())) {
                    throw error(id, "Cyclic placement: " + id);
                }
                parentOf(this).remove(this);
                paneTarget.pane().add(this);
                return this;
            }
            Element target = element(container);
            if (target == this || contains(target)) throw error(id, "Cyclic placement: " + id);
            if (target.kind == Kind.SPLIT) {
                String hint = target.splitOrientation == GroupOrientation.HORIZONTAL
                        ? target.id + ":left or " + target.id + ":right"
                        : target.id + ":top or " + target.id + ":bottom";
                throw error(container, "Cannot place directly into split '" + container + "'; use " + hint);
            }
            if (target.kind != Kind.PANEL && target.kind != Kind.TAB
                    && target.kind != Kind.HORIZONTAL && target.kind != Kind.VERTICAL) {
                throw error(container, "Target is not a container: " + container);
            }
            parentOf(this).remove(this);
            target.children.add(this);
            return this;
        }
    }

    public Element addField(String name) { Element element = field(name); roots.add(element); return element; }
    public Element addDisplay(String path) { Element element = display(path); roots.add(element); return element; }
    public Element addCustom(String id, Supplier<? extends Component> factory) {
        Element element = custom(id, factory); roots.add(element); return element;
    }
    public Element addList(String id, Class<? extends IdentifiableEntity<Long>> entityClass) {
        Element element = list(id, entityClass); roots.add(element); return element;
    }
    public Element addQueryList(String id, String key) {
        Element element = queryList(id, key); roots.add(element); return element;
    }
    public Element addTab(String tabs, String id) { Element element = tab(id); element(tabs).add(element); return element; }
}
