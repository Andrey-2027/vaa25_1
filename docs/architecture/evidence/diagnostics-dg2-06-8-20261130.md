# ДГ2-06.8 — хранение и совместимость истории

Дата: 30.11.2026, Europe/Moscow.

Статус: **06.8 технически выполнен**. Следующий подэтап — 06.9.

## Исходное состояние и решение

В 06.3 введены nullable record_code/record_name, совместимый FieldChangeRecord и
аддитивный DDL. В 06.5–06.7 старый массив payload расширен rows, oldValue/newValue,
метаданными ссылок и capture. Версия формата ещё не записывалась; список истории
возвращал только прежние поля, без исторических подписей и версии.

Определение версии по наличию rows ненадёжно: у события может не быть строк;
промежуточные писатели уже могли сохранить расширенные данные без версии. DEFAULT 2
на колонке присвоил бы новую версию старым писателям, а backfill — старым записям.
Поэтому версия хранится отдельно nullable INTEGER и задаётся новым накопителем явно.
Ни старые данные, ни старые конструкторы не получают выдуманную версию.

## Контракт записи и чтения

- Добавлена entity_change_log.payload_version, nullable, без DEFAULT.
- FieldChangeRecord дополнен Integer payloadVersion и CURRENT_PAYLOAD_VERSION=2.
  Сохранены прежние конструкторы из 8 и 10 аргументов; они передают null версии.
- FieldAuditAccumulator явно передаёт версию 2 для окончательного контракта массива
  с историческими подписями, подробностями/свёрткой строк, видами значений и лимитами.
- AsyncEventSink передаёт версию в обоих SQL-диалектах, для durable и batch-пути через
  общий changeArgs. Транзакционные границы и health при отказе не меняются.
- EntityChangeLogEntity отображает колонку как Integer с get/setPayloadVersion.
- FieldAuditQueryService.ChangeRow дополнен recordCode/recordName/payloadVersion;
  прежний конструктор из 8 аргументов сохранён и передаёт null новых полей.
  Проекция читает только колонки журнала, без payload и без бизнес-таблиц.
  payloadById возвращает сохранённый JSON без переинтерпретации и переписывания.

NULL означает «версия не записана», в том числе для промежуточного расширенного
payload из 06.3–06.7. Это не утверждение, что данные обязательно имеют только старые
поля. Читатель не заменяет NULL на 1/2 и не отбрасывает уже сохранённые дополнительные
сведения. Неизвестный будущий номер также возвращается как есть. Старое отсутствие
исторического имени остаётся null; запросы к актуальной записи для его подстановки
не выполняются.

Публичная поверхность изменена аддитивно: 9 новых записей в baseline telemetry,
удалений нет. Добавлены два конструктора, версия/константа и аксессоры новых полей;
прежние 8/10-аргументные сигнатуры DTO и 8-аргументная сигнатура ChangeRow сохранены.
Baseline обновлён намеренно только для platform-telemetry, исходная копия сохранена
в target/diagnostics-dg2-06-8/api-before-telemetry.txt. Изменять роли типов или legacy
allowlist не потребовалось. Fingerprint telemetry обновлён штатным алгоритмом, 132 файла.

## Миграция

До запуска новых писателей и читателей на существующей PostgreSQL применить:

```text
scripts/telemetry-history-storage-postgresql.sql
```

Скрипт накопительный: ADD COLUMN IF NOT EXISTS для record_code, record_name и
payload_version. Он подходит и для схемы до 06.3, и после применения прежнего
telemetry-history-labels-postgresql.sql. Все три колонки nullable, без DEFAULT.
Миграция не изменяет payload, changed_at, field_count, подписи или версии старых строк.
Она не читает бизнес-таблицы и не заполняет исторические поля текущими именами.

scripts/entity-change-log.sql дополнен версией для новой установки. На PostgreSQL
проверяются повторное применение базового DDL в отдельной пустой схеме и отсутствие
DEFAULT/NOT NULL у трёх новых колонок. JPA-модель новых колонок проверяется чтением
реально сохранённой записи на H2/PostgreSQL. Существующие типы времени/индексы вне
новых колонок этим подэтапом не меняются.

Старый SQL, не перечисляющий новые колонки, продолжает писать null. Старые DTO с 8/10
аргументами также пишут null версии через обновлённый sink; явно переданные исторические
подписи 10-аргументного конструктора сохраняются. Новая версия не требует замены
JSON-массива envelope-объектом или фиктивного изменения поля. fieldCount сохраняет
прежний смысл — количество элементов верхнего массива.

## Старый просмотр

HistoryPanel не менялся. Его действительный parseDiff проверяется компонентным тестом
на старом массиве и его расширении видами значений, capture и rows: оба дают прежние
строковые old/new и сводку added/removed/changed. Дополнительные метаданные не становятся
фиктивными полями грида. Тест использует реальный компонент и Mockito источник данных,
без браузерного/полного запуска приложения.

Новый экран истории и показ подробностей/полноты относятся к ДГ2-13; основной список
согласован на JpaFilterGrid, подробности — InMemoryFilterGrid. Серверный поиск и его
индексы относятся к ДГ2-12. Завершение 06.8 не объявляет эти пакеты и весь ДГ2-06 готовыми;
впереди 06.9 — сквозная приёмка сбора истории.

## Целевые проверки

FieldAuditStorageIT на H2/PostgreSQL:

- старая форма таблицы до трёх колонок, повторная миграция без изменения старых строк;
- старый SQL после миграции, оба совместимых конструктора, отсутствие автоматической версии;
- запись накопителя и настоящего listener с явной версией 2;
- чтение версии/подписей через JPA и колонковую проекцию журнала;
- богатый, но неверсионированный payload и неизвестная версия 99 без потери данных;
- ROLE_ADMIN, отказ ROLE_USER для списка/payload, отсутствие записи по неизвестному ID;
- базовый PostgreSQL DDL на пустой схеме, два применения и nullable/DEFAULT-метаданные.

HistoryPanelCompatibilityTest проверяет совместимость действительного старого parser.

Намеренное обновление baseline:

```text
mvn -B -o -Dtest=PlatformApiBaselineTest -Dplatform.api.baseline.artifact=platform-telemetry -Dplatform.api.baseline.write=true test
```

Результат: 4 теста, BUILD SUCCESS, api-update.log. Compare-Object исходной копии и
нового baseline показал только 9 добавлений.

Основной набор, уже без write-флага:

```powershell
./target/diagnostics-dg2-06-8/check-postgresql.ps1 `
  -Tests 'FieldAuditStorageIT,HistoryPanelCompatibilityTest,FieldAuditLimitsIT,FieldAuditFoldingIT,FieldAuditRowDetailsIT,FieldAuditSectionsIT,FieldAuditLabelsIT,FieldAuditTransactionsIT,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformTelemetryModuleTest,PlatformArchitectureTest,PlatformCoreBoundaryTest' `
  -LogName final-tests.log
```

Результат: **47 тестов, 0 failures/errors/skipped, BUILD SUCCESS**.
Подтверждены хранение/совместимость 06.8, регрессия 06.1–06.7, API baseline без
write-флага, публичная поверхность и границы платформы. Сообщения CHECK-отказа
audit_commit_probe — ожидаемая негативная проверка health из FieldAuditTransactionsIT;
этот тест также прошёл.

Модуль:

```text
mvn -B -o -f platform-telemetry/pom.xml -Dtest=TelemetrySeamBridgesTest,FieldAuditSelfTestMeasurementTest install
```

Модульный результат: 5 тестов прошли, BUILD SUCCESS, telemetry-tests.log.
`./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` — exit 0,
dependencies-validation.log. Maven 3 из IntelliJ IDEA 2025.2.3, AxiomJDK 21,
offline repo target/diagnostics-dg2-03-m2 с tail C:/Users/strim/.m2/repository,
Mockito javaagent 5.20.0. Логи находятся в target/diagnostics-dg2-06-8.
PostgreSQL 17 — временный кластер 127.0.0.1:55470 и случайные схемы; очистка в finally.
Рабочая БД пользователя не изменялась. Полные прогоны не запускались.

Финальный `git diff --check` — exit 0. Повторное сравнение baseline: 9 добавлений,
0 удалений. Планы остаются под gitignore; порт 55470 свободен, временных каталогов
pg-* нет. Коммит и push не выполнялись.
