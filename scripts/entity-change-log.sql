-- Этап 10: журнал изменений полей сущностей (field-level audit).
-- Справочный DDL для ручного развёртывания (в dev таблица создаётся
-- ddl-auto=update из JPA-модели EntityChangeLogEntity).

CREATE TABLE IF NOT EXISTS entity_change_log (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    changed_at    TIMESTAMP NOT NULL,
    change_type   VARCHAR(10) NOT NULL,   -- INSERT | UPDATE | DELETE
    entity        VARCHAR(200) NOT NULL,
    entity_id     VARCHAR(100) NOT NULL,
    record_code   VARCHAR(200),           -- historical code; NULL for legacy/unavailable data
    record_name   VARCHAR(500),           -- historical name captured at the event
    payload_version INT,                 -- NULL = unversioned; current writer explicitly supplies 2
    user_id       VARCHAR(100),
    trace_id      VARCHAR(40),            -- request trace; may contain several operations
    operation_id  VARCHAR(64),            -- confirmed operation identity; NULL for legacy/unknown
    instance_id   VARCHAR(256),
    run_id        VARCHAR(256),
    field_count   INT,                    -- число изменённых полей (для грида без разбора JSON)
    payload       JSONB NOT NULL          -- [{"field":"price","old":"100","new":"150"}, ...]
);

CREATE INDEX IF NOT EXISTS ix_ecl_entity ON entity_change_log (entity, entity_id, changed_at DESC);
CREATE INDEX IF NOT EXISTS ix_ecl_user   ON entity_change_log (user_id, changed_at DESC);
-- DG2-12.2: period selection and deterministic ordering before JSON predicates.
CREATE INDEX IF NOT EXISTS ix_ecl_time_id ON entity_change_log (changed_at, id);
