# ДГ2-17-1. Идентичность JVM и часы БД

28–29.11.2026, Europe/Moscow. Этап 17-1 завершён на DEV, включая проверку MDC и origin 29.11.2026. Операции времени и точки адаптации аренды описаны для 17-2. Основание — [детальный план v5, 17-1](../../plans/diagnostics-active-sessions-work-plan.md#17-1-идентичность-запуска-и-dbclock).

## Контракт запуска

- Один UUID `runId` в процессе. Spring-контексты, стандартная телеметрия и владелец аренды очистки используют тот же UUID. Другая JVM получает новый UUID. `operationId` по-прежнему создаётся для каждой операции отдельно.
- `ipro.telemetry.kind` принимает `DEV` или `PROD`. Для приложения по умолчанию выбран `DEV`. В рабочей конфигурации задаётся `IPRO_TELEMETRY_KIND=PROD`. Признак используется для описания запуска.
- Явный `ipro.telemetry.instance-id` сохраняется. При пустой настройке подпись до запуска веб-сервера равна имени компьютера. После события запуска основного сервера подпись получает вид `хост:порт`. Фактический порт хранится отдельно и доступен также при заданной подписи. Событие дочернего административного контекста основной порт не меняет.
- `ipro.telemetry.build` поддерживает прежний явный идентификатор. В обычной сборке Maven приложение генерирует `META-INF/build-info.properties`, из которого берутся версия и время сборки. Один артефакт сохраняет этот идентификатор при повторных запусках. Для релиза с фиксированным временем воспроизводимой сборки можно задать уникальный идентификатор выпуска или артефакта через `IPRO_TELEMETRY_BUILD`. При запуске без метаданных и без явной настройки build остаётся неизвестным.
- Новые события и агрегаты получают `origin` того же запуска. Сроки TRACE и схема хранения не менялись.

## Проверки

JDK 21 и Maven 3.9.9 из IntelliJ. В командах `$repo` — абсолютный путь к `.local-maven-repository`, `$agent` — абсолютный путь к `org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar` в этом репозитории.

| Команда | Результат |
| --- | --- |
| `mvn -o -B "-Dmaven.repo.local=$repo" -f platform-telemetry/pom.xml "-DargLine=-javaagent:$agent" install` | Код 0, 128 тестов, без ошибок и пропусков. Четыре проверки `TelemetryOriginTest` включают две реальные дочерние JVM, общий UUID внутри процесса, захват основного порта и передачу origin в агрегацию, а также разные сборки одной версии. |
| `javac '@work/diagnostics-dg2-17-1/identity-web-probe-compile.args'`, затем `java '@work/diagnostics-dg2-17-1/identity-web-probe.args'` дважды | Код 0. Два процесса запустили Tomcat на loopback с автоматически назначенными портами 52173 и 52179, записали соответствующий порт в идентичность и получили разные UUID. Оба прочитали один build `1.0-SNAPSHOT@2026-11-28T19:01:35.087Z` из метаданных приложения. Проверочный запуск обходится без подключения к БД. |
| `mvn -o -B "-Dmaven.repo.local=$repo" '-Dtest=PlatformTelemetryModuleTest,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformDependencyDirectionTest,HomeApplicationSmokeTest' '-Dplatform.api.baseline.artifact=platform-telemetry' "-DargLine=-javaagent:$agent" surefire:test` | Код 0, 33 теста, без ошибок и пропусков. API baseline проверен без перезаписи. Smoke-тест приложения выполнен на H2. |
| `./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` | Код 0. Подтверждены 46 опубликованных артефактов, 114 рёбер графа и отпечатки исходников. |

Отдельный прогон жизненного цикла Maven `test` с тем же набором, флагом `-Dvaadin.skip=true` и добавленным `PlatformPackageDependencyMatrixTest` завершился с кодом 1. Из 36 тестов упал один. Матрица обнаружила два отсутствующих в списке ребра `org.ipro.rls.c5 → org.ipro.telemetry.api` и `org.ipro.rls.c5 → org.ipro.telemetry.core`. Их дают существовавшие до этого среза импорты в `C5AccessDeniedException` и `C5PermissionDecisionService`. Правки C5 и его список зависимостей не входят в пункт идентичности JVM.

Журналы текущего среза находятся в `work/diagnostics-dg2-17-1/`.

## DbClock

- PostgreSQL возвращает `clock_timestamp()`. Оценка привязана к середине интервала от отправки запроса до чтения ответа. Получение соединения из основного пула происходит до измеряемого интервала. Погрешность образца равна половине измеренного интервала с округлением вверх плюс 1 мкс. Эта оценка относится к моменту выборки. Для дальнейшего использования учитывается возраст образца.
- `reading()` читает локальный неизменяемый образец и добавляет время, прошедшее по `System.nanoTime()`. До первого успешного образца состояние `UNKNOWN`, свежий образец имеет состояние `SYNCED`, устаревший — `STALE`. Доступны возраст, длительность JDBC-обмена, погрешность образца и последняя ошибка. Сбой запроса или слишком медленный ответ сохраняет предыдущий образец, успешный повтор снимает ошибку.
- Расхождение прошедшего настенного и монотонного времени больше 2 с помечает показание как `STALE` или отклоняет образец, если обнаружено во время запроса. Это позволяет заметить в том числе сон с остановкой монотонного счётчика. Настенные часы участвуют только в проверке свежести. Пересинхронизация выполняется в следующем фоновом цикле после возобновления.
- Фоновый опрос включается через `ipro.telemetry.db-clock.enabled=true`. Допущение для DEV — пауза `poll-interval=15s`, устаревание `stale-after=60s`, максимальный принимаемый `max-round-trip=2s`, JDBC-таймаут запроса `query-timeout-seconds=2`. Ключи используют общий префикс `ipro.telemetry.db-clock`. Ожидание соединения и сетевые таймауты определяет основной профиль подключения. Рабочие пороги уточняются в 17-0 и 17-2.

| Команда | Результат |
| --- | --- |
| `mvn -o -B "-Dmaven.repo.local=$repo" -f platform-telemetry/pom.xml "-DargLine=-javaagent:$agent" install` | Код 0, 135 тестов, без ошибок и пропусков. Семь сценариев `DbClockTest` проверяют формулу погрешности, исключение ожидания соединения, старт без связи, восстановление, старение, перевод часов, имитацию сна и параллельный вызов. |
| `java '@work/diagnostics-dg2-17-1/dbclock-postgres-probe.args'` | Код 0 на локальном PostgreSQL 17.10. В одной транзакции `READ ONLY REPEATABLE READ` оценка продвинулась на 163,0104 мс при неизменном `transaction_timestamp()`. RTT двух запросов 2,5632 и 0,5556 мс, погрешность образцов 1,2826 и 0,2788 мс. Проверка прошла на служебной БД `postgres` без изменений данных или схемы. |
| `mvn -o -B "-Dmaven.repo.local=$repo" '-Dtest=PlatformTelemetryModuleTest,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformDependencyDirectionTest,HomeApplicationSmokeTest' '-Dplatform.api.baseline.artifact=platform-telemetry' "-DargLine=-javaagent:$agent" surefire:test` | Код 0, 33 теста, без ошибок и пропусков. API baseline проверен без перезаписи. |
| `./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` | Код 0. Граф и отпечатки исходников согласованы. |

Журналы проверки часов и Java-проба находятся в `work/diagnostics-dg2-17-1/`. Общая матрица пакетов в этом срезе не запускалась повторно. Результат предыдущего прогона с двумя рёбрами C5 приведён выше.

## Переносимость по v5

Внутренний `TelemetrySqlDialect` выбирается при первом успешном чтении продукта и версии из `DatabaseMetaData`. Получение соединения и метаданных происходит до измерения JDBC-обмена. При временном отказе метаданные читаются повторно. Неизвестный продукт или SQL Server остаётся в `UNKNOWN` с явной причиной. После определения такого продукта повторные циклы обходятся без соединения. Общий `DbClock` хранит монотонную привязку и использует точность метки, которую вернул адаптер. Прежний публичный конструктор и API сохранены.

| Профиль | Время и срок |
| --- | --- |
| PostgreSQL | `clock_timestamp()`, чтение `OffsetDateTime` в UTC `Instant`, поправка точности представления 1 мкс. Для срока к одному образцу времени БД прибавляется параметризованный интервал `? * INTERVAL '1 second'`. |
| H2 | `CURRENT_TIMESTAMP(6)` с автокоммитом для фонового образца, такое же чтение в `Instant` и поправка 1 мкс. Для срока проверено `DATEADD(SECOND, ?, CURRENT_TIMESTAMP(6))` в одном коротком запросе. Образец из явной транзакции отклоняется, поскольку в обычном режиме H2 время может сохраняться на всю транзакцию. [Функции времени H2](https://h2database.com/html/functions.html#current_timestamp) |
| SQL Server | Карта в §1.3 v5. Реализация и приёмка относятся к 17-8. |

В 17-2 подключить `RetentionJobLease` к общему выбору продукта для получения серверного времени, расчёта срока и сравнения с текущим временем в условиях acquire/renew/finish/fence. В `RetentionPurgeJob` через тот же выбор ограничить пакет ID при существующем `ORDER BY` и защитном условии DELETE. Алгоритм owner/epoch и последовательность остановки 05.4 сохранены в их текущих владельцах. Прогнать П32/П33 и П51 после подключения.

| Команда | Результат |
| --- | --- |
| `mvn -o -B "-Dmaven.repo.local=$repo" -f platform-telemetry/pom.xml "-DargLine=-javaagent:$agent" install` | Код 0, 142 теста без ошибок. 11 тестов `DbClockTest`, включая однократный выбор, повтор после недоступности метаданных, H2 и отказ от SQL при метаданных SQL Server или неизвестного продукта. |
| `java '@work/diagnostics-dg2-17-1/dialect-postgres-probe.args'` | Код 0, PostgreSQL 17.10, транзакция только на чтение. Время продвинулось примерно на 153 мс при стабильном `transaction_timestamp()`. Подтверждены расчёт погрешности образца и прибавление 60 секунд к одной метке БД. |
| `java '@work/diagnostics-dg2-17-1/dialect-h2-probe.args'` | Код 0, H2 2.4.240 в памяти. Проверены UTC при смещении сессии +05:30, погрешность образца, срок +60 секунд и отказ от выборки в явной транзакции. |
| `mvn -o -B "-Dmaven.repo.local=$repo" '-Dtest=PlatformTelemetryModuleTest,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformDependencyDirectionTest,HomeApplicationSmokeTest' '-Dplatform.api.baseline.artifact=platform-telemetry' "-DargLine=-javaagent:$agent" surefire:test` | Код 0, 33 теста без ошибок и пропусков, включая smoke приложения на H2. Проверка API прошла без перезаписи baseline. |
| `./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` | Код 0, граф и отпечатки согласованы. |

В первом прогоне smoke не загрузился из-за отсутствующего в `target/test-classes` класса `RlsTestAccessConfiguration`. После появления скомпилированного класса повторный прогон прошёл. Это видно в `dialect-application-gates.log` и `dialect-application-gates-recheck.log`.

## Локальные TRACE-окна USER/ALL

- Открытие окна получает из одной выборки БД `created_at` и `trace_until`. Срок вычисляется в адаптере PostgreSQL или H2. H2 получает время первым запросом короткой транзакции. Обновление строки проходит в одной транзакции, кэш меняется после commit. UTC-запись явно передаёт смещение в JDBC, при восстановлении используются сохранённые абсолютные сроки. Таблица и публичные методы управления сохранены.
- `isTraceActive()` и `activeTraces()` проверяют локальную привязку к `System.nanoTime()`. Перевод часов ПК и ошибки чтения БД оставляют исходный монотонный срок. Успешная пересинхронизация может приблизить окончание, если БД уже достигла более позднего времени. Информация из последующего замера срок не продлевает.
- После перезапуска выбираются записи с будущим сроком по времени БД. Если для пользователя найдено несколько ещё действующих строк, при восстановлении берётся ближайший срок и пишется предупреждение. Если при старте отсутствует свежий образец, восстановление откладывается до следующего фонового цикла.
- Один фоновый цикл использует прежний `ipro.telemetry.db-clock.poll-interval`. При обычном локальном режиме он берёт образец для активных окон или при незавершённом восстановлении. Постоянный опрос без окон по-прежнему включается через `ipro.telemetry.db-clock.enabled=true`.
- При недоступном времени обновление окна отклоняется до изменения строки и кэша. Для прежнего API ошибок добавлена причина `DATABASE_TIME_UNAVAILABLE`, которую экран TRACE показывает при попытке включения. Отключение существующих окон сохраняет прежний путь.

| Команда | Результат |
| --- | --- |
| `mvn -o -B "-Dmaven.repo.local=$repo" -f platform-telemetry/pom.xml "-DargLine=-javaagent:$agent" install` | Код 0, 149 тестов без ошибок и пропусков. Семь тестов `TraceClockTest` покрывают `USER/ALL`, часы ПК ±10 минут и перевод на час, потерю связи, имитацию сна, восстановление и истечение, отмену замены при сбое, прекращение фоновых запросов после последнего окна. |
| `java '@work/diagnostics-dg2-17-1/trace-clock-h2-probe.args'` | Код 0 на H2 2.4.240. Проверены сохранённые сроки при разных часовых поясах JVM и сессии БД, откат после нарушения CHECK и повторная загрузка только действующих окон. |
| `java '@work/diagnostics-dg2-17-1/trace-clock-postgres-probe.args' postgresql` | Код 0 на локальном PostgreSQL 17.10. Те же постусловия проверены на временной таблице одного соединения в служебной БД `postgres`. Закрытие соединения удаляет таблицу. |
| `mvn -o -B "-Dmaven.repo.local=$repo" '-Dtest=PlatformTelemetryModuleTest,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformDependencyDirectionTest,HomeApplicationSmokeTest,DiagnosticsPreviewTest,TraceWriteFailureIT#h2ShowsFailedWriteWhileTraceRemainsActive' '-Dplatform.api.baseline.artifact=platform-telemetry' "-DargLine=-javaagent:$agent" surefire:test` | Код 0, 58 тестов без ошибок и пропусков. Проверены экран TRACE, активность окна при ошибке записи события, запуск приложения на H2 и API baseline без его перезаписи. |
| `./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` | Код 0, граф и отпечатки исходников согласованы. |

Первая JDBC-проба H2 выявила смещение сохранённой метки при записи `Timestamp` через UTC-календарь в сессии с часовым поясом +05:30. Запись через явный UTC `OffsetDateTime` прошла повторные пробы на обеих СУБД. Команды и журналы этого среза находятся в `work/diagnostics-dg2-17-1/` с префиксом `trace-clock-`.

## Внешний MDC и origin в телеметрии

29.11.2026, Europe/Moscow.

- `OperationContext` подставляет `instanceId`, `runId` и известный `build` текущего запуска на время операции. Если поле origin отсутствует, одноимённый внешний ключ временно убирается. При завершении, в том числе при исключении обработчика, восстанавливаются исходные значения и сохраняются посторонние ключи.
- При достижении лимита payload сокращённое дерево сохраняет `instanceId`, `runId` и `build`. Тест проходит через ветку полного удаления дочерних фреймов при бюджете 4096 байт и читает полученный JSON через `OperationDetailsReader`.
- Проверка интеграции использует `TelemetryRunIdentity` как источник ожидаемого origin. Для `ACTION` и `TRACE` сравниваются поля payload и колонки `operation_log`. Для агрегатов сравниваются колонки `perf_stats` из штатной цепочки `OperationContext → WindowReporter → AsyncEventSink`. Прежние форматы payload и исторические строки агрегатов проверяются существующими сценариями.

| Команда | Результат |
| --- | --- |
| `mvn -o -B "-Dmaven.repo.local=$repo" -f platform-telemetry/pom.xml '-Dtest=OperationContextTest,OperationOutputTest' "-DargLine=-javaagent:$agent" test` до исправления | Код 1, из 16 тестов упали два новых. Внешний `build` попадал в MDC операции, а сокращение JSON теряло origin. |
| `mvn -o -B "-Dmaven.repo.local=$repo" -f platform-telemetry/pom.xml "-DargLine=-javaagent:$agent" install` | Код 0, 151 тест без ошибок и пропусков, включая оба регрессионных сценария. |
| `./work/diagnostics-dg2-17-1/run-mdc-origin-acceptance.ps1` | Код 0, 35 тестов без ошибок и пропусков, включая шесть JDBC-проверок `ACTION`, `TRACE` и `perf_stats` на PostgreSQL и H2. API baseline проверен без перезаписи. Временная БД `diagnostics_171_origin_eacf56eec157` удалена скриптом. |
| `./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` | Код 0, граф и отпечатки исходников согласованы. |

Журналы прогона имеют префикс `mdc-origin-` в `work/diagnostics-dg2-17-1/`. Следующая часть ДГ2-17 — публикация реестра и синхронизация окон в 17-2.
