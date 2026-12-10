package org.ipro.telemetry.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.HashSet;

import org.ipro.telemetry.api.FieldHistory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Read-only доступ к журналу изменений полей (entity_change_log) для UI
 * (этап 10): строки с фильтрами, payload по id (список изменённых полей).
 * <p>
 * Доступ — только ROLE_ADMIN (та же политика, что у JournalQueryService):
 * payload содержит чувствительные значения полей.
 */
public final class FieldAuditQueryService implements FieldHistory {

    private static final String CHANGE_COLUMNS =
            "id, changed_at, change_type, entity, entity_id, user_id, trace_id, field_count, record_code, record_name, payload_version, operation_id, instance_id, run_id";

    private final JdbcTemplate jdbc;
    private volatile ReadAccess readAccess;
    private record ReadAccess(FieldAuditSearchSql sql,TransactionTemplate snapshot) { }
    private static final Map<String,String> SORTS=Map.ofEntries(
            Map.entry("id","id"),Map.entry("changedAt","changed_at"),Map.entry("changeType","change_type"),
            Map.entry("entity","entity"),Map.entry("entityId","entity_id"),Map.entry("userId","user_id"),
            Map.entry("recordCode","record_code"),Map.entry("recordName","record_name"),
            Map.entry("fieldCount","field_count"),Map.entry("traceId","trace_id"));
    private static final String HISTORY_COLUMNS=CHANGE_COLUMNS+", CASE WHEN payload IS NULL THEN 0 ELSE 1 END AS payload_available";

    public FieldAuditQueryService(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc,"jdbc");
    }

    @Override public Optional<Range> range(String entity,String entityId) {
        requireAdmin();
        var filter=new Filter(null,null,entity,entityId,null,java.util.Set.of(),null,null,null,null,null,null);
        if(filter.entity()==null||filter.entityId()==null)throw new IllegalArgumentException("Supply a record key");
        var access=access();var where=where(filter,access.sql());
        return access.snapshot().execute(status->jdbc.query("SELECT MIN(changed_at) first_time,MAX(changed_at) last_time,COUNT(*) history_total FROM entity_change_log l WHERE "+where.sql(),r->{
            if(!r.next()||r.getLong("history_total")==0)return Optional.<Range>empty();
            return Optional.of(new Range(r.getTimestamp("first_time").toInstant(),r.getTimestamp("last_time").toInstant(),r.getLong("history_total")));
        },where.arguments().toArray()));
    }

    @Override public Optional<Position> locate(Filter filter,Sort sort,long eventId,int step) {
        requireAdmin();Objects.requireNonNull(filter,"filter");Objects.requireNonNull(sort,"sort");
        if(eventId<1||step < -1||step>1)throw new IllegalArgumentException("Invalid history position");
        String ordering=order(sort);var access=access();var where=where(filter,access.sql());
        return access.snapshot().execute(status->{
            var args=new ArrayList<>(where.arguments());args.add(eventId);args.add(step);
            String sql="WITH ranked AS (SELECT "+HISTORY_COLUMNS+",ROW_NUMBER() OVER(ORDER BY "+ordering+")-1 AS history_index,COUNT(*) OVER() AS history_total FROM entity_change_log l WHERE "+where.sql()
                +") SELECT r.* FROM ranked r WHERE r.history_index=(SELECT a.history_index FROM ranked a WHERE a.id=?)+?";
            var rows=jdbc.query(sql,(r,i)->new Position(historyRow(r),r.getLong("history_index"),r.getLong("history_total")),args.toArray());
            return rows.stream().findFirst();
        });
    }

    @Override public Page<Row> search(Filter filter,Pageable pageable) {
        requireAdmin();Objects.requireNonNull(filter,"filter");validatePage(pageable);
        String ordering=order(pageable.getSort());
        var access=access();var where=where(filter,access.sql());
        return access.snapshot().execute(status->{
            long total=total(where);
            var args=new ArrayList<>(where.arguments());args.add(pageable.getOffset());args.add(pageable.getPageSize());
            var rows=jdbc.query("SELECT "+HISTORY_COLUMNS+" FROM entity_change_log l WHERE "+where.sql()
                    +" ORDER BY "+ordering+" OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",(r,i)->historyRow(r),args.toArray());
            return new PageImpl<>(rows,pageable,total);
        });
    }

    @Override public List<Row> fetch(Filter filter,Pageable pageable) {
        requireAdmin();Objects.requireNonNull(filter,"filter");validatePage(pageable);
        String ordering=order(pageable.getSort());var access=access();var where=where(filter,access.sql());
        return access.snapshot().execute(status->{
            var args=new ArrayList<>(where.arguments());args.add(pageable.getOffset());args.add(pageable.getPageSize());
            return List.copyOf(jdbc.query("SELECT "+HISTORY_COLUMNS+" FROM entity_change_log l WHERE "+where.sql()
                +" ORDER BY "+ordering+" OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",(r,i)->historyRow(r),args.toArray()));
        });
    }

    @Override public List<String> options(Option option,String text,java.util.Set<String> labelMatches,int offset,int limit) {
        requireAdmin();Objects.requireNonNull(option,"option");Objects.requireNonNull(labelMatches,"labelMatches");
        if(offset<0||limit<1||limit>200||labelMatches.size()>1000)throw new IllegalArgumentException("Invalid history options range");
        if(text!=null&&text.length()>512)throw new IllegalArgumentException("History options text exceeds limit");
        if(labelMatches.stream().anyMatch(key->key==null||key.length()>200))throw new IllegalArgumentException("Invalid history option key");
        String column=option==Option.ENTITY?"l.entity":"l.user_id";var adapter=access().sql();
        var terms=new ArrayList<String>();var args=new ArrayList<Object>();
        if(text!=null&&!text.isBlank()){
            var contains=adapter.textContains(column,text.strip());terms.add(contains.sql());args.addAll(contains.arguments());
        }
        if(!labelMatches.isEmpty()){
            var exacts=new ArrayList<String>();
            for(String key:labelMatches.stream().sorted().toList()){
                if(key==null||key.length()>200)throw new IllegalArgumentException("Invalid history option key");
                var exact=adapter.exact(column,key);exacts.add(exact.sql());args.addAll(exact.arguments());
            }
            terms.add("("+String.join(" OR ",exacts)+")");
        }
        String where=terms.isEmpty()?"": " AND ("+String.join(" OR ",terms)+")";
        args.add(offset);args.add(limit);
        return List.copyOf(jdbc.query("SELECT DISTINCT "+column+" AS option_key FROM entity_change_log l WHERE "+column
            +" IS NOT NULL AND "+column+"<>''"+where+" ORDER BY option_key OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",(r,i)->r.getString(1),args.toArray()));
    }

    @Override public long count(Filter filter) {
        requireAdmin();Objects.requireNonNull(filter,"filter");
        var access=access();var where=where(filter,access.sql());
        return access.snapshot().execute(status->total(where));
    }

    @Override public Optional<Details> details(long eventId) {
        requireAdmin();if(eventId<1)throw new IllegalArgumentException("Invalid history event ID");
        access();
        var rows=jdbc.query("SELECT "+HISTORY_COLUMNS+", payload FROM entity_change_log l WHERE l.id=?",
                (r,i)->new Details(historyRow(r),r.getString("payload")),eventId);
        return rows.stream().findFirst();
    }

    @Override public Map<Long,Summary> summaries(List<Long> eventIds) {
        requireAdmin();Objects.requireNonNull(eventIds,"eventIds");
        var ids=new ArrayList<>(eventIds);
        if(ids.size()>200 || ids.stream().anyMatch(id->id==null || id<1) || new HashSet<>(ids).size()!=ids.size())
            throw new IllegalArgumentException("History summary batch requires at most 200 distinct positive IDs");
        if(ids.isEmpty())return Map.of();
        access();
        var result=new java.util.LinkedHashMap<Long,Summary>();
        for(long id:ids)result.put(id,FieldHistorySummaries.unavailable(id,SummaryState.MISSING));
        String placeholders=String.join(",",java.util.Collections.nCopies(ids.size(),"?"));
        jdbc.query("SELECT id,payload_version,payload FROM entity_change_log WHERE id IN ("+placeholders+")",
                (r,i)-> {
                    long id=r.getLong("id");
                    Integer version=r.getObject("payload_version")==null?null:r.getInt("payload_version");
                    result.put(id,FieldHistorySummaries.read(id,version,r.getString("payload")));
                    return id;
                },ids.toArray());
        return java.util.Collections.unmodifiableMap(result);
    }

    private long total(FieldAuditSearchSql.Predicate where) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM entity_change_log l WHERE "+where.sql(),Long.class,where.arguments().toArray());
    }

    private ReadAccess access() {
        var current=readAccess;if(current!=null)return current;
        synchronized(this) {
            current=readAccess;if(current!=null)return current;
            var dialect=jdbc.execute((ConnectionCallback<TelemetrySqlDialect>)c->TelemetrySqlDialect.detect(c));
            var adapter=dialect.requireHistorySearch();
            var snapshot=dialect.requireHistoryReadPolicy().template(Objects.requireNonNull(jdbc.getDataSource(),"dataSource"));
            current=new ReadAccess(adapter,snapshot);readAccess=current;return current;
        }
    }

    private static FieldAuditSearchSql.Predicate where(Filter f,FieldAuditSearchSql sql) {
        var terms=new ArrayList<String>();var args=new ArrayList<Object>();terms.add("1=1");
        if(f.from()!=null){terms.add("l.changed_at>=?");args.add(java.sql.Timestamp.from(f.from()));}
        if(f.to()!=null){terms.add("l.changed_at<?");args.add(java.sql.Timestamp.from(f.to()));}
        if(f.entity()!=null)add(terms,args,sql.exact("l.entity",f.entity()));
        if(f.entityId()!=null)add(terms,args,sql.exact("l.entity_id",f.entityId()));
        if(f.userId()!=null)add(terms,args,sql.exact("l.user_id",f.userId()));
        if(f.traceId()!=null)add(terms,args,sql.exact("l.trace_id",f.traceId()));
        if(!f.actions().isEmpty()) {
            var alternatives=new ArrayList<String>();
            f.actions().stream().sorted().forEach(action->add(alternatives,args,sql.exact("l.change_type",action.name())));
            terms.add("("+String.join(" OR ",alternatives)+")");
        }
        if(f.recordCode()!=null)add(terms,args,sql.textContains("l.record_code",f.recordCode()));
        if(f.recordName()!=null)add(terms,args,sql.textContains("l.record_name",f.recordName()));
        if(f.fieldPath()!=null || f.valueText()!=null)add(terms,args,sql.fieldValue("l",f.fieldPath(),f.valueText()));
        if(f.quickText()!=null) {
            var meta=new ArrayList<String>();
            for(String column:List.of("entity","entity_id","record_code","record_name","user_id","trace_id"))
                add(meta,args,sql.textContains("l."+column,f.quickText()));
            var payload=sql.quick("l",f.quickText());args.addAll(payload.arguments());
            // Metadata can satisfy quick search without parsing unrelated malformed details.
            terms.add("(CASE WHEN ("+String.join(" OR ",meta)+") THEN 1 WHEN "+payload.sql()+" THEN 1 ELSE 0 END)=1");
        }
        if(f.expression()!=null)add(terms,args,metadata(f.expression(),sql));
        return new FieldAuditSearchSql.Predicate(String.join(" AND ",terms),args);
    }

    private static FieldAuditSearchSql.Predicate metadata(FieldHistory.Expression expression,FieldAuditSearchSql sql){
        if(expression instanceof FieldHistory.Group group){
            var terms=new ArrayList<String>();var args=new ArrayList<Object>();
            for(var child:group.children())add(terms,args,metadata(child,sql));
            return new FieldAuditSearchSql.Predicate("("+String.join(group.any()?" OR ":" AND ",terms)+")",args);
        }
        var c=(FieldHistory.Condition)expression;
        if(c.field()==FieldHistory.MetadataField.RECORD){
            boolean negative=c.comparison()==FieldHistory.Comparison.NE||c.comparison()==FieldHistory.Comparison.NOT_CONTAINS||c.comparison()==FieldHistory.Comparison.IS_NULL;
            var terms=new ArrayList<String>();var args=new ArrayList<Object>();
            for(var field:List.of(FieldHistory.MetadataField.RECORD_CODE,FieldHistory.MetadataField.RECORD_NAME)){
                var term=metadata(new FieldHistory.Condition(field,c.comparison(),c.values()),sql);
                terms.add(negative&&c.comparison()!=FieldHistory.Comparison.IS_NULL?"("+(field==FieldHistory.MetadataField.RECORD_CODE?"l.record_code":"l.record_name")+" IS NULL OR "+term.sql()+")":term.sql());args.addAll(term.arguments());
            }
            return new FieldAuditSearchSql.Predicate((negative&&c.comparison()!=FieldHistory.Comparison.IS_NULL?"(l.record_code IS NOT NULL OR l.record_name IS NOT NULL) AND ":"")+"("+String.join(negative?" AND ":" OR ",terms)+")",args);
        }
        String column="l."+switch(c.field()){
            case RECORD_CODE->"record_code";case RECORD_NAME->"record_name";case ENTITY_ID->"entity_id";case USER_ID->"user_id";
            case ENTITY->"entity";case TRACE_ID->"trace_id";case ACTION->"change_type";case CHANGED_AT->"changed_at";default->throw new IllegalArgumentException("Unknown metadata field");};
        boolean date=c.field()==FieldHistory.MetadataField.CHANGED_AT;
        String left=date?column:sql.folded(column);
        var args=new ArrayList<Object>();
        for(String value:c.values())args.add(date?java.sql.Timestamp.from(Instant.parse(value)):FieldAuditSearchValues.lower(value));
        String result=switch(c.comparison()){
            case IS_NULL->column+" IS NULL";case IS_NOT_NULL->column+" IS NOT NULL";
            case EQ->left+"=?";case NE->left+"<>?";
            case GT->left+">?";case GE->left+">=?";case LT->left+"<?";case LE->left+"<=?";
            case BETWEEN->left+" BETWEEN ? AND ?";
            case IN->left+" IN ("+String.join(",",java.util.Collections.nCopies(args.size(),"?"))+")";
            case CONTAINS,NOT_CONTAINS,STARTS_WITH,ENDS_WITH->{
                String escaped=((String)args.getFirst()).replace("!","!!").replace("%","!%").replace("_","!_");
                args.set(0,(c.comparison()==FieldHistory.Comparison.STARTS_WITH?"":"%")+escaped+(c.comparison()==FieldHistory.Comparison.ENDS_WITH?"":"%"));
                yield left+(c.comparison()==FieldHistory.Comparison.NOT_CONTAINS?" NOT LIKE ? ESCAPE '!'":" LIKE ? ESCAPE '!'");
            }
        };
        return new FieldAuditSearchSql.Predicate(result,args);
    }

    private static void add(List<String> terms,List<Object> args,FieldAuditSearchSql.Predicate predicate) {
        terms.add(predicate.sql());args.addAll(predicate.arguments());
    }

    private static void validatePage(Pageable page) {
        if(page==null || page.isUnpaged() || page.getPageSize()<1 || page.getPageSize()>200 || page.getOffset()<0)
            throw new IllegalArgumentException("History page size must be 1..200 and offset nonnegative");
        try {Math.addExact(page.getOffset(),page.getPageSize());}
        catch(ArithmeticException overflow){throw new IllegalArgumentException("History offset overflow",overflow);}
    }

    private static String order(Sort sort) {
        Objects.requireNonNull(sort,"sort");var terms=new ArrayList<String>();var seen=new HashSet<String>();
        for(var item:sort) {
            String column=SORTS.get(item.getProperty());
            if(column==null || !seen.add(item.getProperty()) || item.isIgnoreCase() || item.getNullHandling()==Sort.NullHandling.NULLS_FIRST)
                throw new IllegalArgumentException("Unsupported history sort: "+item);
            terms.add("CASE WHEN l."+column+" IS NULL THEN 1 ELSE 0 END");
            terms.add("l."+column+(item.isAscending()?" ASC":" DESC"));
        }
        if(terms.isEmpty())terms.add("l.changed_at DESC");
        if(!seen.contains("id"))terms.add("l.id DESC");
        return String.join(",",terms);
    }

    private Row historyRow(ResultSet r) throws SQLException {
        var old=mapRow(r);
        return new Row(old.id(),old.changedAt(),old.changeType(),old.entity(),old.entityId(),old.userId(),old.traceId(),
                old.fieldCount(),old.recordCode(),old.recordName(),old.payloadVersion(),r.getInt("payload_available")==1,
                old.operationId(),old.instanceId(),old.runId());
    }

    /** Фильтр выборки журнала изменений (все условия необязательны). */
    public record ChangeFilter(
            String entity,
            String entityId,
            String userId,
            Instant from,
            Instant to,
            int limit) {
    }

    /** Строка журнала изменений (без payload — он берётся по id). */
    public record ChangeRow(
            long id,
            Instant changedAt,
            String changeType,
            String entity,
            String entityId,
            String userId,
            String traceId,
            Integer fieldCount,
            String recordCode,
            String recordName,
            Integer payloadVersion, String operationId, String instanceId, String runId) {
        public ChangeRow(long id,Instant changedAt,String changeType,String entity,String entityId,
                         String userId,String traceId,Integer fieldCount,String recordCode,String recordName,Integer payloadVersion) {
            this(id,changedAt,changeType,entity,entityId,userId,traceId,fieldCount,recordCode,recordName,payloadVersion,null,null,null);
        }
        /** Existing callers may supply a row with no captured labels/version. */
        public ChangeRow(long id,Instant changedAt,String changeType,String entity,String entityId,
                         String userId,String traceId,Integer fieldCount) {
            this(id,changedAt,changeType,entity,entityId,userId,traceId,fieldCount,null,null,null);
        }
    }

    public List<ChangeRow> queryChanges(ChangeFilter filter) {
        requireAdmin();
        StringBuilder sql = new StringBuilder("SELECT " + CHANGE_COLUMNS
                + " FROM entity_change_log WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (filter.entity() != null && !filter.entity().isBlank()) {
            sql.append(" AND entity = ?");
            params.add(filter.entity().trim());
        }
        if (filter.entityId() != null && !filter.entityId().isBlank()) {
            sql.append(" AND entity_id = ?");
            params.add(filter.entityId().trim());
        }
        if (filter.userId() != null && !filter.userId().isBlank()) {
            sql.append(" AND user_id ILIKE ?");
            params.add("%" + filter.userId().trim() + "%");
        }
        if (filter.from() != null) {
            sql.append(" AND changed_at >= ?");
            params.add(java.sql.Timestamp.from(filter.from()));
        }
        if (filter.to() != null) {
            sql.append(" AND changed_at < ?");
            params.add(java.sql.Timestamp.from(filter.to()));
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        params.add(filter.limit() <= 0 ? 500 : Math.min(filter.limit(), 2000));
        return jdbc.query(sql.toString(), (rs, rowNum) -> mapRow(rs), params.toArray());
    }

    /** payload_json записи (массив изменённых полей) или null. */
    public String payloadById(long id) {
        requireAdmin();
        List<String> payloads = jdbc.query(
                "SELECT payload FROM entity_change_log WHERE id = ?",
                (rs, rowNum) -> rs.getString(1), id);
        return payloads.isEmpty() ? null : payloads.get(0);
    }

    private void requireAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean admin = auth != null && auth.isAuthenticated()
                && !(auth instanceof org.springframework.security.authentication.AnonymousAuthenticationToken)
                && !"anonymousUser".equals(auth.getPrincipal()) && auth.getAuthorities().stream()
                .anyMatch(g -> "ROLE_ADMIN".equals(g.getAuthority()));
        if (!admin) {
            throw new AccessDeniedException("field audit access requires ROLE_ADMIN");
        }
    }

    private ChangeRow mapRow(ResultSet rs) throws SQLException {
        return new ChangeRow(
                rs.getLong("id"),
                rs.getTimestamp("changed_at") == null ? null : rs.getTimestamp("changed_at").toInstant(),
                rs.getString("change_type"),
                rs.getString("entity"),
                rs.getString("entity_id"),
                rs.getString("user_id"),
                rs.getString("trace_id"),
                rs.getObject("field_count") == null ? null : rs.getInt("field_count"),
                rs.getString("record_code"),rs.getString("record_name"),
                rs.getObject("payload_version") == null ? null : rs.getInt("payload_version"),
                rs.getString("operation_id"),rs.getString("instance_id"),rs.getString("run_id"));
    }
}
