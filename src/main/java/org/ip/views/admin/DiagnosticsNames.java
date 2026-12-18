package org.ip.views.admin;

import java.util.Locale;
import java.util.Map;

/** Initial vocabulary. Unknown technical names remain readable and unchanged. */
final class DiagnosticsNames {
    private static final Map<String, String> ENTITIES = Map.ofEntries(
            Map.entry("Nomenclature", "Номенклатура"), Map.entry("PrdSpec", "Спецификация"),
            Map.entry("PrdSpecMtr", "Материалы спецификации"), Map.entry("PrdSpecOper", "Операции спецификации"),
            Map.entry("ReceivingDocument", "Приходная накладная"), Map.entry("ReceivingDocumentItem", "Строки накладной"),
            Map.entry("UnitOfMeasurement", "Единицы измерения"), Map.entry("AttributeType", "Типы атрибутов"),
            Map.entry("NomSklAttribute", "Реквизиты номенклатуры"), Map.entry("Workshop", "Цеха"),
            Map.entry("Journal", "Журналы"), Map.entry("GridFormView", "Виды списков"),
            Map.entry("FormSettings", "Настройки форм"), Map.entry("User", "Пользователи"),
            Map.entry("Oper", "Операции"), Map.entry("NumberingRule", "Правила нумерации"));
    private static final Map<String, String> METHODS = Map.ofEntries(
            Map.entry("findAll", "Чтение списка"), Map.entry("findById", "Чтение записи"),
            Map.entry("findByParent", "Чтение строк"), Map.entry("save", "Сохранение"),
            Map.entry("delete", "Удаление"), Map.entry("deleteById", "Удаление"),
            Map.entry("get", "Чтение настроек"), Map.entry("replaceAll", "Запись строк"),
            Map.entry("findVisibleViews", "Доступные виды списка"));
    private DiagnosticsNames() { }

    static String entity(String name) {
        if (name == null) return "";
        return ENTITIES.getOrDefault(name.substring(name.lastIndexOf('.') + 1), name);
    }

    static String operation(String name) {
        if (name == null || name.isBlank()) return "Операция без названия";
        String prefix = name.startsWith("ui:save-intent:") ? "ui:save-intent:" : name.split(":", 2)[0] + ":";
        String action = switch (prefix) {
            case "openListForm:", "openList:", "list:" -> "Открытие списка";
            case "openItemForm:", "openItem:" -> "Открытие карточки";
            case "listPage:" -> "Чтение страницы списка";
            case "ui:save-intent:", "save:" -> "Сохранение";
            case "delete:" -> "Удаление";
            case "refresh:" -> "Обновление списка (старый замер)";
            case "selftest:" -> "Самопроверка";
            default -> null;
        };
        if (action != null && name.startsWith(prefix)) return action + " «" + entity(name.substring(prefix.length())) + "»";
        int dot = name.lastIndexOf('.');
        if (dot > 0 && METHODS.containsKey(name.substring(dot + 1))) {
            String service = name.substring(0, dot);
            service = service.substring(service.lastIndexOf('.') + 1);
            String domain = service.endsWith("Service") ? service.substring(0, service.length() - 7) : service;
            return METHODS.get(name.substring(dot + 1)) + " · " + entity(domain);
        }
        return switch (name) {
            case "operation" -> "Операция";
            case "frame" -> "Вызов";
            case "c5:denied" -> "Проверка C5";
            case "rls:denied" -> "Проверка RLS";
            case "ui:access-denied" -> "Проверка доступа";
            case "ui:validation" -> "Проверка данных";
            case "auth:login" -> "Вход в систему";
            case "auth:loginFailed" -> "Неудачный вход";
            case "auth:logout" -> "Выход из системы";
            case "app:start" -> "Запуск приложения";
            case "app:stop" -> "Остановка приложения";
            default -> name;
        };
    }

    static String category(String type) {
        return switch (type == null ? "" : type) {
            case "ACTION" -> "Действие"; case "PERF_METHOD" -> "Измерение";
            case "PERF_SQL" -> "Запрос SQL"; case "SECURITY" -> "Безопасность";
            case "ERROR" -> "Сбой"; case "APP" -> "Приложение"; case "TRACE" -> "Трасса";
            default -> type == null ? "" : type;
        };
    }

    static String level(String level) {
        return switch (level == null ? "" : level.toUpperCase(Locale.ROOT)) {
            case "INFO" -> "Сведения"; case "WARN" -> "Предупреждение"; case "ERROR" -> "Ошибка";
            default -> level == null ? "" : level;
        };
    }

    static String contextLabel(String key) {
        return Map.ofEntries(Map.entry("entity", "Объект"), Map.entry("entityId", "Идентификатор записи"),
                Map.entry("pageSize", "Размер страницы"), Map.entry("offset", "Смещение"),
                Map.entry("page", "Страница (с нуля)"), Map.entry("sort", "Сортировка"),
                Map.entry("form", "Форма"), Map.entry("formVariant", "Вариант формы"),
                Map.entry("measurementKind", "Тип замера"), Map.entry("action", "Действие"),
                Map.entry("operationId", "Идентификатор операции"), Map.entry("traceId", "Trace ID"),
                Map.entry("user", "Пользователь"), Map.entry("sessionId", "Сеанс (исторический ID)"),
                Map.entry("sessionKey", "Ключ сеанса")).getOrDefault(key, key);
    }

    static String accessOperation(String operation) {
        return switch (operation == null ? "" : operation) {
            case "READ", "SELECT" -> "Чтение (" + operation + ")";
            case "CREATE", "INSERT" -> "Создание (" + operation + ")";
            case "UPDATE", "WRITE" -> "Изменение (" + operation + ")";
            case "DELETE" -> "Удаление (DELETE)";
            default -> operation;
        };
    }

    static String denialReason(String reason) {
        return switch (reason == null ? "" : reason) {
            case "RLS_DENIED" -> "Доступ ограничен правилами RLS (RLS_DENIED)";
            case "ACCESS_DENIED" -> "Недостаточно прав (ACCESS_DENIED)";
            case "C5_DENIED" -> "Проверка C5 отклонила действие (C5_DENIED)";
            case "UNAUTHENTICATED" -> "Нет аутентифицированного субъекта (UNAUTHENTICATED)";
            case "ENTITY_PERMISSION_DENIED" -> "Нет прав на операцию с объектом (ENTITY_PERMISSION_DENIED)";
            case "ATTRIBUTE_PERMISSION_DENIED" -> "Нет прав на поле объекта (ATTRIBUTE_PERMISSION_DENIED)";
            case "ACTION_PERMISSION_DENIED" -> "Нет прав на выполнение операции (ACTION_PERMISSION_DENIED)";
            default -> reason;
        };
    }

    static String limitation(String code) {
        return switch (code) {
            case "LEGACY_TREE" -> "Старый формат: вложенность не восстановлена, собственное время и итоги SQL неизвестны.";
            case "FRAME_LIMIT", "READ_LIMIT" -> "Показана часть дерева: достигнут лимит узлов или чтения.";
            case "OVERLAPPING_CHILDREN", "CHILD_OUTSIDE_PARENT", "NEGATIVE_SELF_TIME", "INVALID_TIMING", "NEGATIVE_DURATION" -> "Интервалы замеров некорректны; собственное время может быть неизвестно.";
            case "UNCLOSED_FRAME", "UNBALANCED_FRAMES" -> "Есть незавершённые области измерения.";
            case "INVALID_SQL_STATS", "SQL_EXCEEDS_SELF_TIME" -> "SQL-счётчики не согласуются с измеренным временем.";
            case "SQL_INTERVAL_NOT_RECORDED" -> "Начало и окончание SQL не записаны.";
            case "SQL_TEXT_NOT_RECORDED" -> "Текст SQL не записан.";
            case "SQL_TEXT_TRUNCATED" -> "Текст SQL сокращён при записи.";
            case "SQL_INTERVALS_INCOMPLETE" -> "Часть исполнений JDBC не имеет подтверждённых интервалов.";
            case "SQL_OVERLAPS_CHILD" -> "Собственный JDBC пересекает дочерний вызов. Разбивка узла недоступна.";
            case "SQL_INTERVAL_OVERLAP" -> "Интервалы JDBC перекрываются. Разбивка узла недоступна.";
            case "INVALID_SQL_TEMPLATE_KEY" -> "Ключ SQL повреждён. Исполнение показано отдельно.";
            case "INVALID_SQL_SUMMARY" -> "Сводку SQL не удалось прочитать. Доступны счётчики операции и исходный JSON.";
            case "INVALID_SQL_INTERVAL", "SQL_OUTSIDE_OWNER", "SQL_OWNER_INTERVAL_UNKNOWN", "DUPLICATE_SQL_EXECUTION" -> "Интервал SQL не прошёл проверку границ или принадлежности узлу.";
            case "PAYLOAD_LIMIT" -> "Подробности сокращены до допустимого размера записи; общие счётчики сохранены.";
            case "MEASUREMENT_CONTEXT_LIMIT" -> "Контекст замеров сокращён при записи.";
            case "ERROR_DETAILS_OMITTED" -> "Подробности ошибки пропущены из-за ограничения размера записи.";
            case "MISSING_PAYLOAD" -> "Для этой записи подробности не сохранены.";
            case "NOT_OPERATION_PAYLOAD" -> "Событие не содержит дерева выполнения. Доступны исходные данные.";
            case "INVALID_PAYLOAD", "INVALID_NODE", "INVALID_CHILDREN" -> "Не удалось полностью прочитать данные. Доступен исходный текст.";
            case "UNSUPPORTED_SCHEMA_VERSION" -> "Версия данных не поддерживается; расчёты не восстановлены.";
            case "MISSING_OPERATION_ORIGIN", "INVALID_STARTED_AT" -> "Происхождение или время операции записано не полностью.";
            case "INVALID_SPAN_IDENTITY", "REPEATED_FRAME", "INVALID_PARENT" -> "Связи узлов некорректны или повторяются.";
            case "INCOMPLETE_DATA" -> "Сведения об операции неполные.";
            case "TIMELINE_UNAVAILABLE" -> "Временные интервалы этого формата неизвестны.";
            case "TIMELINE_UNCLOSED" -> "Есть незавершённый вызов: временная шкала недоступна.";
            case "TIMELINE_INVALID_INTERVAL", "TIMELINE_ROOT_OFFSET" -> "Некорректные границы вызова: полоса не построена.";
            case "TIMELINE_INVALID_IDENTITY" -> "Связь вызова с родителем недостоверна: полоса не построена.";
            case "TIMELINE_OUTSIDE_PARENT" -> "Вызов выходит за границы родителя: полоса не построена.";
            case "TIMELINE_PARENT_UNAVAILABLE" -> "Положение вызова нельзя проверить без достоверного интервала родителя.";
            case "TIMELINE_OVERLAP" -> "Соседние вызовы перекрываются; распределение времени неполное.";
            default -> "Ограничение данных: " + code;
        };
    }
}
