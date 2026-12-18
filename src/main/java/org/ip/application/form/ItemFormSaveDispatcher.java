package org.ip.application.form;

import org.ipro.crud.BaseService;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.crud.EntityServiceResolver;
import org.ipro.form.FormSaveHandler;
import org.ipro.form.FormSaveResult;
import org.ipro.form.ItemFormSaveHandler;
import org.ipro.form.ItemFormSaveHandlerRegistry;
import org.ipro.form.MetadataDrivenItemFormSaveAdapter;
import org.ipro.form.builtin.ItemForm;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Selects the save lifecycle for a form. Custom application handlers are resolved
 * through {@link ItemFormSaveHandlerRegistry}; if no override exists, every
 * standard entity uses the metadata-driven aggregate adapter. The dispatcher has
 * no knowledge of concrete application/domain types.
 *
 * <p>Implements {@link FormSaveHandler} (спецификация «Часть C.1»): исход
 * возвращается как {@link FormSaveResult}, исключения не подавляются — их
 * оборачивает {@code ItemForm.save()}. Форму/диалог этот обработчик не закрывает.</p>
 */
@Component
public class ItemFormSaveDispatcher implements FormSaveHandler<IdentifiableEntity<Long>> {

    private final ItemFormSaveHandlerRegistry handlerRegistry;
    private final MetadataDrivenItemFormSaveAdapter metadataDrivenAdapter;
    private final EntityServiceResolver serviceLocator;

    @Autowired
    public ItemFormSaveDispatcher(ItemFormSaveHandlerRegistry handlerRegistry,
                                  MetadataDrivenItemFormSaveAdapter metadataDrivenAdapter,
                                  EntityServiceResolver serviceLocator) {
        this.handlerRegistry = Objects.requireNonNull(
            handlerRegistry, "handlerRegistry must not be null");
        this.metadataDrivenAdapter = metadataDrivenAdapter;
        this.serviceLocator = Objects.requireNonNull(
            serviceLocator, "serviceLocator must not be null");
    }

    @Override
    public FormSaveResult<IdentifiableEntity<Long>> save(ItemForm<IdentifiableEntity<Long>> form) {
        Objects.requireNonNull(form, "form must not be null");
        if (form.isRecoveryRequired()) return form.save();
        FormSaveHandler.requireCommitBoundary();

        var customHandler = handlerRegistry.find(form.getEntityClass());
        if (customHandler.isPresent()) {
            // Registry resolution checked supports(form.getEntityClass()); the SPI
            // erases the handler's entity argument at this one capture boundary.
            @SuppressWarnings("unchecked")
            ItemFormSaveHandler<IdentifiableEntity<Long>> handler =
                (ItemFormSaveHandler<IdentifiableEntity<Long>>) customHandler.get();
            return handler.save(form);
        }

        if (metadataDrivenAdapter != null) {
            return metadataDrivenAdapter.save(form);
        }

        // Transitional hand-built fallback for callers that have not yet wired
        // the platform adapter. It is legal only for a header without sections;
        // attached sections must never return to the old two-phase save path.
        if (!form.attachedSectionClasses().isEmpty()) {
            throw new IllegalStateException(
                "Metadata-driven aggregate adapter is required for forms with attached sections");
        }

        BaseService<IdentifiableEntity<Long>, Long> service = serviceLocator.findService(form.getEntityClass());
        IdentifiableEntity<Long> saved = service.save(form.getEntity());
        return form.completeCommittedSave(saved, () -> form.applySavedState(() -> {
            form.applyPersistedEntity(saved);
            form.commitSnapshot();
        }));
    }
}
