# ДГ2-12.8 — интеграционная и объёмная приёмка серверного поиска истории

Дата: **01.12.2026**, Europe/Moscow. Статус: **12.8 выполнен; этап ДГ2-12 завершён**.

Основание: [общий план v2, ДГ2-12](../../plans/diagnostics-rework-work-plan-v2.md#дг2-12-серверный-поиск-и-страницы-истории),
[контракт поиска](../../plans/diagnostics-history-search-contract.md),
протоколы [12.3](diagnostics-dg2-12-3-20261201.md), [12.4](diagnostics-dg2-12-4-20261201.md),
[12.5](diagnostics-dg2-12-5-20261201.md), [12.6](diagnostics-dg2-12-6-20261201.md),
[12.7](diagnostics-dg2-12-7-20261201.md).

## 1. Что добавлено

Новый приёмочный тест
`src/test/java/org/ipro/telemetry/core/FieldHistorySearchAcceptanceIT.java`
на H2 и PostgreSQL. Производственный код, схема, DDL и UI не изменялись.
Тест строит **100 011 событий**: 100 000 строк объёмной выборки и 11 специальных
событий (цель поиска, маска, два старых payload, удалённая запись, две исторические
подписи переименования, четыре события вокруг границ суток MSK).
EXPLAIN ANALYZE снимается с **фактического SQL сервиса**, перехваченного JDBC-пробой,
а не с отдельно написанного запроса.

## 2. Корректность

| Сценарий | Результат |
| --- | --- |
| Страница и количество | Для каждого фильтра `search().totalElements == count()`; страницы 50+50 не пересекаются; offset 2000 даёт 50 строк; offset за концом — пустая страница с прежним total |
| Результат за первыми 2000 | Цель — самое старое событие; при 100 000 более новых строк поиск по `status=Черновик` возвращает именно её, а страница 2000 общего списка её не содержит |
| Оба значения | `status=Черновик` и `status=Согласован` дают по одному событию; `status=Срочно` — 0; поиск значения без выбранного поля также работает |
| Сочетания фильтров | период + entity + entityId + user + action + recordCode + recordName + fieldPath + valueText + quickText + traceId дают 1; замена action или traceId — 0 |
| Границы суток MSK | `[2026-12-01 00:00, 2026-12-02 00:00)` включает событие ровно в начале, исключает ровно в конце; события до и после периода отсечены |
| Удалённая запись | событие удалённой записи находится по entity/id, историческому имени и коду; payload доступен; бизнес-таблицы не читаются |
| Переименование | события «Прежнее имя» и «Новое имя» находятся по своим сохранённым подписям независимо от текущего состояния записи |
| Маскирование | путь `secret` находится; `HIDDEN-REF`, `HIDDEN-NAME`, `HIDDEN-` и литерал `***` не находятся ни значением, ни быстрым поиском |
| Старый payload | скалярный legacy и промежуточный rows без версии/подписей находятся по полю и значению; `payload_version` остаётся null; JSON не переписывается |
| Доступ без администратора | ROLE_USER и anonymous получают `AccessDeniedException` на count/search/details/summaries (включая пустой пакет) **до JDBC**: счётчик SQL равен нулю |

Отдельно проверено, что SQL сервиса обращается только к `entity_change_log`
и не содержит `setting_value` или других бизнес-таблиц.

Соответствие условиям C01–C20 контракта: C01/C02/C07/C11/C12/C15/C18 — этот прогон;
C03–C06/C08/C10/C16 — корпус 56 сценариев и H2/PostgreSQL-адаптеры 12.3–12.4;
C09/C20 — проверки сокращения, счётчиков и сводок 12.4/12.7 (совместно с 06.6–06.8);
C13/C14/C17 — страницы, сортировка, снимок и валидация 12.5; C19 — совместимость
HistoryPanel 12.6 и повторная проверка в объединённом прогоне 12.8.

## 3. Число запросов

На объёмной выборке 100 000 строк:

| Операция | SELECT |
| --- | --- |
| `count` | 1 `COUNT` |
| `search` | 2: `COUNT` + страница |
| `details` | 1 |
| `summaries` (пакет до 200 ID) | 1 |

Число запросов `search` не зависит от размера страницы 1/50/200. Вызов summaries
на страницу добавляет один SELECT; итого экран истории — 3 SELECT, как зафиксировано
в 12.7. N+1 по строкам нет.

## 4. EXPLAIN ANALYZE и стоимость

Планы сохранены в `work/diagnostics-dg2-12-8/`:

- `explain-postgresql-structured.txt`
- `explain-postgresql-text.txt`
- `explain-h2-structured.txt`
- `explain-h2-text.txt`

### PostgreSQL, структурная страница

Период 60 секунд + entity на 100 000 строк:

```text
Limit (cost=0.29..8.31 rows=1) (actual time=0.034..0.083 rows=50)
  -> Index Scan Backward using ix_ecl_time_id on entity_change_log l
       Index Cond: (changed_at >= ... AND changed_at < ...)
       Filter: ((entity)::text = 'Bulk'::text)
Execution Time: 0.143 ms
```

Использован индекс периода `ix_ecl_time_id`; полного Seq Scan нет.

### PostgreSQL, %текст%

Быстрый поиск `after-target` по всей таблице:

```text
Limit (cost=0.29..2644618.14 rows=50) (actual time=7002.227..7002.246 rows=1)
  -> Index Scan Backward using ix_ecl_time_id on entity_change_log l
       Filter: (CASE WHEN (lower(entity) LIKE ... OR ...) THEN 1
                     WHEN (SubPlan 4) THEN 1 ELSE 0 END = 1)
       Rows Removed by Filter: 100010
       SubPlan 4 ... loops=100011
Execution Time: 7003.282 ms
```

Тот же индекс используется только для порядка/отбора кандидатов. Предикат
`%текст%` и разбор JSON выполняются для каждой строки: 100 010 строк отброшено
фильтром, SubPlan выполнен 100 011 раз. В другом прогоне на той же машине
Execution Time составил 2 369.762 мс; разброс объясняется загрузкой машины.

### H2, та же выборка

```text
structured: ix_ecl_entity, scanCount 100001, ~75 мс
text:       ix_ecl_time_id, scanCount 100012, ~927 мс
```

H2-планы приводятся как фактический `EXPLAIN ANALYZE` объёмной выборки, но не
объявляются обещанием производительности. H2 для широкого entity-фильтра
просматривает весь индекс (scanCount 100 001), поэтому ускорение здесь не
заявляется.

### Почему это не B-tree по тексту

В PostgreSQL каталог `pg_indexes` для `entity_change_log` содержит только
первичный ключ, `ix_ecl_time_id`, `ix_ecl_entity`, `ix_ecl_user`; ни одно
определение индекса не ссылается на `payload`. В H2 метаданные индексов также
не содержат `payload`. Обычный B-tree не ускоряет `%текст%`: поиск проверяет
предикат по сохранённому JSON каждой строки-кандидата. Отдельный поисковый
механизм/проекция не вводились; вопрос остаётся открытым только при доказанной
необходимости на рабочем объёме.

Измеренная стоимость редкого поиска на 100 011 событий: сервисный вызов
count+page — примерно 3.7–11.8 с, один EXPLAIN ANALYZE — 2.37–7.0 с
(разброс между прогонами). Это соответствует согласованной допустимости
нескольких секунд для редкого поиска; обещанием времени отклика не является.

## 5. Команды и результаты

Модуль приложения, только H2:

```powershell
$env:JAVA_HOME='C:/Program Files/Axiom/AxiomJDK-21'
& 'C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd' `
  -B -o -f pom.xml '-Dtest=FieldHistorySearchAcceptanceIT' `
  '-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar' `
  '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-03-m2' `
  '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository' test
```

Результат: **BUILD SUCCESS; Tests run: 2, Failures: 0, Errors: 0, Skipped: 1**
(PostgreSQL-сценарий пропущен без переменной стенда). Лог:
`work/diagnostics-dg2-12-8-h2.log`.

Изолированный PostgreSQL и объединённый целевой набор 12.5–12.8:

```powershell
& ./work/diagnostics-review-20261201/check-postgresql.ps1 `
  -Tests 'FieldHistorySearchAcceptanceIT,FieldHistoryPersistenceIT,FieldHistorySummariesPersistenceIT,HistoryGridAdapterPersistenceIT,HistoryGridAdapterTest,HistoryPanelCompatibilityTest,FieldHistoryTest,FieldHistorySummariesTest,PlatformApiBaselineTest,PlatformPublicSurfaceTest' `
  -LogName dg2-12-8-completion.log
```

Результат: **BUILD SUCCESS; Tests run: 30, Failures: 0, Errors: 0, Skipped: 0**,
Maven 2:43. Оба продукта вывели `FIELD_HISTORY_ACCEPTANCE ... events=100011
pageCount=1 pageSelects=1 detailsSelects=1 summariesSelects=1`; 12.5–12.7
повторили свои проверки без изменений. Отдельный прогон только нового класса:
2 теста, 0 ошибок, PostgreSQL 3:19. Логи:
`work/diagnostics-review-20261201/dg2-12-8-completion.log`,
`dg2-12-8-integration.log`.

Временный PostgreSQL работал только на loopback, остановлен и удалён скриптом;
рабочая БД не использовалась. Стендовый скрипт дополнительно поправлен:
готовность определяется через `pg_isready`, а предупреждение JVM в stderr больше
не прерывает Maven. Это изменение относится только к локальному стенду, не к
проверяемому коду.

## 6. Ограничения

- Microsoft SQL Server не реализовывался и не проверялся; ограничение архитектуры
  из 12.3–12.5 сохраняется.
- 100 011 событий — приёмочный объём, а не нагрузочная приёмка и не обещание
  времени отклика. EXPLAIN ANALYZE снят на временной PostgreSQL 17.10.
- H2-планы информационные; вывод об индексе периода сделан по PostgreSQL.
- Старая история остаётся тестовой; backfill/переписывание не выполнялись.
- HistoryPanel ещё не переключён на новый API; это ДГ2-13.
- Полный набор тестов проекта и визуальная приёмка не запускались.
  Коммит/push не выполнялись.
