# ДГ2-13.7 — точная связь события истории с операцией

Дата: 05.12.2026. Протокол технической проверки; пользовательская приёмка ДГ2-13.12 отдельно.

## Изменение

В `FieldChangeRecord`, `FieldHistory.Row`, совместимую `ChangeRow` и `EntityChangeLogEntity`
добавлены nullable `operationId`, `instanceId`, `runId`. JDBC-писатель и читатель передают
их явно. `FieldHistory.Details` содержит ту же строку с ключом, поэтому общий читатель
подробностей получает исходные метаданные события. Payload остаётся версии 2.
Сохранены прежние публичные конструкторы этих моделей; они заполняют новые поля NULL.

До изменения накопитель брал Trace ID из MDC либо последней завершённой операции потока,
а издатель использовал последний operation ID как ключ группировки отложенного flush.
Повторное использование потока могло привязать независимую транзакцию к прежней операции.

Рассмотрены MDC, lastCompleted и захват подтверждённого контекста. Первые два не доказывают
принадлежность бизнес-транзакции операции. Принят внутренний неизменяемый
`FieldAuditCorrelation`: операция и её origin читаются при захвате, сохраняются в накопителе
и после commit не перечитываются. Произвольные operation/instance/run ключи MDC игнорируются.

Для отложенного flush Spring-транзакция хранит свой participation synchronization:
операция участвует при открытии/завершении либо при непосредственном захвате. Когда
операция ещё активна, используется именно она; когда она уже завершена, доступен только
единственный подтверждённый участник этой транзакции. Несколько возможных участников
дают NULL, а не последнюю операцию. Состояние ограничено текущим списком синхронизаций;
REQUIRES_NEW получает собственный список, завершение транзакции освобождает снимок.
Новых ThreadLocal и ссылок на JPA-сущности в снимке нет.

Это связь с операцией, участвовавшей в транзакции, а не доказательство авторства каждого
отдельного изменения внутри общей транзакции. Несколько операций с отложенным flush
не разделяются искусственно. Для native Hibernate активная операция захватывается;
при отсутствии активной операции и подтверждённого Spring-контекста ключ неизвестен.
Принудительный flush ради корреляции не добавляется.

Сохраняются существующие границы публикации: только после commit, без истории при rollback.
Отказ durable-писателя отражается в health и не отменяет завершённый бизнес-commit.
Outbox и общая атомарность бизнес-изменения с отдельной транзакцией аудита не вводятся.

## Схема и развёртывание

Перед запуском нового писателя/читателя на существующей БД выполнить один подходящий скрипт:

- PostgreSQL: `scripts/telemetry-history-operation-postgresql.sql`.
- H2: `scripts/telemetry-history-operation-h2.sql`.

Оба скрипта повторно применимы, добавляют varchar(64)/varchar(256)/varchar(256), без NOT NULL,
default и backfill. Старые события остаются с NULL, в том числе при наличии Trace ID.
`scripts/entity-change-log.sql` обновлён для нового ручного развёртывания; JPA-модель —
для генерации/validate схемы. Изменения выполнялись только на временных тестовых БД,
рабочая БД пользователя не мигрировалась.

## Проверки

Инструменты: AxiomJDK 21, Maven из IntelliJ IDEA 2025.2.3; offline;
локальный repository `target/diagnostics-dg2-13-1-m2`, tail `C:/Users/strim/.m2/repository`.
Mockito agent 5.20.0. Все команды запускались из корня проекта.

```powershell
$env:JAVA_HOME='C:/Program Files/Axiom/AxiomJDK-21'
$mvn='C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd'
& $mvn -B -o -f platform-telemetry/pom.xml `
  '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-13-1-m2' `
  '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository' `
  '-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar' clean install
```

Результат: BUILD SUCCESS, 187 тестов, 0 failures/errors/skips.
Лог: `work/diagnostics-dg2-13-7/telemetry-final.log`.

```powershell
& ./work/diagnostics-dg2-13-7/check-postgresql.ps1 `
  -Tests 'FieldAuditCorrelationIT,FieldAuditTransactionsIT,FieldAuditAcceptanceIT,FieldHistoryPersistenceIT,FieldHistorySummariesPersistenceIT,HistoryGridAdapterPersistenceIT,HistoryPanelTest,HistoryGridAdapterTest,HistoryDetailsPanelTest,HistoryLabelsTest,HistoryPanelCompatibilityTest,PlatformPublicSurfaceTest,PlatformApiBaselineTest,PlatformTelemetryModuleTest' `
  -LogName verified-success.log
```

Окончательный результат: BUILD SUCCESS, 57 тестов, 0 failures/errors/skips.
Лог: `work/diagnostics-dg2-13-7/verified-success.log`.
Изолированная PostgreSQL 17 на loopback:15488; H2 — отдельные mem-БД.
Runner создаёт временный кластер, останавливает его и удаляет проверенный временный каталог.

Покрытие:

- Повторное выполнение DDL на существующей таблице, неизменность старой записи,
  Hibernate validateMappedObjects, старый producer после миграции.
- Две операции с одним Trace ID, отдельные ключи и сохранение первого снимка после второй операции.
- fetch/search/details/совместимый queryChanges возвращают исходный ключ.
- Flush после закрытия операции при commit; неоднозначный отложенный flush сохраняет NULL.
- Следующая транзакция на том же потоке и неподтверждённые ключи MDC не наследуют связь.
- REQUIRES_NEW не получает закрытую операцию внешней транзакции; native Hibernate с активной операцией.
- INSERT/UPDATE/DELETE с операцией и без неё, commit/rollback; публикации до commit нет.
- Родитель PrdSpec с двумя секциями, обновление строки раздела, rollback добавления/изменения/удаления.
- Отказ записи аудита после бизнес-commit оставляет бизнес-данные и увеличивает failedBatches/lastError.
- API baseline, границы платформы и регрессия основного списка/подробностей.

Первые функциональные проверки прошли; начальный общий прогон имел единственное падение
документированного замера 990 → 991 файлов из-за нового внутреннего класса. Замер обновлён
явно, без отключения архитектурных тестов. API baseline намеренно пересчитан только для
platform-telemetry; старые конструкторы сохранены. Новая внутренняя модель внесена в reviewed types.

Повторный общий прогон выявил нестабильность тестовой фикстуры существующего диалога:
UI.setCurrent(new UI()) не удерживал сильную ссылку, и при втором открытии overlay текущий UI
мог отсутствовать. В тесте сохранена явная ссылка на UI и контекст явно восстановлен перед
вторым открытием; reachabilityFence удерживает UI до конца сценария. Полное прикрепление панели требует серверной VaadinSession и здесь
не применяется; production-поведение фильтров не менялось.

Fingerprint platform-telemetry v2: `6cb4daa675a05191bea2443caf9e5ec02b8cd17ee7bd753369e0df010ad9a438`,
144 файла. Повторный diagnose-source-fingerprint подтверждает совпадение с манифестом.
Строгий `bootstrap-local-dependencies.ps1 -ValidateOnly -Offline` по-прежнему останавливается
до сборки на другом модуле platform-query: manifest `16ce4352…`, исходники `32317378…`.
Это несовпадение source fingerprint, не падение тестов platform-query. Его исходники/хеш
в рамках этого подэтапа не изменялись. Полная Р2 относится к ДГ2-13.11.

UI-переход в операцию и браузерная проверка навигации относятся к 13.8; этот подэтап UI не меняет.

ДГ2-13.7 технически завершён. Следующий подэтап — 13.8; общий ДГ2-13 остаётся открытым.
