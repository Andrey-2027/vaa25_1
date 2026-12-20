package org.ip.lg00;

import org.ip.model.Workshop;
import org.ipro.form.builder.FormFor;
import org.ipro.form.builtin.ItemForm;

/** Only the comparison classpath sees this variant. Default WorkshopItemForm is untouched. */
@FormFor(value = Workshop.class, variant = SimpleWorkshopForm.VARIANT)
public class SimpleWorkshopForm extends ItemForm<Workshop> {
    static final String VARIANT = "lg00-simple";
}
