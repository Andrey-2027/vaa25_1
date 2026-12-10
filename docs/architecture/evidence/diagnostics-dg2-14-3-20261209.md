# ДГ2-14.3 — общая лента истории из карточки

Дата: 09.12.2026, Europe/Moscow. Основание:
[план](../../plans/diagnostics-rework-work-plan-v2.md),
[решения 14.1](diagnostics-dg2-14-1-20261209.md),
[команда и SPI 14.2](diagnostics-dg2-14-2-20261209.md).

## Реализация

Прикладной `CardHistoryOpener` реализует `RecordHistoryOpener` и опубликован как Spring bean.
Существующий ленивый provider FormResolver теперь находит адаптер без изменений платформенного
кода карточки. Каждое открытие создаёт отдельные Dialog/HistoryWorkspace/DiagnosticsState;
singleton адаптера не хранит UI, исходную карточку или открытый диалог.

Диалог модальный, поверх карточки, с собственным закрытием, без закрытия по внешнему клику.
Размеры ограничены viewport: `min(1280px,96vw)` × `min(850px,92vh)`.
Ни поиск исходного общего журнала, ни его период не меняются. Карточка не сохраняется,
не пересоздаётся и не передаётся адаптеру: он получает только type/Long ID.

`HistoryWorkspace` получил вход `openRecord(HistoryRecord)` по точному ключу. Старый вход
из выбранного события общего журнала делегирует тому же построению ленты. Новый вход:

- начинает со всего доступного срока, без общих фильтров/периода;
- получает extent и не более одного начального события из существующего FieldHistory;
- при наличии выбирает реальное сохранённое событие и показывает существующий инспектор;
- при отсутствии сохраняет заголовок типа/ID и пустую ленту, без Row-заглушки;
- сохраняет фильтры, даты, поиск, секции/атрибуты, ограничения/маски и переход к операции
  существующего компонента, без нового JSON parser, reader или Grid;
- скрывает «Открыть запись» и возврат к общему списку в контексте карточки, чтобы не
  создавать вторую карточку того же объекта и не выходить из заданного record scope;
- восстанавливает состояние этой ленты callback-ом общей навигации после операции.

CSS общей истории подключён также у HistoryWorkspace: открытие карточки не требует
предварительно посещать DiagnosticsView. Ошибка начального запроса/отказ доступа отражается
сообщением, а не утверждением об отсутствии событий. Обычная загрузка Grid и подробностей
продолжает использовать существующие состояния ошибок и повторную авторизацию reader-а.

## Политика доступности и архитектура

До 14.3 whitelist/@FieldAudit были внутренним решением FieldAuditBridge, а регистры могли
писать историю собственными командами вне listener-а. Копирование properties в UI расходилось
бы с capture policy; проверка count>0 скрывала бы записи без событий/после retention.

Добавлен readonly API `FieldAuditPolicy.captures(Class<?>)`, Spring bean которого делегирует
существующему решению listener-а через FieldAuditBridge.captures. Метод не читает историю,
не проверяет пользователя и не означает наличие событий. Поддержка секции на стороне карточки
по-прежнему определяется по родителю (14.2); сам API описывает корневой тип.

Адаптер объединяет эту политику с `RegisterRegistry.find(type)` и capability
`keyChangeAllowed || keyWriteAllowed`. Имена конкретных регистров в production-коде не зашиты.
Тест использует настоящие декларации NomenclaturePrice/NomenclatureAccountingObject и
RegisterRegistry; каталог recorder type в фикстуре подменён, поскольку это отдельная подсистема.

Дополнительно требуется тип из общего ManagedEntityCatalog и включённый reader FieldHistory.
Неизвестный тип, непосредственный тип строки секции, null/неположительный ID отвергаются.
Имена writer-а остаются simpleName; если mapped-классы имеют одинаковые simpleName,
адаптер отказывает в поддержке, чтобы не объединить чужие истории. Поддержка определяется
без JDBC и чтения business entity. Отсутствие событий не скрывает команду.

Перед программным открытием проверяются authenticated ROLE_ADMIN и допустимый ключ,
до запросов/создания содержимого. Запросы сохраняют собственный requireAdmin после смены прав.
Optional-зависимости не требуют работающей telemetry при создании bean/карточки;
при отсутствии reader команда скрыта.

Новый адаптер не импортирует внутренний JournalQueryService. Создание TraceActions.Context
вынесено в небольшой Spring ContextFactory существующего TracePanel, делегирующий уже
используемому actionsContext. Это сохраняет тот же набор действий операции и имеющуюся
границу доступа к legacy journal; legacy allowlist не расширен. Фабрика не хранит UI
и не выполняет запросы при создании контекста действий.

Последствия: additive API telemetry, clean install этого изменённого модуля, API baseline,
reviewed module types, записи фактически потребляемых RecordHistoryOpener/FieldAuditPolicy,
измерения поверхности и fingerprint обновлены. Сигнатуры SPI 14.2 не менялись.
Нового DDL, миграции payload, изменений capture/retention/search semantics нет.

## Проверки

JDK: `C:/Program Files/Axiom/AxiomJDK-21`.
Maven: `C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd`.
Общие параметры всех Maven-команд:

```powershell
-B -o `
  '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-13-1-m2' `
  '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository'
```

Журналы находятся в `work/diagnostics-dg2-14-3/`. Числа ниже: tests/failures/errors/skipped.

| Команда сверх общих параметров | Фактический результат | Журнал |
| --- | --- | --- |
| `-f platform-telemetry/pom.xml clean install` | 188/0/0/0, BUILD SUCCESS, exit 0 | telemetry-install-final.log |
| `'-Dtest=CardHistoryOpenerTest,HistoryWorkspaceTest,HistoryNavigationTest,HistoryPanelTest,HistoryPanelCompatibilityTest,HistoryDetailsPanelTest,HistoryLabelsTest,HistoryGridAdapterTest' test` | 41/0/0/0, BUILD SUCCESS, exit 0; до добавления Spring-теста и последней проверки H2 | targeted-final.log |
| `'-Dtest=PlatformApiBaselineTest#artifactPublicSurfaceMatchesItsReviewedBaseline,PlatformPublicSurfaceTest#documentedMeasurementsMatchTheCode' '-Dplatform.api.baseline.artifact=platform-telemetry' '-Dplatform.api.baseline.write=true' '-Dplatform.measurements.write=true' test` | 2/0/0/0, BUILD SUCCESS, exit 0; намеренная запись additive API/измерений | api-record.log |

Окончательная проверка после всех правок, без write-флагов:

```powershell
mvn <общие параметры> `
  '-Dtest=CardHistoryOpenerTest,HistoryWorkspaceTest,HistoryNavigationTest,HistoryPanelTest,HistoryPanelCompatibilityTest,HistoryDetailsPanelTest,HistoryLabelsTest,HistoryGridAdapterTest,HistoryGridAdapterPersistenceIT#h2ServerAdapter,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformArchitectureTest,PlatformDependencyDirectionTest,PlatformSubsystemClosureTest,PlatformVaadinModuleTest,PlatformWritePathLifecycleTest,PlatformCoreBoundaryTest,PlatformTelemetryModuleTest,PlatformPackageDependencyMatrixTest,WorkspaceManifestTest' `
  '-Dplatform.api.baseline.artifact=platform-telemetry,platform-core,platform-vaadin' test
```

Результат: **101/0/0/0, BUILD SUCCESS, exit 0**, 2 мин 30 с; журнал `verification.log`.
Это 42 компонентных/Spring-теста, один H2-тест и 58 выбранных гейтов. API baseline
и измерения повторно проверены без write-флагов. `legacy-internal-types=4`,
`legacy-internal-usage-links=11` — без расширения legacy-доступа приложения.
В выбранной проверке H2 существующий реальный reader/SQL и общая лента дополнительно
проверяются по ключу Document/1: выбирается сохранённое событие, подробности исходного
payload доступны, count/fetch ограничены ровно одной записью среди 2105, reset не снимает
record scope. Для ключа без событий нет выдуманного выбора. PostgreSQL-метод этим запуском
не выбирался. Общая матрица реальных сохранений/обоих хостов остаётся в 14.5.

`CardHistoryOpenerTest` проверяет Spring-публикацию SPI и фабрики контекста; политика
проверяется без обращений к reader-у, программные вызовы неадминистратора/снятие роли
не достигают расширений и запросов. Проверены отключённый reader, недопустимые ключи,
оба регистра, независимые диалоги, пустая история и реальный ID первого события.
`HistoryWorkspaceTest` проверяет сохранение scope/фильтров/сохранённых подробностей при
возврате из операции и отказ доступа вместо пустого результата. Существующие тесты
инспектора покрывают отдельные секции, legacy/corrupt, маски и ограничения данных.

Первая попытка выявила ошибки новых тестовых фикстур: не переданы TelemetryProperties
в конструктор конфигурации, не задан recorder registry для подчинённого регистра, после
смены фильтра не восстановлен выбор события перед кликом операции. Фикстуры исправлены;
первые журналы сохранены, окончательные результаты указаны отдельно.

```powershell
pwsh -NoProfile -File scripts/bootstrap-local-dependencies.ps1 -ValidateOnly
```

**Exit 0**: manifest, граф/POM/координаты, layout и все fingerprints согласованы (`validate.log`).
Новый fingerprint platform-telemetry: **147 файлов**,
`967dc04166377630f09a0e028ccf11a83db92ea7369b7844a58530c154e60c89`.
Другие отпечатки этим этапом не менялись.

## Что остаётся

14.4 — браузерная проверка вкладки/модальной карточки, dirty/invalid состояния, фокуса,
ESC и закрытия вложенных диалогов на двух размерах окна. Серверные component tests
не заменяют эту проверку. Изменения 14.3 не объявляют готовыми 14.4–14.6.
Встроенный маленький редактор строки «OK / Отмена» не расширялся (открытый вопрос 14.2).
Отдельная ожидаемая пользовательская приёмка 13.12 этим этапом не закрывается.

Полный прогон приложения не запускался; без отдельного указания пользователя его не запускать.
Контрольная точка остаётся после 14.5. Commit/push не выполнялись.
