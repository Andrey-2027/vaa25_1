package org.ipro.query.ui.parameters;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.textfield.BigDecimalField;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.renderer.ComponentRenderer;
import org.ipro.query.model.*;
import org.ipro.query.ui.fixture.EmptyEntitySelection;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class QueryParametersEditorTest {
    private static Stream<Component> all(Component component) {
        return Stream.concat(Stream.of(component), component.getChildren().flatMap(QueryParametersEditorTest::all));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Component cell(QueryParametersEditor editor, int row, int column) {
        Grid grid = (Grid) editor.getComponentAt(0);
        Object item = grid.getListDataView().getItems().toList().get(row);
        return ((ComponentRenderer<Component, Object>) ((Grid.Column) grid.getColumns().get(column)).getRenderer())
                .createComponent(item);
    }

    private static QueryParametersEditor editor(String... names) {
        var editor = new QueryParametersEditor(new EmptyEntitySelection(), name -> name, () -> { });
        editor.refresh(List.of(), List.of(names), false, name -> null);
        return editor;
    }

    @Test @SuppressWarnings("unchecked")
    void authorCanSetCaptionTypeRequiredAndAnExactDecimalDefault() {
        var editor = editor("amount");
        ((TextField) cell(editor, 0, 1)).setValue("Количество");
        var type = (ComboBox<QueryScalarType>) all(cell(editor, 0, 2)).filter(ComboBox.class::isInstance).toList().get(1);
        type.setValue(QueryScalarType.DECIMAL);
        ((Checkbox) cell(editor, 0, 5)).setValue(true);
        var value = all(cell(editor, 0, 4)).filter(BigDecimalField.class::isInstance).map(BigDecimalField.class::cast)
                .findFirst().orElseThrow();
        value.setValue(new BigDecimal("1234567890.1234567890123456789"));
        assertThat(editor.parameters()).singleElement().satisfies(parameter -> {
            assertThat(parameter.caption()).isEqualTo("Количество");
            assertThat(parameter.scalarType()).isEqualTo(QueryScalarType.DECIMAL);
            assertThat(parameter.required()).isTrue();
            assertThat(parameter.defaultValue()).isEqualTo("1234567890.1234567890123456789");
        });
        assertThat(editor.problems()).isEmpty();
    }

    @Test @SuppressWarnings("unchecked")
    void referenceRequiresAClassAndStoresTheChosenEntityType() {
        var editor = editor("workshop");
        editor.setEntityTypes(Map.of(String.class.getName(), "Цеха"));
        var kind = (ComboBox<QueryParameterKind>) all(cell(editor, 0, 2)).filter(ComboBox.class::isInstance).findFirst().orElseThrow();
        kind.setValue(QueryParameterKind.ENTITY);
        assertThat(editor.problems()).singleElement().asString().contains("сущность ссылки");
        var entity = (ComboBox<String>) all(cell(editor, 0, 2)).filter(ComboBox.class::isInstance).toList().get(1);
        entity.setValue(String.class.getName());
        assertThat(editor.parameters()).singleElement().satisfies(parameter -> {
            assertThat(parameter.kind()).isEqualTo(QueryParameterKind.ENTITY);
            assertThat(parameter.entityClass()).isEqualTo(String.class.getName());
            assertThat(parameter.valueSource()).isEqualTo(QueryValueSource.FORM);
        });
        assertThat(editor.problems()).isEmpty();
    }

    @Test @SuppressWarnings("unchecked")
    void aFromToPairCanBecomeOneRangeWithoutLeavingDuplicateBindings() {
        var editor = editor("periodFrom", "periodTo", "code");
        var original = editor.parameters();
        var kind = (ComboBox<QueryParameterKind>) all(cell(editor, 0, 2)).filter(ComboBox.class::isInstance).findFirst().orElseThrow();
        kind.setValue(QueryParameterKind.RANGE);
        assertThat(editor.parameters()).extracting(QueryParameter::name).containsExactly("period", "code");
        assertThat(editor.parameters().getFirst().scalarType()).isEqualTo(QueryScalarType.DATE);
        editor.refresh(original, List.of("periodFrom", "periodTo", "code"), false, name -> null);
        assertThat(editor.parameters()).hasSize(2);
    }

    @Test @SuppressWarnings("unchecked")
    void readOnlyDefinitionsDisableEveryAuthorControl() {
        var editor = editor("code"); editor.setReadOnly(true);
        assertThat(((TextField) cell(editor, 0, 1)).isEnabled()).isFalse();
        assertThat(((Checkbox) cell(editor, 0, 5)).isEnabled()).isFalse();
        all(cell(editor, 0, 2)).filter(ComboBox.class::isInstance).map(ComboBox.class::cast)
                .forEach(control -> assertThat(control.isEnabled()).isFalse());
    }
}
