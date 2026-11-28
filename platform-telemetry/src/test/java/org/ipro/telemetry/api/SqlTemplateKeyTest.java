package org.ipro.telemetry.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SqlTemplateKeyTest {

    @Test void fixesTheKeyFormatAndCanonicalizesOrdinaryFormatting() {
        assertThat(SqlTemplateKey.from(" SELECT\n1  "))
                .isEqualTo("v1:1fe25c751e17b7819eed88218bfd08449b1c92571dea324d231df57ad124f18d");
        assertThat(SqlTemplateKey.from("SELECT a, b FROM T WHERE ( a = 1 ) AND b = 'Value'"))
                .isEqualTo(SqlTemplateKey.from("select a,b from t where(a=1) and b='Value'"));
    }

    @Test void preservesQuotedIdentifiersAndExplicitConditions() {
        assertThat(SqlTemplateKey.from("SELECT \"A\"\"One\" FROM t WHERE quoted = 'It''s A'"))
                .isEqualTo(SqlTemplateKey.from("select \"A\"\"One\" from T where quoted='It''s A'"))
                .isNotEqualTo(SqlTemplateKey.from("select \"a\"\"One\" from t where quoted='It''s A'"))
                .isNotEqualTo(SqlTemplateKey.from("select \"A\"\"One\" from t where quoted='It''s B'"));
        assertThat(SqlTemplateKey.from("select id from t where status=1"))
                .isNotEqualTo(SqlTemplateKey.from("select id from t where status=2"))
                .isNotEqualTo(SqlTemplateKey.from("select id from t where status=?"));
    }

    @Test void preservesOperatorBoundariesAndNewlinesBetweenSqlStrings() {
        assertThat(SqlTemplateKey.from("select a * @b from t"))
                .isNotEqualTo(SqlTemplateKey.from("select a *@b from t"));
        assertThat(SqlTemplateKey.from("select 'foo'\n'bar'"))
                .isEqualTo(SqlTemplateKey.from("select 'foo'\r\n  'bar'"))
                .isNotEqualTo(SqlTemplateKey.from("select 'foo' 'bar'"));
    }

    @Test void usesExactTextForAmbiguousSyntaxIncludingDollarQuotesAndComments() {
        assertThat(SqlTemplateKey.from("select $tag$A  B$tag$"))
                .isNotEqualTo(SqlTemplateKey.from("select $tag$A B$tag$"));
        assertThat(SqlTemplateKey.from("select /*+ Index(t index_a) */ id from t"))
                .isNotEqualTo(SqlTemplateKey.from("select /*+ Index(t index_b) */ id from t"));
        assertThat(SqlTemplateKey.from("select E'one\\'two'"))
                .isNotEqualTo(SqlTemplateKey.from("select E'one\\'TWO'"));
    }

    @Test void unknownSqlHasNoKey() {
        assertThat(SqlTemplateKey.from(null)).isNull();
        assertThat(SqlTemplateKey.from(" \n\t")).isNull();
    }
}
