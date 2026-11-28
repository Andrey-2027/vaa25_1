package org.ipro.query;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QueryMaterializationQuotaTest {
    @Test
    void limitsEachUserIndependentlyWithoutASharedServerLimit() {
        var quota = new QueryMaterializationQuota(4);
        var reservations = new java.util.ArrayList<QueryMaterializationQuota.Reservation>();
        try {
            for (var user : java.util.List.of("alice", "bob", "charlie")) {
                for (int index = 0; index < 4; index++) reservations.add(quota.acquire(user));
                assertThatThrownBy(() -> quota.acquire(user)).isInstanceOf(QueryReadRefusedException.class);
            }
            assertThat(quota.retainedResults()).isEqualTo(12);
            reservations.getFirst().close();
            reservations.getFirst().close();
            assertThat(quota.retainedResults()).isEqualTo(11);
            try (var alice = quota.acquire("alice")) {
                assertThat(quota.retainedResults()).isEqualTo(12);
            }
        } finally {
            reservations.forEach(QueryMaterializationQuota.Reservation::close);
        }
        assertThat(quota.retainedResults()).isZero();
    }
}
