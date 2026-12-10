package org.ipro.telemetry.core;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Internal H2 SQL callback. Reads saved data only; never loads entities or exposes JSON metadata. */
public final class FieldAuditSearchValues {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));
    private FieldAuditSearchValues() { }

    /** H2 metadata text comparison uses the same Unicode mapping as payload search. */
    public static boolean containsText(String saved,String condition) {
        return contains(saved,lower(clean(condition)));
    }
    /** H2 metadata comparisons use the same simple Unicode folding as payload search. */
    public static String lowerText(String value){return lower(value);}

    record Fragment(String path, String section, String text) { }

    /** Invoked by the explicitly installed IPRO_HISTORY_MATCH alias in the H2 server JVM. */
    public static boolean matches(String payload, String field, String value, String quick) throws SQLException {
        field=clean(field); value=clean(value); quick=clean(quick);
        if(field==null && value==null && quick==null)return true;
        var fragments=extract(payload);
        String path=field, needle=lower(value), text=lower(quick);
        boolean fieldValue=path==null && needle==null || fragments.stream().anyMatch(f ->
                (path==null || path.equals(f.path()) || path.equals(f.section())) && contains(f.text(),needle));
        boolean general=text==null || fragments.stream().anyMatch(f -> contains(f.path(),text)||contains(f.text(),text));
        return fieldValue && general;
    }

    static List<Fragment> extract(String payload) throws SQLException {
        try {
            JsonNode root=payload==null?null:JSON.readTree(payload);
            if(root==null || !root.isArray())throw new SQLException("History payload must be a JSON array", "22023");
            List<Fragment> fragments=new ArrayList<>();
            for(JsonNode item:root) {
                String field=string(item.get("field"));
                if(field==null || field.isBlank())continue;
                boolean section=item.has("rows")||item.has("added")||item.has("removed")||item.has("changed");
                if(!section){field(fragments,item,field,null);continue;}
                fragments.add(new Fragment(field,null,null));
                if(!item.path("rows").isArray())continue;
                for(JsonNode row:item.path("rows")) {
                    for(String key:List.of("id","lineNumber","code","name")) {
                        String header=scalar(row.get(key));
                        if(header!=null && !header.equals("***"))fragments.add(new Fragment(null,null,header));
                    }
                    if(!row.path("changes").isArray())continue;
                    for(JsonNode change:row.path("changes")) {
                        String child=string(change.get("field"));
                        if(child!=null && !child.isBlank())field(fragments,change,field+"."+child,field);
                    }
                }
            }
            return List.copyOf(fragments);
        } catch(com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new SQLException("Unreadable history JSON", "22023", invalid);
        }
    }

    private static void field(List<Fragment> out,JsonNode change,String path,String section) {
        out.add(new Fragment(path,section,null));
        for(String side:List.of("old","new")) {
            JsonNode meta=change.get(side+"Value");
            // Present but unknown metadata is not permission to search the raw value.
            String kind=meta==null?null:string(meta.get("kind"));
            String display=scalar(change.get(side));
            boolean allowed=meta==null ? !"***".equals(display)
                    : List.of("SCALAR","REFERENCE","EMPTY").contains(kind==null?"":kind);
            if(!allowed)continue;
            if(display!=null)out.add(new Fragment(path,section,display));
            JsonNode reference=change.path(side+"Reference");
            for(String key:List.of("id","code","name")) {
                String label=scalar(reference.get(key));
                if(label!=null && !label.equals("***"))out.add(new Fragment(path,section,label));
            }
        }
    }

    static String clean(String value) {
        if(value==null || value.isBlank())return null;
        value=value.strip();
        if(value.length()>512)throw new IllegalArgumentException("History search condition exceeds 512 characters");
        return value;
    }
    private static String string(JsonNode value){return value!=null && value.isTextual()?value.textValue():null;}
    private static String scalar(JsonNode value){
        if(value==null)return null;
        if(value.isNumber())return value.decimalValue().toPlainString();
        return value.isTextual()||value.isBoolean()?value.asText():null;
    }
    // Unicode simple case mapping, matching PostgreSQL pg_c_utf8 (no language/context rules).
    static String lower(String value){
        if(value==null)return null;
        var result=new StringBuilder();value.codePoints().map(Character::toLowerCase).forEach(result::appendCodePoint);
        return result.toString();
    }
    private static boolean contains(String haystack,String needle){return needle==null || haystack!=null && lower(haystack).contains(needle);}
}
