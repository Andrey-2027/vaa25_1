package org.ip.views.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import java.util.List;
import org.ipro.telemetry.core.FieldAuditQueryService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

class HistoryPanelCompatibilityTest {
    @Test void oldViewerPreservesScalarValuesAndSectionCountersInExtendedArray() throws Exception {
        var service=mock(FieldAuditQueryService.class);when(service.queryChanges(any())).thenReturn(List.of());
        var panel=new HistoryPanel(service);
        String legacy="[{\"field\":\"price\",\"old\":\"1\",\"new\":\"2\"},{\"field\":\"Rows\",\"added\":2,\"removed\":1,\"changed\":3}]";
        var json=new ObjectMapper().readTree(legacy);
        ((ObjectNode)json.get(0)).putObject("oldValue").put("kind","SCALAR").put("type","NUMBER");
        ((ObjectNode)json.get(0)).putObject("newValue").put("kind","SCALAR").put("type","NUMBER");
        ((ObjectNode)json.get(0)).putObject("capture").put("omittedRows",5).put("payloadTruncated",true);
        ((ObjectNode)json.get(1)).putArray("rows").addObject().put("id","10").put("action","INSERT");
        List<?> oldRows=ReflectionTestUtils.invokeMethod(panel,"parseDiff",legacy);
        List<?> newRows=ReflectionTestUtils.invokeMethod(panel,"parseDiff",json.toString());
        assertThat(newRows).isEqualTo(oldRows).hasSize(2);
        assertThat(ReflectionTestUtils.getField(newRows.getFirst(),"oldValue")).isEqualTo("1");
        assertThat(ReflectionTestUtils.getField(newRows.getFirst(),"newValue")).isEqualTo("2");
        assertThat(ReflectionTestUtils.getField(newRows.getLast(),"newValue")).isEqualTo("добавлено: 2, удалено: 1, изменено: 3");
        // The metadata remains inside its real element, never a fake field in the old grid.
        verify(service).queryChanges(any());verifyNoMoreInteractions(service);
    }
}
