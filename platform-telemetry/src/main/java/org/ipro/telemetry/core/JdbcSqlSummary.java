package org.ipro.telemetry.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.ipro.telemetry.api.TraceLimits;

/** Bounded, operation-wide JDBC statistics and examples for ordinary journal entries. */
final class JdbcSqlSummary {
    private static final int SLOW_EXAMPLES = 3;
    private static final int EXAMPLE_SLOTS = SLOW_EXAMPLES + 1;
    private static final int TEMPLATE_ENTRY_BYTES = 256;
    private static final int EXAMPLE_METADATA_BYTES = 384;

    private final int templateLimit;
    private final int textLength;
    private final long exampleTextBytes;
    private final boolean examplesEnabled;
    private final Map<String, Template> templates = new HashMap<>();
    private final List<Sample> slowest = new ArrayList<>(SLOW_EXAMPLES);
    private int measured;
    private int withText;
    private int withoutTemplateBudget;
    private Template leader;
    private Sample leaderExample;

    JdbcSqlSummary(TraceLimits limits, boolean examplesEnabled) {
        this.examplesEnabled = examplesEnabled;
        // Keep a compact key table and at most four text slots within fixed shares of the operation budget.
        templateLimit = limits.payloadBytes() / 8 / TEMPLATE_ENTRY_BYTES;
        textLength = limits.sqlTextLength();
        exampleTextBytes = limits.payloadBytes() * 3L / 8 / EXAMPLE_SLOTS - EXAMPLE_METADATA_BYTES;
    }

    int measuredExecution() {
        return ++measured;
    }

    void record(int ordinal, String spanId, long durationNanos, boolean batch, String sql, String key, boolean trace) {
        boolean keepExamples = examplesEnabled && !trace;
        Sample candidate = null;
        if (keepExamples) {
            int index = slowest.size();
            while (index > 0 && slowest.get(index - 1).durationNanos() < durationNanos) index--;
            if (index < SLOW_EXAMPLES) {
                candidate = sample(ordinal, spanId, durationNanos, batch, sql, key);
                if (slowest.size() == SLOW_EXAMPLES) slowest.removeLast();
                slowest.add(index, candidate);
            }
        }

        if (key == null) return;
        withText++;
        Template template = templates.get(key);
        if (template == null) {
            if (templates.size() >= templateLimit) {
                withoutTemplateBudget++;
                return;
            }
            template = new Template(key, spanId);
            templates.put(key, template);
        }
        template.record(spanId, durationNanos);
        if (leader == null || template.count > leader.count) {
            leader = template;
            leaderExample = null;
        }
        if (keepExamples && leader == template && template.count >= 2 && (leaderExample == null || candidate != null)) {
            leaderExample = candidate != null ? candidate : sample(ordinal, spanId, durationNanos, batch, sql, key);
        }
    }

    boolean hasRepeat(int threshold) {
        return leader != null && leader.count >= threshold;
    }

    Snapshot snapshot() {
        Repeated repeated = null;
        if (leader != null && leader.count >= 2 && leaderExample != null) {
            Sample example = slowest.stream().filter(row -> leader.key.equals(row.templateKey()))
                    .findFirst().orElse(leaderExample);
            repeated = new Repeated(leader.count, leader.totalNanos, leader.maxNanos, leader.multipleSpans, example);
        }
        return new Snapshot(examplesEnabled, measured, measured - withText, withoutTemplateBudget, templates.size(),
                List.copyOf(slowest), repeated);
    }

    private Sample sample(int ordinal, String spanId, long durationNanos, boolean batch, String sql, String key) {
        String text = key == null ? null : SqlCaptureBudget.truncate(sql, textLength, exampleTextBytes);
        boolean truncated = text != null && text.length() < sql.length();
        return new Sample(ordinal, spanId, durationNanos, batch, text, truncated, key);
    }

    record Snapshot(boolean examplesEnabled, int measured, int withoutText, int withoutTemplateBudget, int trackedTemplates,
                    List<Sample> slowest, Repeated repeated) { }

    record Sample(int ordinal, String spanId, long durationNanos, boolean batch, String text,
                  boolean textTruncated, String templateKey) { }

    record Repeated(int count, long totalNanos, long maxNanos, boolean multipleSpans, Sample example) { }

    private static final class Template {
        private final String key;
        private final String firstSpan;
        private int count;
        private long totalNanos;
        private long maxNanos;
        private boolean multipleSpans;

        private Template(String key, String firstSpan) {
            this.key = key;
            this.firstSpan = firstSpan;
        }

        private void record(String spanId, long durationNanos) {
            count++;
            totalNanos += durationNanos;
            maxNanos = Math.max(maxNanos, durationNanos);
            multipleSpans |= !firstSpan.equals(spanId);
        }
    }
}
