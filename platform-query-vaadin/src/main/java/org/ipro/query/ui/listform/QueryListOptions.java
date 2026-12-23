package org.ipro.query.ui.listform;

import java.util.function.Supplier;

/**
 * Как открыт список: вариант стандартного вида, встроенный ли он, откуда берутся виды и ссылка.
 *
 * @param variant  вариант вида, как у ListForm ({@code ReceivingDocument.workshop-incoming}); один и
 *                 тот же список в разных формах получает разные варианты, и виды одной формы не
 *                 попадают в другую; {@code null} — общие виды ключа списка
 * @param embedded встроенный вид (UX-10): без заголовка и панели параметров, в toolbar только
 *                 «Обновить» и «Ещё»
 * @param views    хранилище видов; {@code null} — «Видов» нет
 * @param link     адрес списка для «Скопировать ссылку»; {@code null} — пункта нет
 */
public record QueryListOptions(String variant, boolean embedded, QueryListViews views,
                               Supplier<String> link, boolean gridOnly) {
    public static final QueryListOptions DEFAULT = new QueryListOptions(null, false, null, null, false);

    public QueryListOptions(String variant, boolean embedded, QueryListViews views, Supplier<String> link) {
        this(variant, embedded, views, link, false);
    }

    public QueryListOptions {
        if (variant != null && !variant.matches("[a-z0-9][a-z0-9-]*")) {
            throw new IllegalArgumentException("Вариант вида: строчные латинские буквы, цифры и дефис: " + variant);
        }
    }

    public QueryListOptions withVariant(String value) {
        return new QueryListOptions(value, embedded, views, link, gridOnly);
    }

    public QueryListOptions asEmbedded() {
        return new QueryListOptions(variant, true, views, link, gridOnly);
    }

    /** Режим «только таблица» (EF1.5 §3.1.2): скрывает заголовок, команды, параметры, фильтры и счётчик. */
    public QueryListOptions asGridOnly() {
        return new QueryListOptions(variant, true, views, link, true);
    }

    public QueryListOptions withViews(QueryListViews value) {
        return new QueryListOptions(variant, embedded, value, link, gridOnly);
    }

    public QueryListOptions withLink(Supplier<String> value) {
        return new QueryListOptions(variant, embedded, views, value, gridOnly);
    }

    /** Ключ формы для «Видов»: {@code querylist.<ключ списка>[:<вариант>]}. */
    public String formKey(String listKey) {
        // ':' cannot occur in a list key, unlike '.', so the two parts are unambiguous.
        return "querylist." + listKey + (variant == null ? "" : ":" + variant);
    }
}
