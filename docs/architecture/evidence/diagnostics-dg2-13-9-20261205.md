# ДГ2-13.9 — политика согласованного чтения истории и подготовка к MS SQL

Дата: 05.12.2026. Технический протокол; ДГ2-13.10/13.12 и полная Р2 отдельно.
Рабочая БД не изменялась; реальный MS SQL, T-SQL, SNAPSHOT, драйвер и конкурентная
приёмка остаются будущему 17-8.

## Что изменено

До этапа уровень изоляции был зашит в SQL-адаптер: `FieldAuditSearchSql.snapshotIsolation()`
возвращал `SERIALIZABLE` по умолчанию и `REPEATABLE_READ` для PostgreSQL, а
`FieldAuditQueryService.access()` сам создавал `TransactionTemplate` с этим числом. Это
смешивало SQL-синтаксис, политику чтения и предположение, что любая СУБД выражает
согласованное чтение одним стандартным уровнем Spring.

Добавлен пакетно-приватный `HistoryReadPolicy` — заменяемая политика на один серверный
запрос:

- `PostgreSQL` — `REPEATABLE READ` (снимок для count и страницы);
- `H2` — `SERIALIZABLE`;
- остальные продукты — явный `IllegalStateException` с продуктом и версией.

Политика владеет созданием `TransactionTemplate`: `REQUIRES_NEW`, `readOnly`, выбранный
уровень. `TelemetrySqlDialect.requireHistoryReadPolicy()` выбирает её по продукту.
`FieldAuditQueryService.access()` один раз определяет диалект, получает SQL-адаптер и
шаблон политики; `search()` по-прежнему выполняет `COUNT(*)` и страницу в одной транзакции,
а `range`, `locate`, `count`, `fetch` оборачивают только свой серверный запрос. Публичный
контракт `FieldHistory`/`Page` и DDL не менялись; новых vendor-типов в строках UI нет —
ключи 13.7 остаются `String`, время — `Instant`.

`HistoryReadPolicy` намеренно не является простым `int`: будущий SQL Server-адаптер должен
сам реализовать SNAPSHOT-транзакцию (опция базы, `SET TRANSACTION ISOLATION LEVEL SNAPSHOT`,
поведение драйвера), а не переиспользовать уровень PostgreSQL/H2.

## Проверки

JDK: `C:/Program Files/Axiom/AxiomJDK-21`.
Maven: `C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd`.
Общие аргументы: `-B -o`, локальный репозиторий `target/diagnostics-dg2-13-1-m2`,
tail `C:/Users/strim/.m2/repository`.

1. `mvn -f platform-telemetry/pom.xml clean install` — **BUILD SUCCESS, 187 тестов,
   0 failures/errors/skips**, 1:03. `work/diagnostics-dg2-13-9-telemetry.log`.
   В `FieldAuditSearchValuesTest` добавлена проверка: PostgreSQL выбирает
   `READ_COMMITTED`-независимый `REPEATABLE_READ`, H2 — `SERIALIZABLE`, неизвестный
   продукт получает отказ и от SQL-адаптера, и от политики.

2. H2, `FieldHistoryPersistenceIT#h2HistorySearch` — **1 тест, 0 ошибок**,
   `work/diagnostics-dg2-13-9-history-h2.log`. Проверены прежние сценарии страницы,
   `snapshot` (вставка после `COUNT(*)` не меняет count/страницу одного `search`) и новые
   проверки очистки:
   - `readPolicyRestoresConnection`: внутри транзакции `autoCommit=false`, уровень политики;
     после намеренного исключения — `autoCommit=true`, прежний уровень, следующий
     `SELECT 1` работает;
   - `pooledReadLeavesCleanConnection`: Hikari с одной связью, после обычного чтения и после
     исключения следующая связь имеет `autoCommit=true`, `readOnly=false`,
     `TRANSACTION_READ_COMMITTED`; запрос выполняется.

3. Временный PostgreSQL 17.10, тот же `FieldHistoryPersistenceIT` —
   **2 теста (H2 + PostgreSQL), 0 failures/errors/skips**, 58 с,
   `work/diagnostics-dg2-13-9-history-pg.log`; `check-postgresql.ps1` сам остановил и удалил
   временный кластер. На PostgreSQL дополнительно подтверждён `readOnly=true` внутри
   транзакции; после исключения и возврата в Hikari состояние чистое.

4. `bootstrap-local-dependencies.ps1 -ValidateOnly` — exit 1 **только** на прежнем
   расхождении `platform-query` (`16ce4352…` в манифесте, `32317378…` в исходниках);
   `OK fingerprint: platform-telemetry` с новым значением
   `91606c4bd0f16c723b14a0f4cd9c377e3d646d8cc59da84478b9c7dfd1359f50`, 145 файлов.
   `work/diagnostics-dg2-13-9-validate.log`. Чужой hash не менялся.

Первый H2-прогон упал на проверке `Connection.isReadOnly()`: H2 принимает
`setReadOnly(true)`, но `isReadOnly()` возвращает `false`. Это ограничение H2, а не
отсутствие настройки политики; проверка read-only оставлена для PostgreSQL, для H2
проверяются `autoCommit`, уровень изоляции и очистка. После уточнения прогон зелёный.

## Оставшиеся зависимости от СУБД

- **JSON-предикаты:** PostgreSQL использует `jsonb_*`, `#>>`, `pg_c_utf8` и `jsonb_array_elements`;
  H2 — Java-функции `IPRO_HISTORY_MATCH/CONTAINS/LOWER` и `CAST(payload AS VARCHAR)`.
  MSSQL потребует отдельный payload-адаптер (`OPENJSON`/JSON-функции, collation и регистр),
  а не копию одного из этих выражений.
- **Запись/DDL/типы:** `entity_change_log.payload` — `jsonb` в PostgreSQL и H2 JSON-тип;
  скрипты `scripts/telemetry-history-*.sql` остаются диалектными. Новые поля 13.7
  (`operation_id/instance_id/run_id`) nullable и не выводятся в UI как vendor-типы.
- **Служебные запросы:** `range` (`MIN/MAX/COUNT`), `locate` (CTE/`ROW_NUMBER`/`COUNT OVER`),
  `search` (`OFFSET/FETCH`), `options` (`DISTINCT ... FETCH`), `summaries` (`IN`).
  `queryChanges` использует PostgreSQL-совместимый `ILIKE`; для MSSQL нужен отдельный
  регистронезависимый вариант или collation-контракт.
- **Collation/регистр:** PostgreSQL — явная `pg_c_utf8` в `folded/textContains`; H2 — свои
  функции; MSSQL должен определить collation и `exact()` для регистронезависимых колонок.
- **UTC:** `changed_at` передаётся `Timestamp.from(Instant)`, границы периода — UTC;
  отображение Москвы остаётся в UI. Диалект не должен подменять зону.
- **Изоляция:** PostgreSQL `REPEATABLE READ`, H2 `SERIALIZABLE`. Для MSSQL будущая политика
  обязана проверить `ALLOW_SNAPSHOT_ISOLATION`, уровень соединения, поведение драйвера и
  очистку состояния; текущие H2/PostgreSQL не являются доказательством поддержки MS SQL.

## Границы

Не выполнялись: реальный T-SQL, MS SQL SNAPSHOT, настройки/драйвер/пул SQL Server,
конкурентная приёмка 17-8, объём 100 011 событий и замеры 13.10, браузерная проверка
и пользовательская визуальная приёмка 13.12. UI и DDL не менялись. Журнал, реестр, lease
и retention не переписывались. Следующий подэтап — 13.10 после этой политики; полная
поддержка MS SQL остаётся вне 13.9.
