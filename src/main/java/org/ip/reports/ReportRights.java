package org.ip.reports;

import org.ipro.rls.RlsDimension;
import org.ipro.rls.RlsDimensionKind;

/**
 * Права доступа к отчётам и отчётным операциям.
 *
 * <p>Маркер без {@code @Subsystem}: плитку в меню не создаёт, но измерение
 * попадает в реестр RLS — грант на него выдаётся через существующий
 * админ-экран грантов (по образцу SETTINGS:*).</p>
 */
public final class ReportRights {
    public static final String UTR = "REPORTS:UTR";
    public static final String UNIDR = "REPORTS:UNIDR";
    public static final String UTR_DOCUMENT = "REPORTS:UTR_DOCUMENT";
    public static final String UNIDR_DOCUMENT = "REPORTS:UNIDR_DOCUMENT";

    private ReportRights() {
    }

    /**
     * Доступ к REST-эндпоинту произвольного JPQL-превью
     * ({@code POST /api/report-jpql/preview}): без этого права любой
     * аутентифицированный пользователь мог бы выполнять произвольные
     * SELECT-запросы мимо каталога шаблонов (план ReportJR-Jpql-Plan.md,
     * Ф3/Р5 — «аутентифицирован» недостаточно).
     */
    @RlsDimension(value = "REPORTS:JPQL_PREVIEW", kind = RlsDimensionKind.CHECK_ONLY)
    public interface JpqlPreview {}

    /** Право создания UTR также сохраняет возможность менять свои отчёты. */
    @RlsDimension(value = UTR, kind = RlsDimensionKind.CHECK_ONLY)
    public interface Utr {}

    @RlsDimension(value = UNIDR, kind = RlsDimensionKind.CHECK_ONLY)
    public interface UniDr {}

    public static boolean isDocument(String key) {
        return UTR_DOCUMENT.equals(key) || UNIDR_DOCUMENT.equals(key);
    }

    public static boolean isCreation(String key) {
        return UTR.equals(key) || UNIDR.equals(key);
    }
}
