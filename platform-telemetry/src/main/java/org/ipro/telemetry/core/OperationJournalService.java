package org.ipro.telemetry.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.ipro.telemetry.api.OperationJournal;
import org.springframework.data.domain.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** SQL grouping precedes filtering of operation outcomes, counting and pagination. */
public final class OperationJournalService implements OperationJournal {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final JdbcTemplate traceJdbc;
    private final TransactionTemplate traceSnapshot;
    private volatile String traceIdentity;
    private static final String GROUP_KEYS = "op_key, instance_key, run_key, legacy_key";
    private static final String RELATED = "(k.op_key=o.op_key OR (k.op_key IS NULL AND o.op_key IS NULL))"
            + " AND (k.instance_key=o.instance_key OR (k.instance_key IS NULL AND o.instance_key IS NULL))"
            + " AND (k.run_key=o.run_key OR (k.run_key IS NULL AND o.run_key IS NULL))"
            + " AND (k.legacy_key=o.legacy_key OR (k.legacy_key IS NULL AND o.legacy_key IS NULL))";
    private static final String PRIORITY = "CASE event_type WHEN 'ACTION' THEN 0 WHEN 'PERF_METHOD' THEN 1 WHEN 'TRACE' THEN 2 ELSE 3 END";
    private static final String DENIED = "event_type = 'SECURITY' AND level = 'WARN' AND "
            + "(diagnostic_code IS NOT NULL OR operation IN ('rls:denied','ui:access-denied','c5:denied','auth:loginFailed'))";
    private static final String OUTCOME = "CASE WHEN " + DENIED + " THEN 3 WHEN level = 'ERROR' OR event_type = 'ERROR' THEN 4 "
            + "WHEN level = 'WARN' AND event_type IN ('ACTION','PERF_METHOD','PERF_SQL','TRACE') THEN 1 ELSE 0 END";
    private static final String CTE = """
            WITH matched AS (
              SELECT id, NULLIF(TRIM(operation_id),'') AS op_key, NULLIF(TRIM(instance_id),'') AS instance_key,
                     NULLIF(TRIM(run_id),'') AS run_key,
                     CASE WHEN NULLIF(TRIM(operation_id),'') IS NULL THEN id END AS legacy_key
              FROM operation_log WHERE %s
            ), candidates AS (
              SELECT op_key,instance_key,run_key,legacy_key,MIN(id) AS matched_id
              FROM matched GROUP BY op_key,instance_key,run_key,legacy_key
            ), keyed AS (
              SELECT l.id,event_type,level,started_at,duration_ms,trace_id,user_id,operation,entity,entity_id,
                     sql_count,sql_total_ms,n1,error_message,diagnostic_code,occurrence_id,build,
                     c.op_key,c.instance_key,c.run_key,c.legacy_key,c.matched_id AS evidence_id
              FROM candidates c JOIN operation_log l ON
                ((c.op_key IS NOT NULL AND NULLIF(TRIM(l.operation_id),'')=c.op_key
                  AND (NULLIF(TRIM(l.instance_id),'')=c.instance_key OR (NULLIF(TRIM(l.instance_id),'') IS NULL AND c.instance_key IS NULL))
                  AND (NULLIF(TRIM(l.run_id),'')=c.run_key OR (NULLIF(TRIM(l.run_id),'') IS NULL AND c.run_key IS NULL)))
                 OR (c.legacy_key=l.id))
            ), grouped AS (
              SELECT %s,
                     COALESCE(MIN(CASE WHEN event_type='ACTION' THEN id END),
                              MIN(CASE WHEN event_type='PERF_METHOD' THEN id END),
                              MIN(CASE WHEN event_type='TRACE' THEN id END), MIN(id)) AS primary_id,
                     MIN(evidence_id) AS matched_id,
                     MAX(%s) AS outcome_rank,
                     MAX(CASE WHEN n1 THEN 1 ELSE 0 END) AS has_n1,
                     COUNT(*) AS event_count,
                     MAX(CASE WHEN event_type = 'ACTION' OR level = 'ERROR' OR event_type = 'ERROR'
                              OR (%s) OR (level = 'WARN' AND event_type IN ('PERF_METHOD','PERF_SQL'))
                              THEN 1 ELSE 0 END) AS is_action_problem
              FROM keyed GROUP BY %s
            ), operations AS (
              SELECT k.*,g.matched_id,g.outcome_rank,g.has_n1,g.event_count,g.is_action_problem
              FROM grouped g JOIN keyed k ON k.id=g.primary_id WHERE g.matched_id IS NOT NULL %s
            )
            """;
    private static final Map<String,String> SORTS = Map.ofEntries(
            Map.entry("startedAt","started_at"), Map.entry("id","id"), Map.entry("category","event_type"),
            Map.entry("user","user_id"), Map.entry("operation","operation"), Map.entry("entity","entity"),
            Map.entry("durationMs","duration_ms"), Map.entry("outcome","outcome_rank"),
            Map.entry("sqlCount","sql_count"), Map.entry("sqlTotalMs","sql_total_ms"));

    public OperationJournalService(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
        snapshot = new TransactionTemplate(new JdbcTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        traceJdbc = new JdbcTemplate(jdbc.getDataSource()); traceJdbc.setQueryTimeout(2);
        traceSnapshot = new TransactionTemplate(snapshot.getTransactionManager());
        traceSnapshot.setReadOnly(true); traceSnapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        traceSnapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); traceSnapshot.setTimeout(3);
    }

    private String traceIdentity() {
        String identity = traceIdentity;
        if (identity == null) {
            identity = traceJdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>) connection ->
                    TelemetrySqlDialect.detect(connection).traceEvidenceIdentity());
            traceIdentity = identity;
        }
        return identity;
    }
    @Override public Optional<SavedTrace> findTrace(UUID sessionKey, UUID windowId) {
        requireAdmin(); Objects.requireNonNull(sessionKey); Objects.requireNonNull(windowId);
        return traceSnapshot.execute(status -> traceJdbc.query(
                traceLookupSql(traceIdentity()),
                (r,i) -> new SavedTrace(r.getLong("id"), instant(r,"started_at"), r.getString("operation"),
                        r.getObject("duration_ms",Double.class)), sessionKey.toString(), windowId).stream().findFirst());
    }
    static String traceLookupSql(String identity) {
        return "SELECT id,started_at,operation,duration_ms FROM operation_log WHERE " + identity
                + " ORDER BY started_at DESC,id DESC FETCH FIRST 1 ROW ONLY";
    }
    @Override public Optional<Details> traceDetails(UUID sessionKey, UUID windowId, long eventId, Pageable eventsPage) {
        requireAdmin(); Objects.requireNonNull(sessionKey); Objects.requireNonNull(windowId); validatePage(eventsPage);
        if (eventId < 1) throw new IllegalArgumentException("Invalid TRACE event ID");
        return traceSnapshot.execute(status -> {
            var keys = traceJdbc.query("SELECT operation_id,instance_id,run_id FROM operation_log WHERE " + traceIdentity() + " AND id=?",
                    (r,i) -> new Key(r.getString(1),r.getString(2),r.getString(3),
                            r.getString(1) == null || r.getString(1).isBlank() ? eventId : null), sessionKey.toString(), windowId, eventId);
            return keys.isEmpty() ? Optional.empty() : loadDetails(keys.getFirst(), eventsPage, eventId, true);
        });
    }

    @Override public Page<Row> search(Filter filter, Pageable pageable) {
        requireAdmin(); validatePage(pageable); Objects.requireNonNull(filter);
        var params = new ArrayList<Object>();
        String cte = cte(filter, params);
        String order = order(pageable.getSort());
        return snapshot.execute(status -> {
            long count = jdbc.queryForObject(cte + " SELECT COUNT(*) FROM operations", Long.class, params.toArray());
            var pageParams = new ArrayList<>(params); pageParams.add(pageable.getOffset()); pageParams.add(pageable.getPageSize());
            var rows = jdbc.query(cte + " SELECT * FROM operations ORDER BY " + order
                    + " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY", this::mapRow, pageParams.toArray());
            return new PageImpl<>(rows, pageable, count);
        });
    }

    @Override public Optional<Details> details(Key key, Pageable eventsPage) {
        requireAdmin(); validatePage(eventsPage); Objects.requireNonNull(key);
        return snapshot.execute(status -> loadDetails(key, eventsPage, null));
    }

    @Override public Optional<Position> locate(Filter filter, Sort sort, Key key) {
        requireAdmin();Objects.requireNonNull(filter);Objects.requireNonNull(sort);Objects.requireNonNull(key);
        var params=new ArrayList<Object>();String base=cte(filter,params);String ordering=order(sort);
        String predicate=keyPredicate(key,params);
        return snapshot.execute(status->{
            var rows=jdbc.query(base+", positioned AS (SELECT operations.*, ROW_NUMBER() OVER (ORDER BY "+ordering+")-1 AS row_index,"
                    +" COUNT(*) OVER () AS row_total FROM operations) SELECT * FROM positioned WHERE "+predicate,
                    (r,i)->new Position(mapRow(r,i),r.getLong("row_index"),r.getLong("row_total")),params.toArray());
            return rows.stream().findFirst();
        });
    }

    @Override public Optional<Details> detailsForEvent(long eventId, Pageable eventsPage) {
        requireAdmin(); validatePage(eventsPage);
        if (eventId < 1) throw new IllegalArgumentException("Invalid eventId");
        return snapshot.execute(status -> {
            var keys = jdbc.query("SELECT operation_id,instance_id,run_id FROM operation_log WHERE id=?", (r,i) -> {
                String operationId = r.getString(1);
                return new Key(operationId, r.getString(2), r.getString(3),
                        operationId == null || operationId.isBlank() ? eventId : null);
            }, eventId);
            return keys.isEmpty() ? Optional.empty() : loadDetails(keys.getFirst(), eventsPage, eventId);
        });
    }

    private Optional<Details> loadDetails(Key key, Pageable eventsPage, Long preferredEventId) {
        return loadDetails(key, eventsPage, preferredEventId, false);
    }
    private Optional<Details> loadDetails(Key key, Pageable eventsPage, Long preferredEventId, boolean exactPayload) {
            var params = new ArrayList<Object>();
            String predicate = keyPredicate(key, params);
            String cte = template(predicate, "");
            var rows = jdbc.query(cte + " SELECT * FROM operations", this::mapRow, params.toArray());
            if (rows.isEmpty()) return Optional.empty();
            var row = rows.getFirst();
            var eventParams = new ArrayList<>(params); eventParams.add(eventsPage.getOffset()); eventParams.add(eventsPage.getPageSize());
            var events = jdbc.query(cte + " SELECT k.* FROM keyed k JOIN operations o ON " + RELATED
                    + " ORDER BY k.started_at,k.id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY", (r,i) -> new Event(
                    r.getLong("id"),r.getString("event_type"),r.getString("level"),instant(r,"started_at"),
                    r.getString("operation"),r.getString("user_id"),r.getString("trace_id"),r.getString("diagnostic_code"),
                    r.getString("occurrence_id"),r.getString("error_message")), eventParams.toArray());
            // An explicit event entry preserves its source; otherwise TRACE wins. Never merge payloads.
            var payloadParams = new ArrayList<>(params);
            String preferred = "";
            String exact = "";
            if (exactPayload) {
                exact = " AND l.id=?"; payloadParams.add(preferredEventId);
            } else if (preferredEventId != null) {
                preferred = "CASE WHEN l.id=? THEN 0 ELSE 1 END,";
                payloadParams.add(preferredEventId);
            }
            var payload = jdbc.query(cte + " SELECT l.id,l.payload FROM operation_log l JOIN keyed k ON l.id=k.id"
                    + " JOIN operations o ON " + RELATED + " WHERE l.payload IS NOT NULL AND TRIM(l.payload)<>''" + exact
                    + " ORDER BY " + preferred + "CASE WHEN l.event_type='TRACE' THEN 0 ELSE 1 END," + PRIORITY.replace("event_type", "l.event_type") + ",l.id"
                    + " OFFSET 0 ROWS FETCH NEXT 1 ROWS ONLY", (r,i)-> new AbstractMap.SimpleImmutableEntry<>(r.getLong(1),r.getString(2)),payloadParams.toArray());
            return Optional.of(new Details(row,payload.isEmpty()?null:payload.getFirst().getKey(),
                    payload.isEmpty()?null:payload.getFirst().getValue(),new PageImpl<>(events,eventsPage,row.eventCount())));
    }

    private static String keyPredicate(Key key, List<Object> params) {
        if (key.eventId()!=null) { params.add(key.eventId()); return "legacy_key=?"; }
        params.add(key.operationId());
        var p = new StringBuilder("op_key=?");
        if (key.instanceId()==null) p.append(" AND instance_key IS NULL");
        else {p.append(" AND instance_key=?");params.add(key.instanceId());}
        if (key.runId()==null) p.append(" AND run_key IS NULL");
        else {p.append(" AND run_key=?");params.add(key.runId());}
        return p.toString();
    }

    private static String cte(Filter f,List<Object> params) {
        StringBuilder evidence=new StringBuilder("1=1");
        if(f.from()!=null){evidence.append(" AND started_at>=?");params.add(Timestamp.from(f.from()));}
        if(f.to()!=null){evidence.append(" AND started_at<?");params.add(Timestamp.from(f.to()));}
        equal(evidence,params,"event_type",f.category());
        if (f.scope() != null) {
            equal(evidence,params,"user_id",f.scope().user());
            equal(evidence,params,"session_id",f.scope().sessionKey());
            equal(evidence,params,"instance_id",f.scope().instanceId());
            equal(evidence,params,"run_id",f.scope().runId());
            equal(evidence,params,"operation_id",f.scope().operationId());
        }
        contains(evidence,params,"user_id",f.user()); contains(evidence,params,"operation",f.operation());
        contains(evidence,params,"entity",f.entity()); equal(evidence,params,"trace_id",f.traceId());
        if(f.exactId()!=null){evidence.append(" AND (op_key=? OR trace_id=? OR diagnostic_code=? OR occurrence_id=?)");
            for(int i=0;i<4;i++)params.add(f.exactId());}
        if(f.text()!=null){
            evidence.append(" AND ("); boolean first=true;
            for(String column:List.of("operation","user_id","entity","entity_id","error_message","diagnostic_code","op_key","trace_id")){
                if(!first)evidence.append(" OR ");first=false;
                evidence.append("LOWER(").append(column).append(") LIKE ? ESCAPE '!'"); params.add(like(f.text()));
            } evidence.append(")");
        }
        var group=new StringBuilder();
        if(f.mode()==Mode.ACTIONS_AND_PROBLEMS)group.append(" AND is_action_problem=1");
        if(f.outcome()!=null){group.append(" AND outcome_rank=?");params.add(rank(f.outcome()));}
        if(f.minDurationMs()!=null){group.append(" AND duration_ms>=?");params.add(f.minDurationMs());}
        if(f.n1Only())group.append(" AND has_n1=1");
        return template(evidence.toString(),group.toString());
    }
    private static String template(String predicate,String group) {
        // Predicates run against stored rows before witness expansion and aggregation.
        String stored=predicate.replace("legacy_key=?","(id=? AND NULLIF(TRIM(operation_id),'') IS NULL)")
                .replace("op_key","NULLIF(TRIM(operation_id),'')")
                .replace("instance_key","NULLIF(TRIM(instance_id),'')")
                .replace("run_key","NULLIF(TRIM(run_id),'')")
                .replace("legacy_key","CASE WHEN NULLIF(TRIM(operation_id),'') IS NULL THEN id END");
        return CTE.formatted(stored,GROUP_KEYS,OUTCOME,DENIED,GROUP_KEYS,group);
    }
    private static void equal(StringBuilder sql,List<Object> p,String c,String v){if(v!=null){sql.append(" AND ").append(c).append("=?");p.add(v);}}
    private static void contains(StringBuilder sql,List<Object> p,String c,String v){if(v!=null){sql.append(" AND LOWER(").append(c).append(") LIKE ? ESCAPE '!'");p.add(like(v));}}
    private static String like(String v){return "%"+v.toLowerCase(Locale.ROOT).replace("!","!!").replace("%","!%").replace("_","!_")+"%";}
    private static int rank(Outcome o){return switch(o){case ERROR->4;case DENIED->3;case SLOW->2;case WARNING->1;case OK->0;};}
    private static Outcome outcome(int n){return switch(n){case 4->Outcome.ERROR;case 3->Outcome.DENIED;case 2->Outcome.SLOW;case 1->Outcome.WARNING;default->Outcome.OK;};}
    private Row mapRow(ResultSet r,int i)throws SQLException{
        Long legacy=r.getObject("legacy_key",Long.class);
        return new Row(new Key(r.getString("op_key"),r.getString("instance_key"),r.getString("run_key"),legacy),
                r.getLong("id"),r.getLong("matched_id"),instant(r,"started_at"),r.getString("event_type"),r.getString("user_id"),
                r.getString("operation"),r.getString("entity"),r.getString("entity_id"),r.getObject("duration_ms",Double.class),
                r.getObject("sql_count",Integer.class),r.getObject("sql_total_ms",Double.class),outcome(r.getInt("outcome_rank")),
                r.getInt("has_n1")==1,r.getLong("event_count"),r.getString("trace_id"),r.getString("diagnostic_code"),
                r.getString("build"),r.getString("error_message"));
    }
    private static Instant instant(ResultSet r,String c)throws SQLException{var t=r.getTimestamp(c);return t==null?null:t.toInstant();}
    private static String order(Sort sort){
        var terms=new ArrayList<String>();
        for(var o:sort){String c=SORTS.get(o.getProperty());if(c==null)throw new IllegalArgumentException("Unsupported sort: "+o.getProperty());
            terms.add("CASE WHEN "+c+" IS NULL THEN 1 ELSE 0 END");terms.add(c+(o.isAscending()?" ASC":" DESC"));}
        if(terms.isEmpty())terms.add("started_at DESC");terms.add("id DESC");return String.join(",",terms);
    }
    private static void validatePage(Pageable p){if(p==null||p.isUnpaged()||p.getPageSize()<1||p.getPageSize()>200||p.getOffset()<0)throw new IllegalArgumentException("Page size must be 1..200; offset must be nonnegative");}
    private static void requireAdmin(){var a=SecurityContextHolder.getContext().getAuthentication();
        if(a==null||!a.isAuthenticated()||a instanceof org.springframework.security.authentication.AnonymousAuthenticationToken
                ||"anonymousUser".equals(a.getPrincipal())||a.getAuthorities().stream().noneMatch(g->"ROLE_ADMIN".equals(g.getAuthority())))
            throw new AccessDeniedException("Operation journal requires ROLE_ADMIN");}
}
