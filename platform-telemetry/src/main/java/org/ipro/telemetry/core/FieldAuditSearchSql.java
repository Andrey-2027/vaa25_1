package org.ipro.telemetry.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Internal, parameterized payload predicates. Product selection belongs to TelemetrySqlDialect. */
abstract class FieldAuditSearchSql {
    static FieldAuditSearchSql postgresql(){return new PostgreSql();}
    static FieldAuditSearchSql h2(){return new H2();}

    record Predicate(String sql,List<Object> arguments) {
        Predicate {arguments=Collections.unmodifiableList(new ArrayList<>(arguments));}
    }

    final Predicate predicate(String alias,String field,String value,String quick) {
        if(alias==null || !alias.matches("[A-Za-z][A-Za-z0-9_]*"))throw new IllegalArgumentException("Invalid history SQL alias");
        field=FieldAuditSearchValues.clean(field);value=FieldAuditSearchValues.clean(value);quick=FieldAuditSearchValues.clean(quick);
        if(field==null && value==null && quick==null)return new Predicate("1=1",List.of());
        return payloadPredicate(alias,field,value,quick);
    }

    // A SQL WHERE condition and bound JDBC arguments, not a database boolean DTO or JSONB API.
    // A future SQL Server adapter implements this seam without adopting H2's Java callback.
    abstract Predicate payloadPredicate(String alias,String field,String value,String quick);

    abstract Predicate textContains(String column,String text);

    /** Case mapping shared with textContains(), including PostgreSQL's explicit Unicode collation. */
    String folded(String column){column(column);return "LOWER("+column+")";}

    // Future adapters with a case-insensitive database collation must override exact().
    Predicate exact(String column,String text){column(column);return new Predicate(column+"=?",List.of(text));}

    static void column(String value){
        if(value==null || !value.matches("[A-Za-z][A-Za-z0-9_]*\\.[A-Za-z][A-Za-z0-9_]*"))
            throw new IllegalArgumentException("Invalid history SQL column");
    }

    // Metadata quick-search is ORed with payload quick-search by the service; field/value remains AND.
    final Predicate fieldValue(String alias,String field,String value){return predicate(alias,field,value,null);}
    final Predicate quick(String alias,String text){return predicate(alias,null,null,text);}

    private static final class PostgreSql extends FieldAuditSearchSql {

    @Override String folded(String column){column(column);return "LOWER("+column+" COLLATE pg_catalog.\"pg_c_utf8\")";}

    @Override Predicate textContains(String column,String text) {
        column(column);
        return new Predicate("LOWER("+column+" COLLATE pg_catalog.\"pg_c_utf8\") LIKE ? ESCAPE '!'",List.of(pattern(text)));
    }

    // One row per permitted fragment, plus NULL-valued markers for changed fields/sections.
    // Keep side-policy and header-policy aligned with FieldAuditSearchValues, covered by a shared corpus.
    private static final String FRAGMENTS="""
            WITH roots AS (
              SELECT item FROM jsonb_array_elements(COALESCE(%s.payload,'null'::jsonb)) r(item)
            ), atoms AS (
              SELECT item AS change,item->>'field' AS path,NULL::text AS section FROM roots
              WHERE jsonb_typeof(item->'field')='string' AND btrim(item->>'field')<>''
                AND NOT (jsonb_exists(item,'rows') OR jsonb_exists(item,'added') OR jsonb_exists(item,'removed') OR jsonb_exists(item,'changed'))
              UNION ALL
              SELECT c.change,(item->>'field')||'.'||(c.change->>'field'),item->>'field'
              FROM roots CROSS JOIN LATERAL jsonb_array_elements(%s) r(row_doc)
              CROSS JOIN LATERAL jsonb_array_elements(%s) c(change)
              WHERE jsonb_typeof(item->'field')='string' AND btrim(item->>'field')<>''
                AND jsonb_typeof(c.change->'field')='string' AND btrim(c.change->>'field')<>''
            ), fragments AS (
              SELECT path,section,NULL::text AS text FROM atoms
              UNION ALL
              SELECT path,section,v.fragment #>> '{}' FROM atoms
              CROSS JOIN (VALUES ('old'),('new')) s(side)
              CROSS JOIN LATERAL (VALUES (change->side), (change->(side||'Reference')->'id'),
                (change->(side||'Reference')->'code'),(change->(side||'Reference')->'name')) v(fragment)
              WHERE jsonb_typeof(v.fragment) IN ('string','number','boolean')
                AND (CASE WHEN jsonb_exists(change,side||'Value')
                      THEN change->(side||'Value')->>'kind' IN ('SCALAR','REFERENCE','EMPTY')
                      ELSE COALESCE(change->>side,'')<>'***' END)
                AND (v.fragment IS NOT DISTINCT FROM change->side OR v.fragment #>> '{}' <> '***')
              UNION ALL
              SELECT item->>'field',NULL,NULL FROM roots
              WHERE jsonb_typeof(item->'field')='string' AND btrim(item->>'field')<>''
                AND (jsonb_exists(item,'rows') OR jsonb_exists(item,'added') OR jsonb_exists(item,'removed') OR jsonb_exists(item,'changed'))
              UNION ALL
              SELECT NULL,NULL,h.fragment #>> '{}' FROM roots
              CROSS JOIN LATERAL jsonb_array_elements(%s) r(row_doc)
              CROSS JOIN LATERAL (VALUES (row_doc->'id'),(row_doc->'lineNumber'),(row_doc->'code'),(row_doc->'name')) h(fragment)
              WHERE jsonb_typeof(item->'field')='string' AND btrim(item->>'field')<>''
                AND jsonb_typeof(h.fragment) IN ('string','number','boolean') AND h.fragment #>> '{}' <> '***'
            ) SELECT %s
            """;

    @Override Predicate payloadPredicate(String alias,String field,String value,String quick) {
        var args=new ArrayList<Object>();
        var filters=new ArrayList<String>();
        if(field!=null || value!=null) {
            var where=new ArrayList<String>();
            if(field!=null){where.add("(path=? OR section=?)");args.add(field);args.add(field);}
            if(value!=null){where.add("LOWER(text COLLATE pg_catalog.\"pg_c_utf8\") LIKE ? ESCAPE '!'");args.add(pattern(value));}
            filters.add("EXISTS (SELECT 1 FROM fragments WHERE "+String.join(" AND ",where)+")");
        }
        if(quick!=null) {
            filters.add("EXISTS (SELECT 1 FROM fragments WHERE LOWER(path COLLATE pg_catalog.\"pg_c_utf8\") LIKE ? ESCAPE '!' OR LOWER(text COLLATE pg_catalog.\"pg_c_utf8\") LIKE ? ESCAPE '!')");
            args.add(pattern(quick));args.add(pattern(quick));
        }
        String rows=array("item->'rows'"),changes=array("row_doc->'changes'");
        return new Predicate("("+FRAGMENTS.formatted(alias,rows,changes,rows,String.join(" AND ",filters))+")",args);
    }

    private static String array(String expression){return "CASE WHEN jsonb_typeof("+expression+")='array' THEN "+expression+" ELSE '[]'::jsonb END";}
    private static String pattern(String value){return "%"+FieldAuditSearchValues.lower(value).replace("!","!!").replace("%","!%").replace("_","!_")+"%";}
    }

    private static final class H2 extends FieldAuditSearchSql {
        @Override String folded(String column){column(column);return "IPRO_HISTORY_LOWER("+column+")";}
        @Override Predicate textContains(String column,String text) {
            column(column);return new Predicate("IPRO_HISTORY_CONTAINS("+column+",?)",List.of(text));
        }
        @Override Predicate payloadPredicate(String alias,String field,String value,String quick) {
            return new Predicate("IPRO_HISTORY_MATCH(CAST("+alias+".payload AS VARCHAR),?,?,?)",java.util.Arrays.asList(field,value,quick));
        }
    }
}
