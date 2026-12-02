# Исправления замечаний ревью диагностики от 01.12.2026

Дата: 01.12.2026, Europe/Moscow.
Основание: [отчёт ревью](../../reviews/diagnostics-03-04-05-07b-06-review-20261201.md).

## Результат и оставшаяся развилка

Исправлены R1, R3, R4, R5, R6. **R2 отложен по явному решению пользователя** от 01.12.2026.
Выбор между отдельным пулом с синхронной записью и существующей bounded-очередью не сделан.
Текущий синхронный путь R2 не заменён молча асинхронным; прежний дефект исчерпания
бизнес-пула этим отчётом закрытым не объявляется.

Отдельный пул сохраняет известный результат попытки записи до возврата сохранения,
но требует дополнительных соединений и настройки. Очередь уменьшает задержку сохранения,
но расширяет окно потери при аварии JVM и допускает отказ при заполнении. Оба варианта
без атомарного outbox сохраняют окно между бизнес-commit и записью истории; сбой аудита
не откатывает бизнес-данные. Рекомендация агентом дана в пользу отдельного небольшого пула.

## Изменения

| Замечание | Изменение | Воспроизводящая проверка |
| --- | --- | --- |
| R1 | Origin захватывается при открытии ErrorOccurrences.operation, сохраняется у Reference и попадает в standalone ERROR/SECURITY payload; не восстанавливается по предположению из текущей JVM после закрытия scope | Настоящие OperationContext → SlowOperationHandler → AsyncEventSink и TelemetryErrorHandler; ERROR и отказ, два run с принудительно одинаковым operationId дают две группы по два события |
| R3 | Поздний flush использует последний завершённый operationId потока; накопитель по-прежнему принадлежит конкретной транзакции | before → middle + flush → after + scope close + commit даёт одну запись before → after; независимые операции, включая общий request trace и полностью поздний второй flush, дают две |
| R4 | Capture сохраняет безопасные значения/ссылки в накопителе, toRecord вызывается один раз для каждого непустого bucket после успешного commit; rollback не сериализует итог | Реальное сохранение 1000 строк, одна история родителя, 1000 added, не более 200 подробных строк и 256 КиБ payload; прежние проверки масок/ссылок/лимитов сохранены |
| R5 | matched/candidates отбирают ключи до witness expansion и группировки; карточка начинает с точного ключа | Поиск и карточка на 100000 строк PostgreSQL, EXPLAIN без Seq Scan operation_log и временных файлов; прежние проверки группировки до пагинации и свидетелей вне периода, дополнительный тест пробельных/пустых ключей |
| R6 | UPDATE строки при смене parentField записывается как DELETE-снимок у прежнего владельца и INSERT-снимок у нового; поддержаны null-родители | Реальное Hibernate mapping TableSectionMetadata, оба владельца получают изменение состава и подробности |

Снимки накопителя после commit не обращаются к JPA-сущностям: строки, идентификаторы,
маски и метаданные ссылок захватываются listener во время события. Ошибка итоговой
сериализации перехватывается отдельно для каждого bucket и не прерывает остальные публикации.

В API добавлены origin-компонент Reference и перегрузка openOperation; прежний
четырёхаргументный конструктор Reference и прежний openOperation сохранены. Старые payload
читаются с origin=null. API baseline дополнен ровно этими сигнатурами.
В platform-vaadin-surface.txt явно зарегистрирован новый интеграционный тест, которому нужен
настоящий INTERNAL TelemetryErrorHandler для проверки R1; производственные зависимости не расширялись.

Заключение общего плана исправлено: rollback-дефект технически закрыт в 06.1–06.2;
повтор полного прогона и пользовательская визуальная приёмка ПР0 остаются отдельными задачами.

## Индекс и применение

Для PostgreSQL подготовлен [telemetry-journal-keys-postgresql.sql](../../../scripts/telemetry-journal-keys-postgresql.sql).
Он создаёт индекс по нормализованным operation_id/instance_id/run_id. Нормализация сохраняет
прежнюю семантику TRIM/NULLIF, а индекс позволяет не сканировать историю при расширении
ключа до всех свидетелей. Применяется дополнительно к существующим индексам журнала.
Индекс проверен только на изолированной тестовой БД; рабочая БД пользователя не менялась.
Без его применения ускорение селективного расширения на большой истории не гарантируется.
На большой рабочей таблице создание индекса требует отдельного окна либо согласованного
варианта CREATE INDEX CONCURRENTLY вне транзакции.

## Команды и результаты

JDK 21, Maven IntelliJ, offline, workspace-local Maven repository, без commit/push.
Команды выполнялись из корня проекта. Общие аргументы:

```powershell
$env:JAVA_HOME='C:/Program Files/Axiom/AxiomJDK-21'
$maven='C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd'
$arguments=@('-B','-o',
  '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-03-m2',
  '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository',
  '-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar')
& $maven @arguments -f platform-telemetry/pom.xml install
```

Результат: exit 0, **164 теста**, failures/errors/skipped=0.
Лог: work/diagnostics-review-20261201/fix-module-final.log.

```powershell
& ./work/diagnostics-review-20261201/check-postgresql.ps1 -Tests 'DiagnosticsReviewRegressionIT,OperationJournalPersistenceIT,FieldAuditAcceptanceIT,FieldAuditTransactionsIT,FieldAuditLabelsIT,FieldAuditFoldingIT,FieldAuditRowDetailsIT,FieldAuditLimitsIT,FieldAuditStorageIT,FieldAuditSectionsIT' -LogName fix-postgresql-tests.log
```

Результат: exit 0, **34 теста**, failures/errors/skipped=0. Транзакционные классы
проверяют H2 и PostgreSQL. Отдельная временная PostgreSQL 17.10, только loopback;
по завершении сервер остановлен и собственный временный каталог удалён.
Лог: work/diagnostics-review-20261201/fix-postgresql-tests.log.

После усиления R3 общим traceId, чтения origin и проверки плана карточки:

```powershell
& ./work/diagnostics-review-20261201/check-postgresql.ps1 -Tests 'DiagnosticsReviewRegressionIT,OperationJournalPersistenceIT,FieldAuditTransactionsIT,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformTelemetryModuleTest,PlatformVaadinModuleTest,PlatformVaadinSurfaceTest,PlatformArchitectureTest,PlatformCoreBoundaryTest,DiagnosticsJournalTest,DiagnosticsSearchTest,OperationQueriesViewTest' -LogName fix-final-tests.log
```

74 теста: 73 прошли; один PlatformVaadinSurfaceTest обнаружил незарегистрированное
обращение нового теста к INTERNAL TelemetryErrorHandler. Обращение явно добавлено в
реестр с основанием R1, затем соответствующая проверка повторена:

```powershell
& $maven @arguments '-Dtest=PlatformVaadinSurfaceTest' test
```

Лог повторной проверки: work/diagnostics-review-20261201/fix-vaadin-surface.log.
Результат окончательного повтора: **exit 0, 6 тестов, failures/errors/skipped=0**.
Проверки API, остальных архитектурных границ, UI-моделей, транзакций и новых регрессий
в окончательном наборе прошли. Полный mvn test всего приложения, SQL Server и визуальный
браузерный показ не выполнялись.

## Контрольные замеры

Финальные планы сохранены в work/diagnostics-review-20261201/fix-journal-explain.txt
и fix-card-explain.txt. В проверке на 100000 строк выбирается одна группа; нет полного
Seq Scan operation_log, spill и временных файлов. На окончательном запуске COUNT поиска:
**0,503 мс**, карточки: **0,226 мс**. Исходная проба ревью COUNT: 392,994 мс и spill.
Это разные локальные запуски, а не производственный SLA и не статистический benchmark.

Реальное сохранение 1000 строк с field-аудитом: H2 в первом запуске **501,7 мс**,
PostgreSQL в окончательном **956,0 мс**. В замер входят persist/flush/commit и запись
истории. Проверены итоговые счётчики и лимиты; порог времени в тест не зашит.
