package testsupport.history;

import org.ipro.metadata.annotation.TableSectionMetadata;

/**
 * Фикстуры метаданных секций для HistoryDetailsPanelTest.
 *
 * <p>Лежат вне пакета {@code org.ip}: {@code new SectionMetadataRegistry("org.ip", ...)}
 * сканирует classpath и принял бы вложенные тестовые классы за настоящие разделы, у которых
 * владелец не перечисляет строки в {@code @TableSections}.</p>
 */
public final class HistorySectionFixtures {
    private HistorySectionFixtures() {
    }

    public static class Owner {
    }

    @TableSectionMetadata(parentEntity = Owner.class, parentField = "owner",
        title = "Одинаковое длинное название раздела", order = 1)
    public static class Early {
    }

    @TableSectionMetadata(parentEntity = Owner.class, parentField = "owner",
        title = "Одинаковое длинное название раздела", order = 2)
    public static class Late {
    }
}
