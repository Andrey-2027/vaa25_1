# ДГ2-14.5 — интеграционные проверки и согласованность сборки

Дата: 10.12.2026, Europe/Moscow. Основание:
[план](../../plans/diagnostics-rework-work-plan-v2.md),
[решения 14.1](diagnostics-dg2-14-1-20261209.md),
[браузерные состояния 14.4](diagnostics-dg2-14-4-20261210.md).

**14.5 завершён, техническая готовность подтверждена.** Дополнительный полный прогон
приложения выполнен 10.12.2026 по отдельному указанию пользователя: 2497/0/0/57,
BUILD SUCCESS, exit 0. Следующая контрольная точка — итоговая проверка и пользовательская
приёмка 14.6.

## Что проверяет этап

1. Реальное сохранение/commit → capture → сохранённые события → команда карточки → SPI →
   общий диалог/лента/подробности в одной БД, включая аудит команд регистров.
2. Обычная запись и обе секции спецификации; сохранённая запись без событий; верный owner-key,
   отличающийся от ID строки. Права администратора до чтения и после их снятия.
3. Сохранность retained entity, parent/dirty/invalid и отсутствие применения bindings/save/write
   при чтении; регрессия штатных команд сохранения, закрытия и вопросов о правках.
4. Clean install изменявшихся платформенных модулей в порядке зависимостей, согласованные
   артефакты/fingerprints, ValidateOnly, API/public-surface и архитектурные гейты.

Полный прогон приложения в состав самостоятельно запускаемых команд не входит.
После подтверждения результатов — сообщение пользователю о контрольной точке такого прогона.

## Новая интеграционная проверка

Добавлен test-only CardHistoryIntegrationAssertions в пакете прикладной истории. Он вызывается
после реального commit из существующих FieldHistoryEndToEndAcceptanceIT,
NomenclaturePriceAuditPersistenceTest и AccountingObjectPilotIT и получает их же factory/JdbcTemplate.
Переноса событий в другой store, FieldHistory mock или фиксированного payload на этом пути нет.

Используются настоящие ItemForm/item.history, CardHistoryOpener, FieldAuditPolicy,
FieldAuditQueryService, HistoryWorkspace/HistoryPanel и reader подробностей. Формы в этом тесте
имеют минимальную тестовую binding-пробу; две композиции — inline-контейнер и DialogForm.
Работа реальных FormResolver/Workspace-хостов с полной формой отдельно проверена в 14.4 и
регрессионных тестах хостов; эти компонентные носители не выдаются за новую браузерную пробу.

Проверены exact type/ID, весь срок, count/fetch и выбор реального события. Payload инспектора
сравнивается с payload того же event ID в БД. Снимок business-строки до/после совпадает;
объект карточки/родитель/dirty/invalid не меняются, binding/save/write callback-ов нет.
Снятие ROLE_ADMIN отвергает открытие до reader-а/JdbcTemplate; range/details reader-а также
повторяют отказ без обращения к JdbcTemplate. После каждого случая исходный security context
и UI восстанавливаются.

В корневом E2E перед включением whitelist сохранена другая спецификация без события аудита.
Поэтому ID владельца с историей отличается от ID обеих строк секций. Успех секционных случаев
не может быть объяснён случайным совпадением ID строки и родителя. Отдельно проверена сохранённая
спецификация без событий: команда доступна, нет фиктивного выбора/подробностей. За весь проход
карточек счётчик Hibernate statements не увеличивается: владелец берётся без lazy business-query;
аудит при этом читается собственным JDBC reader-ом.

Регистры проверяются с настоящим RegisterRegistry и capture policy, не включающей их в listener
whitelist: история цены создаётся RegisterKeyWrites, история учётного объекта — RegisterKeyChanges.
Администраторская роль добавляется только на время чтения истории тестом, а business-команда
выполняется исходным субъектом с её штатными C5/RLS-правами.

Производственный Java-код/DDL/API этим этапом не менялся. Изменены только интеграционные тесты
и test-only assertions. Матрица и сборки проверяют реализацию 14.2–14.4.

## Команды

JDK: `C:/Program Files/Axiom/AxiomJDK-21`.
Maven: `C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd`.
Общие параметры:

```powershell
-B -o `
  '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-13-1-m2' `
  '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository'
```

Журналы находятся в work/diagnostics-dg2-14-5/. Числа ниже: tests/failures/errors/skipped.

| Дополнительные параметры Maven | Результат | Журнал |
| --- | --- | --- |
| `-f platform-telemetry/pom.xml clean install` | 188/0/0/0, BUILD SUCCESS, exit 0 | platform-telemetry-install.log |
| `-f platform-core/pom.xml clean install` | 321/0/0/0, BUILD SUCCESS, exit 0 | platform-core-install.log |
| `-f platform-vaadin/pom.xml clean install` | 816/0/0/0, BUILD SUCCESS, exit 0 | platform-vaadin-install.log |
| Первый ограниченный запуск трёх новых интеграционных путей | 3/0/0/0, BUILD SUCCESS, exit 0; до усиления owner-ID/empty случая | same-database-h2.log |

Окончательная расширенная H2-регрессия и гейты (строго выбранные классы, без write-флагов):

```powershell
mvn <общие параметры> `
  '-Dtest=FieldHistoryEndToEndAcceptanceIT#h2RealSaveAndReadPath,FieldAuditTransactionsIT#h2CommitAndRollback,NomenclaturePriceAuditPersistenceTest,AccountingObjectPilotIT,CardHistoryCardStateTest,CardHistoryOpenerTest,HistoryWorkspaceTest,HistoryNavigationTest,HistoryGridAdapterPersistenceIT#h2ServerAdapter,ItemFormSaveDispatcherTest,ItemFormWorkspaceOpenGuardTest,WorkspaceDirtyGuardTest,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformArchitectureTest,PlatformDependencyDirectionTest,PlatformSubsystemClosureTest,PlatformVaadinModuleTest,PlatformWritePathLifecycleTest,PlatformCoreBoundaryTest,PlatformTelemetryModuleTest,PlatformPackageDependencyMatrixTest,WorkspaceManifestTest' `
  '-Dplatform.api.baseline.artifact=platform-core,platform-vaadin,platform-telemetry' test
```

Результат: **144/0/0/0, BUILD SUCCESS, exit 0**, 7 мин 05 с;
h2-regression-and-gates.log. В журнале 12 строк CARD_HISTORY_INTEGRATION с product=H2:
4 корневых/секционных/пустых случая × 2 носителя и 2 регистра × 2 носителя.
В регрессию вошли все 32 AccountingObjectPilotIT, 4 теста аудита цены, сохранение формы,
защита открытия/закрытия Workspace, UI-компоненты и выбранные архитектурные гейты.
Долгий участок — активное filesystem-сканирование ArchUnit, а не зависание: это подтверждено
стеком main-потока тестового JVM; матрица завершилась без ошибок.

## PostgreSQL

Runner: work/diagnostics-dg2-14-5/check-postgresql.ps1. Установленный PostgreSQL 17,
временный кластер под work/diagnostics-dg2-14-5/pg-UUID, только 127.0.0.1:15495,
случайный пароль (в отчёт не выводится). Для двух Spring-наборов отдельные БД; core fixture
дополнительно создаёт свои уникальные схемы. Штатные пользовательские БД не используются.
Runner восстанавливает environment, останавливает кластер и удаляет только свой проверенный
UUID-каталог с проверкой абсолютного родителя перед recursive delete.

```powershell
./work/diagnostics-dg2-14-5/check-postgresql.ps1
```

Выбранные группы:

- core: FieldHistoryEndToEndAcceptanceIT#postgresqlRealSaveAndReadPath,
  FieldAuditTransactionsIT#postgresqlCommitAndRollback,
  HistoryGridAdapterPersistenceIT#postgresqlServerAdapter;
- price: NomenclaturePriceAuditPersistenceTest;
- accounting: AccountingObjectPilotIT#keyChangeKeepsRecorderAndTechnicalFieldsAndDoesNotNeedDocumentRights,
  outerRollbackRemovesBothKeyChangeAndDurableAudit, actionAloneDoesNotGrantRegisterDataModification,
  staleRegisterVersionIsRejectedAndKeyCommandFailureRollsBackOuterChanges,
  registerWriterWithoutNamedActionCannotChangeKey.

У runner-а есть -TestGroups core/price/accounting для адресного повторения после исправления.
Core завершён: **3/0/0/0, BUILD SUCCESS, exit 0**, 1 мин 01 с; postgresql-core.log.
Первый price — 4/1/0/0: старое строковое ожидание `"new":"120"` зависело от
отсутствия пробелов, тогда как PostgreSQL JSONB вернул `"new": "120"`. Данные верны;
проверка падала до открытия карточки. Исходный журнал сохранён отдельно:
postgresql-price-before-json-assertion-fix.log. Исправлен только тест: payload разбирается
в список JSON-объектов; создание проверяет field/old/new/operation, удаление — пустое новое
значение и имя операции для каждого поля. Отрицательный строковый поиск при удалении
также заменён содержательной проверкой, чтобы пробелы не давали ложный успех.

Адресный повтор после исправления:

```powershell
./work/diagnostics-dg2-14-5/check-postgresql.ps1 -TestGroups @('price','accounting')
```

Повтор price: **4/0/0/0, BUILD SUCCESS, exit 0**, 1 мин 59 с; postgresql-price.log.
Два CARD_HISTORY_INTEGRATION product=PostgreSQL подтверждают реальные два события цены
в inline/dialog после исправления проверки JSON.
Accounting: **5/0/0/0, BUILD SUCCESS, exit 0**, 1 мин 56 с; postgresql-accounting.log.
Итог PostgreSQL — **12/0/0/0**, с 12 строками CARD_HISTORY_INTEGRATION product=PostgreSQL
(core 8, price 2, accounting 2). После обоих запусков runner-а временный сервер штатно
остановлен, UUID-каталог удалён; оставшихся временных PG-каталогов нет.

После исправления JSON-assertions отдельно повторяется весь класс цены на H2:

```powershell
mvn <общие параметры> '-Dtest=NomenclaturePriceAuditPersistenceTest' `
  '-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar' test
```

Результат: **4/0/0/0, BUILD SUCCESS, exit 0**, 1 мин 57 с; h2-price-json-regression.log.
Расширенная H2-регрессия 144/0/0/0
выполнена до этого изменения только assertions регистра цены; производственный код не менялся.
Пропуск PG-теста без реального PostgreSQL не считается успешной проверкой.

## Полный прогон приложения (10.12.2026)

По отдельному указанию пользователя выполнен полный `mvn test` на итоговом коде.
Итог: **2497 тестов, 0 failures, 0 errors, 57 skipped, 23:08, exit 0, BUILD SUCCESS**
(`full-run.log`). Это на 16 тестов больше прогона 09.12 — добавлены проверки 14.2–14.5.

Подготовка полного прогона выявила две отдельные проблемы проверок 14.x;
production-код не менялся. Запуск с фикстурой остановлен отдельно, первый завершённый
красный прогон дал ровно 5 падений гейтов (`full-run-gates-red.log`: 2497/5/57,
24:55, exit 1): PlatformCoreModuleTest (1), PlatformCoreSurfaceTest (1),
PlatformVaadinSurfaceTest (3).

- `CardHistoryOpenerTest` держал `@TableSectionMetadata`-фикстуру внутри `org.ip`.
  Общий `SectionMetadataRegistry("org.ip")` видел orphan-строку и валил ещё четыре
  класса (`RlsProtectedTypeActionDecisionTest`, три `EntitySummary*`). Фикстура
  заменена на `testsupport.history.HistorySectionFixtures`; целевой повтор — 64/0
  (`full-run-fixture-fix.log`). Промежуточный журнал `full-run-aborted-fixture-error.log`
  сохранён: прогон остановлен после обнаружения причины.
- Гейтовые реестры не знали тип 14.2 `org.ipro.form.spi.RecordHistoryOpener` (APP_SPI)
  и test-usage новых assertions, а также `org.ipro.data.PersistentIdentity` (MODULE_API;
  используется `ItemHistory` в platform-vaadin). Записи добавлены в
  `platform-vaadin-surface.txt` и `platform-core-surface.txt`; бюджеты разделов и
  ожидаемые размеры (207 и 131) согласованы. Повтор гейтов — 33/0
  (`gates-after-registry-fix.log`).

57 пропусков — environment-gated, как и раньше: 30 — нет
`DIAGNOSTICS_TEST_DATABASE_URL`, 19 — нет `listagg.postgres`, 4 — нет
`entity.inventory.output`, 4 — `InternedPostgresIT` требует изолированную PostgreSQL.
В `src/test/java` 122 класса `*IT.java`; отчётов `TEST-*IT.xml` — 128, невыполненных
IT-классов нет.

Ограничение прохода: при подготовке `clean` удалил каталог локального репозитория
`target/diagnostics-dg2-13-1-m2`. Семь платформенных модулей переустановлены в него
с `-DskipTests`; их собственные тесты в этом проходе не повторялись. Последние
подтверждённые результаты: telemetry 188/0, core 321/0, vaadin 816/0 (14.5),
остальные модули не менялись с 13.11. Полный прогон приложения выполнен по исходникам
приложения против переустановленных jar.

## Финальная согласованность и границы

`scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` — **exit 0**, validate.log:
manifest, dependsOn/POM, published coordinates, workspace и все source fingerprints valid.
Отпечатки платформы совпадают с 14.4:

| Модуль | Файлов | SHA-256 |
| --- | ---: | --- |
| platform-telemetry | 147 | 967dc04166377630f09a0e028ccf11a83db92ea7369b7844a58530c154e60c89 |
| platform-core | 194 | e0b86aa322bc0b7c8094c5790f9adf1ebdfe357dfb40fc03bee473e88db0afd5 |
| platform-vaadin | 343 | c5b31859681ffd63fbd4c4e8f3d73a33a32a76e7b35a56e8a1aed4c2d9d43536 |

Производственный код и публичные сигнатуры в 14.5 не менялись. API baseline/измерения
не перезаписывались. `git diff --check` для затронутых tracked-файлов — exit 0;
новые/локальные Java-файлы дополнительно проверены на trailing whitespace — нарушений нет.
Все четыре Java-файла, план и протокол читаются строгим UTF-8 без ошибок.

Полный прогон приложения выполнен, но 14.5 не заменяет отдельную пользовательскую
приёмку 14.6. Пользовательская приёмка 13.12 также остаётся отдельной. Встроенный редактор
строки «OK / Отмена» не расширялся. Commit/push не выполнялись.
