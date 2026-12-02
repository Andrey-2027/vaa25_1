# ДГ2-12.5 — серверные страницы, количество, сортировка и доступ

Дата: **01.12.2026**, Europe/Moscow.
Статус: **12.5 выполнен на PostgreSQL/H2**.
Основание: [контракт поиска](../../plans/diagnostics-history-search-contract.md),
[предикаты 12.3](diagnostics-dg2-12-3-20261201.md), [лёгкая совместимость 12.4](diagnostics-dg2-12-4-20261201.md).

## Результат и выбранное решение

Добавлен `org.ipro.telemetry.api.FieldHistory`:

```java
Page<Row> search(Filter filter, Pageable pageable);
long count(Filter filter);
Optional<Details> details(long eventId);
```

Его реализует прежний FieldAuditQueryService. Старые ChangeFilter/ChangeRow,
конструкторы, queryChanges и payloadById сохранены. Новый API позволяет адаптеру 12.6
не расширять зависимости приложения на внутренний core-класс.
Spring bean существующего сервиса также является FieldHistory; отдельного второго сервиса нет.

Выбран JdbcTemplate существующей реализации и предикаты 12.3. Перевод ради нового API
на JPA Specification создал бы второй механизм чтения с отдельной интеграцией JSON SQL.
Общий план уточнён по фактической реализации: единый builder предикатов и адаптер СУБД.

## Поведение

- Filter нормализует края строк, ограничивает длину согласно сохранённым полям/512,
  проверяет период и владеет неизменяемым набором Action. Действия внутри набора — OR,
  остальные фильтры — AND. Пользователь, тип, ID и traceId сравниваются точно.
- Поиск поля/значения использует уже проверенную связь old/new того же изменения.
  Быстрый поиск: `fieldValue AND (metadataQuick OR payloadQuick)`. Сочетания не смешивают
  значение другого поля с выбранным полем.
- Исторические code/name и metadataQuick сравниваются по правилам Unicode адаптера.
  PostgreSQL использует pg_c_utf8, H2 — добавленный IPRO_HISTORY_CONTAINS.
  %, _ и ! буквальны; пользовательский текст передаётся параметрами.
- Если metadataQuick уже совпал, CASE не требует разбирать ошибочный payload ради
  того же quickText. Если значение/поле требует нечитаемого JSON, запрос завершается
  явной ошибкой. Следующий метаданный запрос остаётся работоспособным.
- Список содержит метаданные и признак наличия сохранённого payload, без самого payload
  и без SELECT бизнес-записей. Details получает исходное содержимое одним запросом по ID.
  Наличие payload не означает, что оно полное/читаемое; подробные сводки/лимиты — 12.7.
- События не группируются и не размножаются из-за полей/строк JSON.
  fieldCount сохраняет старый смысл, историческое имя не заполняется текущим.

## Страницы и снимок

Pageable: size 1..200, offset неотрицательный long, проверяется переполнение offset+size;
offset может быть не кратен size. Offset за концом даёт пустую страницу с правильным total.
Unpaged, неверные параметры и неизвестная сортировка отклоняются до SQL.

Порядок по умолчанию changedAt DESC, id DESC. Белый список соответствует §7 контракта;
NULL всегда в конце, id DESC добавляется как последний ключ, если id не задан.
summary/record/payload не превращаются в SQL-поля. Повторный ключ, ignoreCase-сортировка
и NULLS_FIRST отклоняются явно; случайный запрос не меняет согласованную семантику.

search использует один where-builder для COUNT и строки страницы, в отдельной read-only
транзакции REQUIRES_NEW. Изоляцию задаёт адаптер:

- PostgreSQL — REPEATABLE_READ;
- H2 — SERIALIZABLE.

Два SELECT используют один снимок. В тесте между реальным COUNT и вторым SELECT
другая JDBC-транзакция фиксирует новое событие: один ответ по-прежнему содержит прежние
total/строки, а следующий самостоятельный count видит вставку. Сценарий прошёл на обеих БД.
Независимые вызовы API не объявляются единым замороженным набором истории.

Отдельный count делает один COUNT и не запрашивает страницу. После определения продукта
число data SELECT: count — 1, search — 2, details — 1; получение метаданных JDBC продукта
кэшируется лениво в экземпляре сервиса. В конструкторе нет открытия соединения или DDL.

## Доступ и переносимость

Новые search/count/details и старые queryChanges/payloadById требуют аутентифицированного
ROLE_ADMIN. Нет Authentication, аутентификация false, anonymous даже с ROLE_ADMIN,
пользователь с ROLE_USER — отказ **до взаимодействия с JDBC**. Старый UI сохранён.

MS SQL — ограничение текущей архитектуры, не готовая поддержка: новый API не содержит
JSONB/collation/H2 callback. Сравнение текста, точных ключей и изоляция снимка находятся
на границе адаптера. Будущий MS SQL адаптер должен обеспечить case-sensitive технические
ключи независимо от default collation и проверить свой режим изоляции на реальной БД.
Неизвестный/неподдержанный продукт не получает PostgreSQL fallback.
Реальный SQL Server, его writer/DDL/профили здесь не проверялись.

H2-скрипт telemetry-history-search-h2.sql дополнен IPRO_HISTORY_CONTAINS. Требуется явное
развёртывание актуального скрипта в целевой H2-схеме; runtime не создаёт alias автоматически.
В рабочей БД пользователя этот скрипт не запускался. Схема PostgreSQL не менялась.
R2 и пути публикации аудита не затронуты.

## Проверки

FieldHistoryTest: нормализация/неизменяемость фильтров, период/длины, отказ всем запрещённым
вариантам Authentication до JDBC, валидация страницы/offset/sort/ID до JDBC.

FieldHistoryPersistenceIT на H2/PostgreSQL:

- совместные фильтры, OR действий, точный пользователь и регистр типа;
- старое/новое значение, отсутствие смешивания полей, маски и быстрый поиск;
- исторические code/name, кириллица/Unicode и буквальная SQL-пунктуация;
- полуоткрытый период суток МСК с событиями на обеих границах;
- сортировка, NULL в конце ASC/DESC, явный id ASC, offset не кратный размеру;
- пустая дальняя страница с правильным total, details и отсутствие события;
- **2105 событий**: совпадение за первой 2000, точный count и серверный отбор;
- ровно один COUNT для count и два data SELECT для search без N+1;
- конкурентная вставка между COUNT и чтением страницы;
- ошибочный корень payload: метаданные/details доступны, payload-поиск падает явно.

Дополнительно повторены общий корпус 56 сценариев обоих адаптеров, прежнее хранение,
HistoryPanelCompatibilityTest и архитектурные/API проверки.

## Команды и результаты

```powershell
$env:JAVA_HOME='C:/Program Files/Axiom/AxiomJDK-21'
$maven='C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd'
$args125=@('-B','-o',
  '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-03-m2',
  '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository',
  '-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar')
& $maven @args125 -f platform-telemetry/pom.xml install
& $maven @args125 '-Dtest=PlatformApiBaselineTest,FieldHistoryPersistenceIT,HistoryPanelCompatibilityTest' '-Dplatform.api.baseline.artifact=platform-telemetry' '-Dplatform.api.baseline.write=true' test
& ./work/diagnostics-review-20261201/check-postgresql.ps1 -Tests 'FieldHistoryPersistenceIT,FieldAuditSearchAdaptersIT,FieldAuditStorageIT,HistoryPanelCompatibilityTest,PlatformApiBaselineTest,PlatformTelemetryModuleTest,PlatformPublicSurfaceTest,PlatformCoreBoundaryTest,PlatformArchitectureTest' -LogName dg2-12-5-integration.log
```

- Модуль: **exit 0; 170 тестов; failures/errors/skipped=0**.
- Промежуточный H2 и намеренное обновление telemetry API baseline: exit 0,
  7 исполнений, 0 failures/errors, 1 PostgreSQL skip (в этом запуске сервера не было).
- Окончательный целевой H2/PostgreSQL/архитектурный набор с обычной проверкой baseline:
  **exit 0; 35 тестов; failures/errors/skipped=0**.
- Обе БД вывели `bulk=2105 snapshots=verified`; корпус адаптеров — по 56 сценариев.

Baseline дополнен **69 строками без удаления прежних сигнатур**: FieldHistory и его DTO,
implements/новые методы старого сервиса, H2 containsText callback. Reviewed inventory
дополнен одним исходником, замер platform-artifact-files изменён 986 → 987. Реестр
прикладных использований будет дополнен при реальном подключении API в 12.6.

Логи: work/diagnostics-review-20261201/dg2-12-5-module.log,
dg2-12-5-h2-baseline.log и dg2-12-5-integration.log.
Изолированная временная PostgreSQL остановлена, собственный временный каталог удалён.
Рабочая БД не менялась. Полный mvn test, браузерный UI и MS SQL не запускались.
Объём 2105 — функциональная проверка охвата, не нагрузочная приёмка/обещание времени;
планы/производительность на контрольном объёме остаются в 12.8.

Следующий подэтап — **12.6, адаптер FilterGrid**; затем 12.7 — пакетные сводки.
