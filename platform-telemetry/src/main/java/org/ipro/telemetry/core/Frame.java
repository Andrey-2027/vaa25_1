package org.ipro.telemetry.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Фрейм — один сервисный вызов внутри операции. Дерево фреймов:
 * операция → сервисы → (дочерние фреймы, SQL-статистика).
 */
public class Frame {

    private static final AtomicLong SPAN_SEQUENCE = new AtomicLong();
    private static final int MAX_CONTEXT_ENTRIES = 32;
    private static final int MAX_CONTEXT_KEY_LENGTH = 128;
    private static final int MAX_CONTEXT_VALUE_LENGTH = 1024;

    private final String name;
    private final long startNanos;
    private final String spanId = Long.toUnsignedString(SPAN_SEQUENCE.incrementAndGet());
    private String parentSpanId;
    private long durationNanos;
    private boolean finished;
    private boolean failed;
    private int sqlCount;
    private long sqlTotalNanos;
    private long sqlMaxNanos;
    private final List<Frame> children = new ArrayList<>();
    private List<SqlRecord> traceSqls;
    private SqlCaptureBudget sqlBudget;
    private int droppedTraceSql;
    private final Map<String, String> measurementContext = new LinkedHashMap<>();
    private boolean measurementContextTruncated;
    private final Set<String> limitations = new LinkedHashSet<>();

    public Frame(String name) {
        this(name, System.nanoTime());
    }

    Frame(String name, long startNanos) {
        this.name = name;
        this.startNanos = startNanos;
    }

    public String getName() {
        return name;
    }

    public void setDurationNanos(long durationNanos) {
        this.durationNanos = durationNanos;
        this.finished = true;
    }

    public long elapsedNanos() {
        return System.nanoTime() - startNanos;
    }

    public long getDurationNanos() {
        return durationNanos;
    }

    public String getSpanId() {
        return spanId;
    }

    public String getParentSpanId() {
        return parentSpanId;
    }

    long startNanos() {
        return startNanos;
    }

    boolean finished() {
        return finished;
    }

    void addLimitation(String limitation) {
        limitations.add(limitation);
    }

    List<String> limitations() {
        return List.copyOf(limitations);
    }

    void measurementContext(Map<String, String> context) {
        context.forEach(this::retainMeasurementContext);
    }

    private void retainMeasurementContext(String key, String value) {
        if (value == null) return;
        if (key == null || key.length() > MAX_CONTEXT_KEY_LENGTH) {
            measurementContextTruncated = true;
            return;
        }
        String previous = measurementContext.get(key);
        if (previous == null && measurementContext.size() >= MAX_CONTEXT_ENTRIES) {
            measurementContextTruncated = true;
            return;
        }
        String retained = SqlCaptureBudget.truncate(value, MAX_CONTEXT_VALUE_LENGTH);
        long bytes = SqlCaptureBudget.jsonBytes(retained);
        // Charge the key, separators and the enclosing context field on the first entry.
        bytes += previous == null ? SqlCaptureBudget.jsonBytes(key) + 2L + (measurementContext.isEmpty() ? 13L : 0L)
                : -SqlCaptureBudget.jsonBytes(previous);
        if (sqlBudget().reserveContext(bytes)) {
            measurementContext.put(key, retained);
            measurementContextTruncated |= retained.length() < value.length();
        } else {
            measurementContextTruncated = true;
        }
    }

    Map<String, String> measurementContext() {
        return Map.copyOf(measurementContext);
    }

    boolean measurementContextTruncated() {
        return measurementContextTruncated;
    }

    public boolean isFailed() {
        return failed;
    }

    public void setFailed(boolean failed) {
        this.failed = failed;
    }

    public void addChild(Frame child) {
        child.parentSpanId = spanId;
        child.adoptSqlBudget(sqlBudget());
        children.add(child);
    }

    public List<Frame> getChildren() {
        return children;
    }

    /** Includes own JDBC time and excludes immediate child service calls. */
    Long ownTimeForAggregate() {
        if (!limitations.isEmpty() || durationNanos < 0) {
            return null;
        }
        long own = durationNanos;
        long previousEnd = 0;
        for (Frame child : children) {
            long offset = child.startNanos - startNanos;
            if (!child.finished || child.durationNanos < 0 || offset < previousEnd
                    || offset > durationNanos || child.durationNanos > durationNanos - offset) {
                return null;
            }
            previousEnd = offset + child.durationNanos;
            own -= child.durationNanos;
        }
        return own;
    }

    public void addSql(long executionNanos) {
        sqlCount++;
        sqlTotalNanos += executionNanos;
        if (executionNanos > sqlMaxNanos) {
            sqlMaxNanos = executionNanos;
        }
    }

    /** Зафиксировать SQL-текст для L2-трассы (только при активной трассе). */
    public void traceSql(String sql, long executionNanos) {
        retainSql(sql, executionNanos, null, null, false, false, null);
    }

    void traceSql(String sql, long startNanos, long endNanos, boolean batch) {
        traceSql(sql, startNanos, endNanos, batch, null);
    }

    void traceSql(String sql, long startNanos, long endNanos, boolean batch, String templateKey) {
        retainSql(sql, endNanos - startNanos, startNanos, endNanos, batch, false, templateKey);
    }

    private void retainSql(String sql, long duration, Long start, Long end, boolean batch, boolean truncated,
                           String templateKey) {
        SqlRecord record = sqlBudget().retain(sql, duration, start, end, batch, truncated, templateKey);
        if (record == null) { droppedTraceSql++; return; }
        if (traceSqls == null) {
            traceSqls = new ArrayList<>(4);
        }
        traceSqls.add(record);
    }

    SqlCaptureBudget sqlBudget() {
        if (sqlBudget == null) sqlBudget = new SqlCaptureBudget(org.ipro.telemetry.api.TraceLimits.DEFAULT);
        return sqlBudget;
    }

    void adoptSqlBudget(SqlCaptureBudget budget) {
        if (sqlBudget == budget) return;
        List<SqlRecord> previous = traceSqls;
        Map<String, String> previousContext = measurementContext();
        measurementContext.clear();
        traceSqls = null; sqlBudget = budget;
        if (previous != null) for (SqlRecord record : previous)
            retainSql(record.sql(), record.executionNanos(), record.startNanos(), record.endNanos(), record.batch(),
                    record.textTruncated(), record.templateKey());
        measurementContext(previousContext);
        for (Frame child : children) child.adoptSqlBudget(budget);
    }

    public int getDroppedTraceSql() { return droppedTraceSql; }

    public List<SqlRecord> getTraceSqls() {
        return traceSqls == null ? List.of() : traceSqls;
    }

    public int getSqlCount() {
        return sqlCount;
    }

    public long getSqlTotalNanos() {
        return sqlTotalNanos;
    }

    public long getSqlMaxNanos() {
        return sqlMaxNanos;
    }
}
