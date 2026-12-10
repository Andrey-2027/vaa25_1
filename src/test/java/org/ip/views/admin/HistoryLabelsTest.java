package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.Set;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.EntityType;
import jakarta.persistence.metamodel.Metamodel;
import org.ip.model.Nomenclature;
import org.ip.model.PrdSpec;
import org.ip.model.PrdSpecMtr;
import org.junit.jupiter.api.Test;

class HistoryLabelsTest {
    @Test void declaredRussianLabelsKeepTechnicalKeysAndSectionPaths(){
        var factory=mock(EntityManagerFactory.class);var metamodel=mock(Metamodel.class);when(factory.getMetamodel()).thenReturn(metamodel);
        var types=Set.of(type(Nomenclature.class),type(PrdSpec.class),type(PrdSpecMtr.class),type(org.ip.model.PrdSpecOper.class),type(org.ip.model.NomAttributeValue.class));
        when(metamodel.getEntities()).thenReturn(types);
        var labels=HistoryLabels.from(factory);
        assertThat(labels.entity("Nomenclature")).containsIgnoringCase("номенклатур");
        assertThat(labels.matchingEntities("номенклатур")).contains("Nomenclature");
        assertThat(labels.fields("PrdSpec").keySet()).anyMatch(path->path.startsWith("PrdSpecMtr."));
        assertThat(labels.entity("RemovedLegacyClass")).isEqualTo("RemovedLegacyClass");
        assertThat(labels.field("Nomenclature","unknown")).isEqualTo("unknown");
        assertThat(labels.section("PrdSpec","PrdSpecMtr")).isEqualTo(PrdSpecMtr.class.getAnnotation(org.ipro.metadata.annotation.TableSectionMetadata.class).title());
        assertThat(labels.section("PrdSpec","PrdSpecOper")).containsIgnoringCase("операц");
        assertThat(labels.section("Nomenclature","NomAttributeValue")).containsIgnoringCase("атрибут");
        assertThat(labels.section("Nomenclature","RemovedSection")).isEqualTo("RemovedSection");
        assertThat(labels.section("OtherParent","NomAttributeValue")).isEqualTo("NomAttributeValue");
        verify(factory).getMetamodel();verifyNoMoreInteractions(factory);
    }
    private static EntityType<?> type(Class<?> type){
        var entity=mock(EntityType.class);doReturn(type).when(entity).getJavaType();when(entity.getName()).thenReturn(type.getSimpleName());return entity;
    }
}
