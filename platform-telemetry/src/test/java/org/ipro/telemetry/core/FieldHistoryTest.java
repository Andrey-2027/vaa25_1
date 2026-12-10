package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistory.Action;
import org.ipro.telemetry.api.FieldHistory.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class FieldHistoryTest {
    @Test void filtersValidateAndOwnTheirNormalizedValues() {
        var actions=new HashSet<>(Set.of(Action.UPDATE));
        var filter=new Filter(null,null," Doc "," 1 "," user ",actions," ",null," field "," value "," quick "," trace ");
        actions.add(Action.DELETE);
        assertThat(filter.actions()).containsExactly(Action.UPDATE);
        assertThatThrownBy(()->filter.actions().add(Action.INSERT)).isInstanceOf(UnsupportedOperationException.class);
        assertThat(filter.entity()).isEqualTo("Doc");assertThat(filter.recordCode()).isNull();assertThat(filter.fieldPath()).isEqualTo("field");
        assertThatThrownBy(()->new Filter(Instant.EPOCH,Instant.EPOCH,null,null,null,null,null,null,null,null,null,null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new Filter(null,null,"x".repeat(201),null,null,null,null,null,null,null,null,null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new Filter(null,null,null,null,null,null,null,null,null,"x".repeat(513),null,null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void everyReadPathRejectsUnauthenticatedAnonymousAndNonAdminBeforeJdbc() {
        var jdbc=mock(JdbcTemplate.class);var service=new FieldAuditQueryService(jdbc);
        var previous=SecurityContextHolder.getContext();
        var adminRole=List.of(new SimpleGrantedAuthority("ROLE_ADMIN"));
        var unauthenticated=new UsernamePasswordAuthenticationToken("user","unused",adminRole);unauthenticated.setAuthenticated(false);
        List<Authentication> denied=new ArrayList<>();denied.add(null);denied.add(unauthenticated);
        denied.add(new AnonymousAuthenticationToken("test","anonymousUser",adminRole));
        denied.add(new UsernamePasswordAuthenticationToken("reader","unused",List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        try {
            for(var auth:denied) {
                var context=SecurityContextHolder.createEmptyContext();context.setAuthentication(auth);SecurityContextHolder.setContext(context);
                assertThatThrownBy(()->service.search(Filter.all(),PageRequest.of(0,20))).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->service.count(Filter.all())).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->service.range("Document","1")).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->service.locate(Filter.all(),Sort.unsorted(),1,0)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->service.fetch(Filter.all(),PageRequest.of(0,20))).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->service.options(FieldHistory.Option.ENTITY,"",Set.of(),0,20)).isInstanceOf(AccessDeniedException.class);

                assertThatThrownBy(()->service.details(1)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->service.summaries(List.of(1L))).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->service.summaries(List.of())).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->service.payloadById(1)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->service.queryChanges(new FieldAuditQueryService.ChangeFilter(null,null,null,null,null,20))).isInstanceOf(AccessDeniedException.class);
            }
            verifyNoInteractions(jdbc);
        } finally {SecurityContextHolder.setContext(previous);}
    }

    @Test void invalidPageAndSortFailBeforeJdbcEvenForAdmin() {
        var jdbc=mock(JdbcTemplate.class);var service=new FieldAuditQueryService(jdbc);
        var previous=SecurityContextHolder.getContext();var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken("admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        SecurityContextHolder.setContext(context);
        try {
            for(var sort:List.of(Sort.by("summary"),Sort.by("id; DROP TABLE entity_change_log"),Sort.by(Sort.Order.asc("id").ignoreCase()),
                    Sort.by(Sort.Order.asc("recordName").nullsFirst()),Sort.by("id","id")))
                assertThatThrownBy(()->service.search(Filter.all(),PageRequest.of(0,20,sort))).isInstanceOf(IllegalArgumentException.class);
            for(long offset:new long[]{-1,Long.MAX_VALUE}) {
                var page=mock(Pageable.class);when(page.isUnpaged()).thenReturn(false);when(page.getPageSize()).thenReturn(20);when(page.getOffset()).thenReturn(offset);
                assertThatThrownBy(()->service.search(Filter.all(),page)).isInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(()->service.search(Filter.all(),Pageable.unpaged())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->service.search(Filter.all(),PageRequest.of(0,201))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->service.details(0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->service.range("", "1")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->service.locate(Filter.all(),Sort.by("id; DROP TABLE entity_change_log"),1,0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->service.locate(Filter.all(),Sort.unsorted(),0,0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->service.locate(Filter.all(),Sort.unsorted(),1,2)).isInstanceOf(IllegalArgumentException.class);
            assertThat(service.summaries(List.of())).isEmpty();
            for(var ids:List.of(List.of(0L),List.of(-1L),List.of(1L,1L),
                    java.util.stream.LongStream.rangeClosed(1,201).boxed().toList(),java.util.Arrays.asList(1L,null)))
                assertThatThrownBy(()->service.summaries(ids)).isInstanceOf(IllegalArgumentException.class);
            verifyNoInteractions(jdbc);
        } finally {SecurityContextHolder.setContext(previous);}
    }
}
