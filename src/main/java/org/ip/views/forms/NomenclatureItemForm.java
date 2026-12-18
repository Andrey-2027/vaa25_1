package org.ip.views.forms;

import org.ip.model.Nomenclature;
import org.ip.service.NomSklAttributeService;
import org.ipro.crud.EntityLookup;
import org.ipro.form.builder.FormBehavior;
import org.ipro.form.builder.FormFor;
import org.ipro.form.builder.layout.ItemFormLayout;
import org.ipro.form.builder.layout.Layout;
import org.ipro.form.builtin.ItemForm;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.Objects;

/** Обычная шапка и независимый write-through блок настройки атрибутов КСУ. */
@FormFor(Nomenclature.class)
public class NomenclatureItemForm extends ItemForm<Nomenclature> {
    private final NomSklAttributeService bindings;
    private final EntityLookup lookup;
    private final boolean preview;
    private NomenclatureAttributesBlock attributes;

    @Autowired
    public NomenclatureItemForm(NomSklAttributeService bindings, EntityLookup lookup) {
        this(bindings, lookup, false);
    }

    private NomenclatureItemForm(NomSklAttributeService bindings, EntityLookup lookup, boolean preview) {
        this.preview = preview;
        this.bindings = preview ? null : Objects.requireNonNull(bindings);
        this.lookup = preview ? null : Objects.requireNonNull(lookup);
        if (preview) enablePreviewMode();
    }

    /** Тот же layout; безопасный режим выбран до создания любых редакторов/блоков. */
    public static NomenclatureItemForm preview() {
        return new NomenclatureItemForm(null, null, true);
    }

    @Override protected ItemFormLayout layout(Layout l) {
        return l.of(l.remainingFields(), l.custom("attributes", () -> {
            attributes = preview ? NomenclatureAttributesBlock.preview()
                : new NomenclatureAttributesBlock(bindings, lookup);
            return attributes;
        }).setPreviewSafe(true));
    }

    @Override protected void behavior(FormBehavior b) {
        lifecycle(b).onPrepare(opening -> opening.own(attributes::dispose));
        lifecycle(b).onState(state -> attributes.state(state));
    }
}
