package org.ip.views.admin;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import org.ipro.telemetry.api.AccessDenial;
import org.ipro.telemetry.api.ErrorDetails;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.OperationTimeline;

/** Presentation rules over one persisted snapshot. No queries, new measurements or inferred bindings. */
final class OperationVerdict {
    record Finding(String observation, String hypothesis, String check) { }
    private OperationVerdict() { }

    static List<Finding> evaluate(OperationDetails data, OperationTimeline timeline, ErrorDetails error,
                                  AccessDenial denial, OperationJournal.Outcome outcome, int n1Threshold) {
        var findings = new ArrayList<Finding>();
        if (denial != null || outcome == OperationJournal.Outcome.DENIED) {
            String facts = denial == null ? "В журнале сохранён исход «Отказ». Структурированные сведения о проверке отсутствуют."
                    : "Сохранён отказ доступа. Объект: " + known(DiagnosticsNames.entity(denial.entity()))
                    + "; операция: " + known(DiagnosticsNames.accessOperation(denial.operation()))
                    + "; ключ: " + known(denial.key()) + "; причина: " + known(DiagnosticsNames.denialReason(denial.reason()))
                    + "; код: " + known(denial.reference());
            findings.add(new Finding(facts, null, denial == null ? "Откройте связанные события и исходный JSON."
                    : "Проверьте права объекта и ключа в администрировании доступа."
                    + ("rls".equalsIgnoreCase(denial.source()) ? " Для RLS сверьте измерение «" + known(denial.dimension())
                    + "» и значение «" + known(denial.dimensionValueId()) + "»." : "")));
        }
        if (error != null || data.errorMessage() != null || failed(data.root()) || outcome == OperationJournal.Outcome.ERROR) {
            String facts = "Сохранены сведения о сбое.";
            if (error != null) {
                facts += " Цепочка исключений: " + error.causes().stream().map(ErrorDetails.Cause::type)
                        .collect(java.util.stream.Collectors.joining(" → ")) + ".";
                if (error.rootCauseType() != null) facts += " Записанная корневая причина: " + error.rootCauseType() + ".";
                if (error.diagnosticCode() != null) facts += " Код " + known(error.codeSource()) + ": " + error.diagnosticCode() + ".";
                if (error.location() != null) facts += " Место в коде: " + error.location().className() + "." + error.location().methodName() + ".";
                if (error.causesTruncated() || error.causeCycle() || error.stackTruncated() || error.textTruncated())
                    facts += " Цепочка, стек или текст ограничены; полная причина по этой записи не устанавливается.";
            } else facts += " " + (data.errorMessage() == null ? "Класс и цепочка причин не сохранены." : data.errorMessage());
            var failed = failedNames(data.root());
            if (!failed.isEmpty()) facts += " Узлы с признаком ошибки: " + String.join(", ", failed) + ".";
            findings.add(new Finding(facts, null, "Откройте сохранённые подробности узла ошибки, исходный JSON и связанные события. Сопоставьте код случая и цепочку причин."));
        }
        var rows = OperationQueriesView.rows(data, timeline);
        var repeat = data.sqlSummary() == null ? repeated(timeline.root()) : summaryRepeat(data.sqlSummary());
        if (repeat != null && repeat.count >= 2) {
            String fact = "Один сохранённый шаблон SQL: " + repeat.key + "; выполнений: " + repeat.count
                    + ". Это число учтённых выполнений, а не число строк или загруженных объектов.";
            boolean possible = n1Threshold > 0 && repeat.count >= n1Threshold && repeat.select;
            fact += n1Threshold > 0 ? " Текущий порог сравнения: " + n1Threshold + "; исторический порог не сохранён."
                    : " Порог сравнения не задан; диагноз по числу повторов не формируется.";
            findings.add(new Finding(fact, possible ? "Возможен N+1. Повторы сами по себе не доказывают загрузку связи; её источник и стратегия не записаны." : null,
                    "Посмотрите SQL и выполняющий узел во вкладке «Запросы». "
                            + (repeat.select ? "Сопоставьте место вызова и стратегию загрузки с кодом приложения."
                            : "Сопоставьте место вызова и назначение повторов с кодом приложения.")));
        }
        Double total = timeline.services().available() ? timeline.services().durationMs() : null;
        if (total != null && total > 0 && !data.limitations().contains("INVALID_SQL_STATS")
                && !data.limitations().contains("SQL_EXCEEDS_SELF_TIME")) {
            var dominant = rows.stream().filter(r -> r.duration() != null && r.duration() > total / 2 && r.duration() <= total)
                    .filter(r -> r.statement() == null || !r.statement().limitations().contains("INVALID_SQL_STATS"))
                    .max(Comparator.comparingDouble(OperationQueriesView.QueryRow::duration));
            dominant.ifPresent(r -> findings.add(new Finding("Один сохранённый JDBC-вызов: " + number(r.duration())
                    + " мс из " + number(total) + " мс операции (более половины). Узел: " + r.ownerLabel() + ".",
                    "Этот вызов определяет значимую часть измеренного времени. Причина задержки по одной длительности не установлена.",
                    "Откройте исходный SQL и место вызова, проверьте план выполнения и ожидания БД на сопоставимом выполнении.")));
            if (timeline.root().available()) {
                double gap = timeline.root().serviceGaps().stream().mapToDouble(r -> r.endMs() - r.startMs()).sum();
                if (gap > total / 2) findings.add(new Finding("Вне вложенных сервисных вызовов: " + number(gap) + " мс из " + number(total)
                        + " мс. Этот остаток может включать собственный JDBC корневого узла.",
                        "Значимая часть работы не раскрыта вложенными сервисными замерами. По этому остатку нельзя установить время CPU или построения формы.",
                        "Уточните покрытие JDBC и включите замеры нужных участков. Сопоставьте их с местом выполнения действия."));
            }
        }
        var limits = new java.util.LinkedHashSet<String>(data.limitations());
        limits.addAll(timeline.services().limitations());
        collectLimits(data.root(), limits);
        if (!data.complete() || !timeline.services().complete() || timeline.coverage().partial()
                || data.sqlSummary() != null || (data.sqlCapture() != null && data.sqlCapture().partial()) || !limits.isEmpty()) {
            String fact = "Полнота данных ограничена. Измерено JDBC: " + known(timeline.coverage().measured())
                    + "; сохранено подробных исполнений: " + timeline.coverage().saved() + ".";
            if (data.sqlSummary() != null) {
                var s = data.sqlSummary();
                fact += " L1 содержит только ограниченные примеры и статистику; это не полный список SQL."
                        + " Вызовов без текста: " + s.executionsWithoutText() + "; без учёта шаблона по бюджету: " + s.executionsWithoutTemplateBudget() + ".";
                if (!s.examplesEnabled()) fact += " Сохранение L1-примеров отключено.";
                if (s.examplesOmitted()) fact += " Часть L1-примеров пропущена при записи или чтении.";
            }
            if (data.sqlCapture() != null) fact += " Пропущено подробностей JDBC: " + data.sqlCapture().droppedExecutions()
                    + "; сокращённых текстов: " + data.sqlCapture().truncatedTexts() + ".";
            if (data.droppedFrames() > 0) fact += " Пропущено узлов: " + data.droppedFrames() + ".";
            if (!limits.isEmpty()) fact += " " + limits.stream().map(DiagnosticsNames::limitation).distinct()
                    .collect(java.util.stream.Collectors.joining(" "));
            findings.add(new Finding(fact, null, "Для следующего сопоставимого действия включите ограниченную по времени трассировку и проверьте её сохранение. Отсутствующие подробности текущего выполнения восстановить нельзя."));
        }
        if (findings.isEmpty()) findings.add(new Finding("Сохранено: " + known(data.root().durationMs()) + " мс; JDBC: "
                + known(data.root().sql().count()) + ". Дополнительных оснований для пояснений в сохранённых данных нет.", null, null));
        return List.copyOf(findings);
    }

    static String render(List<Finding> findings) {
        return findings.stream().map(f -> "Наблюдение: " + f.observation()
                + (f.hypothesis() == null ? "" : "\nВозможная причина / интерпретация: " + f.hypothesis())
                + (f.check() == null ? "" : "\nСледующая проверка: " + f.check()))
                .collect(java.util.stream.Collectors.joining("\n\n"));
    }
    private record Repeat(String key, int count, boolean select) { }
    private static Repeat summaryRepeat(OperationDetails.SqlSummary summary) {
        var r = summary.repeatedSql();
        return r == null ? null : new Repeat(r.templateKey(), r.count(), r.example() != null
                && isSelect(r.example().text(), r.example().batch(), r.example().textTruncated()));
    }
    private static Repeat repeated(OperationTimeline.Breakdown root) {
        var groups = new LinkedHashMap<String,List<OperationDetails.Statement>>();
        collectGroups(root, groups);
        return groups.entrySet().stream().max(Comparator.<java.util.Map.Entry<String,List<OperationDetails.Statement>>>comparingInt(e -> e.getValue().size())
                        .thenComparing(java.util.Map.Entry::getKey))
                .map(e -> new Repeat(e.getKey(), e.getValue().size(), e.getValue().stream()
                        .allMatch(s -> isSelect(s.text(), s.batch(), s.textTruncated())))).orElse(null);
    }
    private static void collectGroups(OperationTimeline.Breakdown node, java.util.Map<String,List<OperationDetails.Statement>> groups) {
        node.sql().groups().forEach(g -> groups.computeIfAbsent(g.templateKey(), k -> new ArrayList<>()).addAll(g.executions()));
        node.children().forEach(child -> collectGroups(child,groups));
    }
    private static boolean isSelect(String sql, boolean batch, boolean truncated) {
        return !batch && !truncated && sql != null && sql.stripLeading().toLowerCase(Locale.ROOT).matches("select\\b[\\s\\S]*");
    }
    private static boolean failed(OperationDetails.Node node) { return node.failed() || node.children().stream().anyMatch(OperationVerdict::failed); }
    private static List<String> failedNames(OperationDetails.Node node) {
        var result = new ArrayList<String>();
        var queue = new java.util.ArrayDeque<OperationDetails.Node>(); queue.add(node);
        while (!queue.isEmpty() && result.size() < 3) {
            var n = queue.removeFirst(); if (n.failed()) result.add(DiagnosticsNames.operation(n.name()) + " [" + n.name() + "]");
            queue.addAll(n.children());
        }
        return result;
    }
    private static void collectLimits(OperationDetails.Node node, java.util.Set<String> limits) {
        limits.addAll(node.limitations()); node.children().forEach(n -> collectLimits(n,limits));
    }
    private static String known(Object value) { return value == null || value.toString().isBlank() ? "Не сохранено" : value.toString(); }
    private static String number(double value) { return PayloadTreeView.number(value); }
}
