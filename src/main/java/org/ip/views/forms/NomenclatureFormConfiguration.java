package org.ip.views.forms;

import org.ip.model.Nomenclature;
import org.ipro.metadata.annotation.FormConfigurationFor;
import org.ipro.metadata.annotation.SelectionColumns;
import org.springframework.context.annotation.Configuration;

/** Явные колонки выбора сохраняются независимо от декларации карточки. */
@Configuration(proxyBeanMethods = false)
@FormConfigurationFor(Nomenclature.class)
@SelectionColumns({"code", "name", "typeNom"})
public class NomenclatureFormConfiguration {
}
