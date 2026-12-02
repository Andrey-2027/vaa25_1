package org.ip.views.admin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

class QueryTextFormatterTest {
    @Test void laysOutClausesWithoutChangingAliasesOrProtectedText() {
        String raw = "select t.id, 'where  x,''select''' as original, \"from  x\" from schema_name.table_name t where t.id = ? order by t.id";
        var formatted = QueryTextFormatter.format(raw);
        assertThat(formatted.formatted()).isTrue();
        assertThat(formatted.text()).contains("\nfrom", "\nwhere", "'where  x,''select'''", "\"from  x\"", "schema_name.table_name t");
        assertThat(QueryTextFormatter.format(formatted.text()).text()).isEqualTo(formatted.text());
    }
    @ParameterizedTest
    @ValueSource(strings = {
            "select $body$select  x; -- hi\n from z$body$, $$a  b$$ from t",
            "select E'a\\\'  b', E'c\\\\d' from t",
            "select `a  b`, [c  d]]e], \"f  g\" from t",
            "select a /* nested /* where  */ select */ from t -- tail  x\r\nwhere a = :id::bigint",
            "with x as (select a, b from t where a = ?) select x.a from x left outer join y on x.a=y.a",
            "select payload->>'key', ?::text, $1 from t where a>=1 and b!=2 -- last comment"
    })
    void preservesAllNonWhitespaceAndIsStable(String raw) {
        var formatted = QueryTextFormatter.format(raw);
        assertThat(formatted.limitation()).isNull();
        assertThat(formatted.text().replaceAll("\\s", "")).isEqualTo(raw.replaceAll("\\s", ""));
        assertThat(QueryTextFormatter.format(formatted.text()).text()).isEqualTo(formatted.text());
        if(raw.contains("-- tail")) assertThat(formatted.text()).contains("-- tail  x\r\n");
        if(raw.contains("$body$")) assertThat(formatted.text()).contains("$body$select  x; -- hi\n from z$body$", "$$a  b$$");
        if(raw.contains("/* nested")) assertThat(formatted.text()).contains("/* nested /* where  */ select */");
    }
    @ParameterizedTest
    @ValueSource(strings = {"select 'incomplete", "select /* incomplete", "select $x$incomplete", "select (x from t", "select x) from t", "select 'a\\b' from t"})
    void fallsBackToExactOriginalForUnsafeOrIncompleteFragments(String raw) {
        var result = QueryTextFormatter.format(raw);
        assertThat(result.text()).isEqualTo(raw);
        assertThat(result.formatted()).isFalse();
        assertThat(result.limitation()).isNotBlank();
    }
    @Test void emptyAndLongTextStayBoundedByTheSavedInput() {
        assertThat(QueryTextFormatter.format(null).text()).isEmpty();
        assertThat(QueryTextFormatter.format("  ").text()).isEqualTo("  ");
        String literal="'"+"a  b".repeat(16000)+"'";
        assertThat(QueryTextFormatter.format("select "+literal+" from t").text()).contains(literal);
    }
}
