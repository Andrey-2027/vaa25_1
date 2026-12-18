package org.ipro.form.coordinator;

import org.ipro.form.builtin.ListForm;
import org.ipro.form.link.FormRoute;
import org.ipro.form.link.OpenResult;
import org.ipro.identity.IdentifiableEntity;

import java.util.Map;
import java.util.function.Consumer;

/**
 * Узкий навигационный контракт форм для прикладного кода (D3.5.1, будет APP_API
 * {@code platform-vaadin}).
 *
 * <p>Реализация — {@link FormCoordinator} (INTERNAL). Сам координатор публичным не делать:
 * он несет {@code ApplicationContext}, {@code ServiceLocator} и режим открытия — состояние
 * конкретного UI в singleton. Здесь только то, что нужно прикладному view: создать список,
 * открыть список в рабочей области и открыть карточку.</p>
 *
 * <p>Рабочая область не передаётся через этот контракт: она — UI-scoped бин приложения
 * ({@code WorkspaceGateway}), и координатор берёт её сам. Поэтому прикладной view не знает ни
 * про вкладки вообще, ни про то, какой именно UI их держит.</p>
 *
 * <p>Заменяет строковый параметр {@code "coordinator"} в {@code FormContext.getParameters()}:
 * опечатка в ключе ловилась только рантаймом, а cast — {@code ClassCastException} у
 * пользователя. Типизированное поле ловится компилятором; цикл
 * {@code FormResolver → FormContext → FormCoordinator} не возникает, потому что резолвер
 * о координаторе не знает — навигацию подставляет сам координатор.</p>
 */
public interface FormNavigator {
    <T extends IdentifiableEntity<Long>> MasterDetailForm<T> createMasterDetail(
        Class<T> entityClass, String variant, Map<String, Object> parameters);
    default <T extends IdentifiableEntity<Long>> MasterDetailForm<T> createMasterDetail(Class<T> type) {
        return createMasterDetail(type, null, null);
    }
    /** Create an empty, independently owned slot; opening is a guarded asynchronous request. */
    <T extends IdentifiableEntity<Long>> EmbeddedItemHost<T> createEmbeddedItemHost(
        Class<T> entityClass, String variant, Consumer<T> onSaved);

    default <T extends IdentifiableEntity<Long>> EmbeddedItemHost<T> createEmbeddedItemHost(Class<T> entityClass) {
        return createEmbeddedItemHost(entityClass, null, null);
    }

    default <T extends IdentifiableEntity<Long>, ID> ListForm<T, ID> createFilteredListForm(
            Class<T> entityClass, String variant, org.ipro.form.registry.Filter<?>... filters) {
        return createListForm(entityClass, variant,
            Map.of("contextFilters", org.ipro.form.registry.Filter.values(entityClass, filters)));
    }
    default <T extends IdentifiableEntity<Long>, ID> void openFilteredListForm(
            Class<T> entityClass, String variant, org.ipro.form.registry.Filter<?>... filters) {
        openListForm(entityClass, variant,
            Map.of("contextFilters", org.ipro.form.registry.Filter.values(entityClass, filters)));
    }

    /**
     * Создать ListForm указанного варианта с параметрами открытия для встраивания в View.
     */
    <T extends IdentifiableEntity<Long>, ID> ListForm<T, ID> createListForm(
        Class<T> entityClass, String variant, Map<String, Object> parameters);

    /**
     * Default-вариант без параметров открытия — самый частый случай у прикладных view.
     *
     * <p>Контракт обязан покрывать то, что приложение реально вызывает: иначе view пришлось бы
     * снова зависеть от класса реализации, а это ровно то, что разделяет этот интерфейс.</p>
     */
    default <T extends IdentifiableEntity<Long>, ID> ListForm<T, ID> createListForm(Class<T> entityClass) {
        return createListForm(entityClass, null, null);
    }

    /**
     * Открыть форму элемента с вариантом и параметрами открытия.
     *
     * @param parameters бизнес-параметры открытия (могут быть null); инфраструктура
     *                   через карту не передается
     */
    <T extends IdentifiableEntity<Long>, ID> void openItemForm(
        Class<T> entityClass, String variant, ID id, Consumer<T> onSaved,
        Map<String, Object> parameters);

    default <T extends IdentifiableEntity<Long>> void openReadOnlyItemForm(Class<T> type, long id) {
        openItemForm(type, null, id, null, Map.of(FormCoordinator.READ_ONLY_PARAMETER, true));
    }

    /**
     * Открыть форму списка в рабочей области текущего UI (вкладка 1С-стиля).
     *
     * <p>Работает там, где приложение предоставило UI-scoped {@code WorkspaceGateway}; без него —
     * отказ с причиной, а не тихо созданная никому не показанная форма. Вызывающему, которому форма
     * нужна внутри своего view, нужен не этот метод, а {@link #createListForm}.</p>
     *
     * @param entityClass класс сущности
     * @param variant имя варианта (null = default)
     * @param parameters бизнес-параметры открытия (могут быть null)
     */
    <T extends IdentifiableEntity<Long>, ID> void openListForm(Class<T> entityClass, String variant,
                                                         Map<String, Object> parameters);

    /**
     * Открыть существующую запись по разобранному адресу (E2.2, ADR-0009 §6) и вернуть исход.
     *
     * <p>Отличие от {@link #openItemForm} — не удобство, а другой контракт: режим открытия задаёт
     * сама форма входа (адрес всегда открывает Workspace), отказ возвращается значением
     * ({@code NotFound}/{@code Forbidden}/{@code Unavailable}), а мутабельная настройка открытия
     * приложения не читается и не меняется. Вызывающему, открывающему форму «как обычно», нужен
     * {@link #openItemForm}, а не этот метод.</p>
     *
     * <p>{@code entityClass} — persistence-класс из каталога маршрутов: снаружи адрес известен
     * ключом, а не типом, и переводит его в класс именно каталог.</p>
     *
     * @param route адрес ITEM-вида: источник id и варианта
     */
    OpenResult openRoutedRecord(Class<?> entityClass, FormRoute route);

    /** Открыть самостоятельный список по разобранному адресу (LIST) и вернуть исход. */
    OpenResult openRoutedList(Class<?> entityClass, FormRoute route);
}
