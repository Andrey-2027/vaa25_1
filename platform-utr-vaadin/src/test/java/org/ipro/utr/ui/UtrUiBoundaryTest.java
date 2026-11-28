package org.ipro.utr.ui;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;

class UtrUiBoundaryTest {
    @Test void screenUsesTheSharedCoreAndNoApplicationFormsOrReportRenderer() throws Exception {
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (var file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                assertThat(Files.readString(file)).doesNotContain("import org.ip.", "import org.ipro.form.",
                        "ProjectionListForm", "net.sf.jasperreports", "net.sf.dynamicreports", "@ComponentScan");
            }
        }
        assertThat(Files.readString(Path.of("src/main/java/org/ipro/utr/ui/UtrEditorPanel.java")))
                .contains("new QueryGridPanel", "QueryGridSpec.Subject.REPORT");
    }
}
