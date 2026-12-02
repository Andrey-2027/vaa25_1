package org.ipro.telemetry.config;

import org.ipro.telemetry.core.TelemetryRunIdentity.Kind;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

@ConfigurationProperties(prefix = "ipro.telemetry")
public class TelemetryProperties {

    private boolean enabled = true;
    private boolean dbJournal = true;
    private long methodThresholdMs = 200;
    private long actionThresholdMs = 500;
    private long sqlThresholdMs = 100;
    private int n1Threshold = 5;
    private long l0WindowSeconds = 60;
    private int traceDefaultMinutes = 10;
    private boolean includeParams = false;
    private boolean entityDataEnabled = true;
    private int queueSize = 10_000;
    private int frameLimit = 500;
    private int traceSqlLimit = 2000;
    private int traceSqlMaxLength = 4000;
    private int tracePayloadMaxBytes = 1024 * 1024;
    private String fileDir = "logs";
    private String appName = "app";
    /** Optional installation label; defaults to the computer and actual web server port. */
    private String instanceId;
    /** Optional override for the application build identifier from packaged build metadata. */
    private String build;
    private Kind kind = Kind.DEV;

    @NestedConfigurationProperty
    private Sql sql = new Sql();

    @NestedConfigurationProperty
    private FieldAudit fieldAudit = new FieldAudit();

    @NestedConfigurationProperty
    private Retention retention = new Retention();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isDbJournal() {
        return dbJournal;
    }

    public void setDbJournal(boolean dbJournal) {
        this.dbJournal = dbJournal;
    }

    public long getMethodThresholdMs() {
        return methodThresholdMs;
    }

    public long getActionThresholdMs() { return actionThresholdMs; }

    public void setActionThresholdMs(long actionThresholdMs) { this.actionThresholdMs = actionThresholdMs; }

    public void setMethodThresholdMs(long methodThresholdMs) {
        this.methodThresholdMs = methodThresholdMs;
    }

    public long getSqlThresholdMs() {
        return sqlThresholdMs;
    }

    public void setSqlThresholdMs(long sqlThresholdMs) {
        this.sqlThresholdMs = sqlThresholdMs;
    }

    public int getN1Threshold() {
        return n1Threshold;
    }

    public void setN1Threshold(int n1Threshold) {
        this.n1Threshold = n1Threshold;
    }

    public long getL0WindowSeconds() {
        return l0WindowSeconds;
    }

    public void setL0WindowSeconds(long l0WindowSeconds) {
        this.l0WindowSeconds = l0WindowSeconds;
    }

    public int getTraceDefaultMinutes() {
        return traceDefaultMinutes;
    }

    public void setTraceDefaultMinutes(int traceDefaultMinutes) {
        this.traceDefaultMinutes = traceDefaultMinutes;
    }

    public boolean isIncludeParams() {
        return includeParams;
    }

    public void setIncludeParams(boolean includeParams) {
        this.includeParams = includeParams;
    }

    public boolean isEntityDataEnabled() {
        return entityDataEnabled;
    }

    public void setEntityDataEnabled(boolean entityDataEnabled) {
        this.entityDataEnabled = entityDataEnabled;
    }

    public int getQueueSize() {
        return queueSize;
    }

    public void setQueueSize(int queueSize) {
        this.queueSize = queueSize;
    }

    public int getFrameLimit() {
        return frameLimit;
    }

    public void setFrameLimit(int frameLimit) {
        this.frameLimit = frameLimit;
    }

    public int getTraceSqlLimit() { return traceSqlLimit; }
    public void setTraceSqlLimit(int value) { traceSqlLimit = value; }
    public int getTraceSqlMaxLength() { return traceSqlMaxLength; }
    public void setTraceSqlMaxLength(int value) { traceSqlMaxLength = value; }
    public int getTracePayloadMaxBytes() { return tracePayloadMaxBytes; }
    public void setTracePayloadMaxBytes(int value) { tracePayloadMaxBytes = value; }

    public String getFileDir() {
        return fileDir;
    }

    public void setFileDir(String fileDir) {
        this.fileDir = fileDir;
    }

    public String getAppName() {
        return appName;
    }

    public void setAppName(String appName) {
        this.appName = appName;
    }

    public String getInstanceId() {
        return instanceId;
    }

    public void setInstanceId(String instanceId) {
        this.instanceId = instanceId;
    }

    public Kind getKind() {
        return kind;
    }

    public void setKind(Kind kind) {
        this.kind = kind;
    }

    public String getBuild() {
        return build;
    }

    public void setBuild(String build) {
        this.build = build;
    }

    public Sql getSql() {
        return sql;
    }

    public void setSql(Sql sql) {
        this.sql = sql;
    }

    public FieldAudit getFieldAudit() {
        return fieldAudit;
    }

    public void setFieldAudit(FieldAudit fieldAudit) {
        this.fieldAudit = fieldAudit;
    }

    public Retention getRetention() {
        return retention;
    }

    public void setRetention(Retention retention) {
        this.retention = retention;
    }

    public static class Sql {
        private String redactFields = "password,token,secret";
        private boolean summaryEnabled = true;

        public boolean isSummaryEnabled() {
            return summaryEnabled;
        }

        public void setSummaryEnabled(boolean summaryEnabled) {
            this.summaryEnabled = summaryEnabled;
        }

        public String getRedactFields() {
            return redactFields;
        }

        public void setRedactFields(String redactFields) {
            this.redactFields = redactFields;
        }
    }

    /**
     * Field-level аудит (этап 10): whitelist сущностей и redaction-список
     * чувствительных полей (значения пишутся как "***").
     */
    public static class FieldAudit {
        /**
         * Сущности, для которых ведётся история изменений. По умолчанию — те же,
         * что были покрыты Hibernate Envers до демонтажа. Строки табличных частей
         * включаются через родителя и не требуют отдельной записи в списке.
         */
        private String entities = "Nomenclature,ReceivingDocument,"
                + "PrdSpec,Workshop,UnitOfMeasurement,Journal,"
                + "GridFormView,Oper";
        private String redactFields = "password,token,secret";

        public String getEntities() {
            return entities;
        }

        public void setEntities(String entities) {
            this.entities = entities;
        }

        public String getRedactFields() {
            return redactFields;
        }

        public void setRedactFields(String redactFields) {
            this.redactFields = redactFields;
        }
    }

    public static class Retention {
        private int eventsDays = 90;
        private int securityDays = 365;
        private int statsDays = 365;
        private int traceHours = 72;
        /**
         * Срок хранения журнала изменений полей. Дефолт 0 = не чистить:
         * комплаенс-параметр, конкретный срок — решение заказчика.
         */
        private int fieldAuditDays = 0;

        public int getEventsDays() {
            return eventsDays;
        }

        public void setEventsDays(int eventsDays) {
            this.eventsDays = eventsDays;
        }

        public int getSecurityDays() {
            return securityDays;
        }

        public void setSecurityDays(int securityDays) {
            this.securityDays = securityDays;
        }

        public int getStatsDays() {
            return statsDays;
        }

        public void setStatsDays(int statsDays) {
            this.statsDays = statsDays;
        }

        public int getTraceHours() {
            return traceHours;
        }

        public void setTraceHours(int traceHours) {
            this.traceHours = traceHours;
        }

        public int getFieldAuditDays() {
            return fieldAuditDays;
        }

        public void setFieldAuditDays(int fieldAuditDays) {
            this.fieldAuditDays = fieldAuditDays;
        }
    }
}
