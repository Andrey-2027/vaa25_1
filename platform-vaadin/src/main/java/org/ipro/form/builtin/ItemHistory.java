package org.ipro.form.builtin;

import java.lang.reflect.Field;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.ipro.data.PersistentIdentity;
import org.ipro.form.CommandPanel;
import org.ipro.form.FormCommand;
import org.ipro.form.action.ActionId;
import org.ipro.form.spi.RecordHistoryOpener;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;

/** Owns item.history; delegates display and policy to the application extension. */
final class ItemHistory<T extends IdentifiableEntity<Long>> {
    private final Class<T> entityClass;
    private final Supplier<T> currentEntity;
    private final Supplier<RecordHistoryOpener> openers;
    private final Consumer<String> notice;
    private final FormCommand command;

    ItemHistory(Class<T> entityClass, Supplier<T> currentEntity, CommandPanel commands,
                Supplier<RecordHistoryOpener> openers, Consumer<String> notice) {
        this.entityClass = entityClass;
        this.currentEntity = currentEntity;
        this.openers = openers;
        this.notice = notice;
        command = commands.addMenu(ActionId.of("item.history"), "История изменений", this::open);
        command.setVisible(false);
    }

    void update() {
        boolean visible = false;
        if (isAdmin()) {
            var opener = openers.get();
            visible = opener != null && opener.supports(historyType());
        }
        command.setVisible(visible);
    }

    private static boolean isAdmin() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && auth.getAuthorities().stream()
                .anyMatch(g -> "ROLE_ADMIN".equals(g.getAuthority()));
    }

    void open() {
        // Repeat the decision here: hiding a command is not server authorization.
        if (!isAdmin()) throw new AccessDeniedException("История изменений доступна только администратору.");
        var opener = openers.get();
        Class<?> type = historyType();
        if (opener == null || !opener.supports(type)) {
            notice.accept("История изменений для этого типа сейчас недоступна.");
            return;
        }
        final Long id;
        try {
            id = historyId(currentEntity.get());
        } catch (IllegalStateException failure) {
            notice.accept("Не удалось определить сохранённого владельца истории.");
            return;
        }
        if (id == null) {
            notice.accept("Сначала сохраните запись. История появляется после сохранения.");
            return;
        }
        if (id <= 0) {
            notice.accept("Не удалось определить сохранённую запись для истории.");
            return;
        }
        try {
            opener.open(type, id);
        } catch (AccessDeniedException denied) {
            notice.accept("Недостаточно прав для просмотра истории изменений.");
        } catch (RuntimeException failure) {
            notice.accept("Не удалось открыть историю изменений. Повторите попытку.");
        }
    }

    private Class<?> historyType() {
        var section = entityClass.getAnnotation(TableSectionMetadata.class);
        return section == null ? entityClass : section.parentEntity();
    }

    private Long historyId(T current) {
        var section = entityClass.getAnnotation(TableSectionMetadata.class);
        if (section == null) return PersistentIdentity.longId(current);
        if (current == null || !PersistentIdentity.isPropertyLoaded(current, section.parentField())) {
            throw new IllegalStateException("No loaded section owner");
        }
        // Read the mapped field, not an arbitrary getter which could trigger loading or binding.
        try {
            Field parentField = field(entityClass, section.parentField());
            if (!parentField.trySetAccessible()) throw new IllegalStateException("Owner field inaccessible");
            Object parent = parentField.get(current);
            if (parent == null || !section.parentEntity().isInstance(parent)) {
                throw new IllegalStateException("No section owner");
            }
            return PersistentIdentity.longId(parent);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot resolve section owner", failure);
        }
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> cursor = type; cursor != null; cursor = cursor.getSuperclass()) {
            try { return cursor.getDeclaredField(name); }
            catch (NoSuchFieldException missing) { /* search the mapped superclass */ }
        }
        throw new NoSuchFieldException(name);
    }

}
