# ДГ2-12.7 — пакетные сводки истории

Дата: **01.12.2026**, Europe/Moscow. Статус: **12.7 выполнен**.

## Реализация

В FieldHistory добавлен `Map<Long, Summary> summaries(List<Long> eventIds)`.
FieldAuditQueryService читает id/payload_version/payload одним параметризованным SELECT
по ID страницы; внутренний FieldHistorySummaries строит ограниченную проекцию в Java.
Прежние search/count/details, Row и старые queryChanges/payloadById сохранены.

Вызов details для каждой строки дал бы N+1. Альтернатива — SQL-агрегация JSON на каждой
СУБД — добавила бы ещё несколько реализаций извлечения ради малой страницы. Выбран
один пакет сохранённых payload и общий Java-разбор: до 200 ID, без SQL-функций JSON и
без нового состояния/DDL. Синтаксис IN параметризован и не препятствует будущему MS SQL.
Поддержка MS SQL по-прежнему требует отдельного адаптера и проверки; она не объявляется.

Непустой пакет содержит различные положительные ID. Пустой не делает SQL, но тоже
проверяет доступ. Все пути требуют аутентифицированного ROLE_ADMIN. Карта неизменяема,
сохраняет порядок входа и содержит результат для каждого ID, включая отсутствующий.
Дубликаты, null/неположительный ID и более 200 ID отклоняются до обращения к БД.

## Содержимое и ограничения

- Сводка выдаёт до 12 сохранённых путей полей длиной до 128 UTF-16 единиц каждый,
  счётчики добавленных/удалённых/изменённых, всего/сохранено/пропущено строк и уведомления.
  Сокращение самой сводки отмечается SUMMARY_TRUNCATED, обрезка не разделяет суррогатную пару.
- Счётчики capture приоритетны: они сохраняют итоги даже при пропуске раздела.
  Старый формат использует доступные счётчики разделов; неизвестные числа остаются null.
  fieldCount главного списка сохраняет прежний смысл.
- Уведомления различают пропуск строк/полей/разделов, сокращение payload, значений,
  подписи записи и отсутствие полных сведений capture. Учитываются также сокращённые
  подписи строк и ссылок. READABLE не является обещанием полной записи.
- Поддерживаются известные формы без версии и версия 2. Неизвестная версия, отсутствие
  payload, нечитаемый формат и отсутствие события — разные SummaryState.
  Корневой JSON, некорректная структура и переполнение сумм не дают ложной пустой сводки.
- Значения old/new, данные ссылок/строк, исходный JSON и произвольная metadata в DTO
  не попадают. Сводка не выполняет запросы к бизнес-таблицам. Исторические code/name
  используются из существующей Row, без восстановления по текущей записи.
- Legacy payload свыше 1 Mi UTF-16 единиц получает UNREADABLE без разбора. Новые payload
  уже ограничены при записи 256 KiB. Полный payload доступен прежним отдельным details.

Сводки читаются отдельным SELECT после search. Общий снимок между вызовами не обещается:
при удалении события за это время возвращается MISSING. Ошибки БД/доступа передаются
вызывающему коду, а не превращаются в MISSING/пустую карту.

Бюджет на порцию до 200 событий: search (COUNT + метаданные) + summaries — **3 SELECT**;
отдельное получение размера FilterGrid добавляет 1 SELECT. Вызов summaries выполняется
один раз для ID порции при сборке экрана ДГ2-13, а не из рендерера каждой строки.
Существующий HistoryPanel не переключён; UI остаётся отдельным этапом.

## Проверки

Добавлены FieldHistorySummariesTest и FieldHistorySummariesPersistenceIT;
FieldHistoryTest расширен проверкой доступа и границ пакета. В reviewed-состав telemetry
добавлен внутренний reader. API baseline расширен только добавлениями: **52 строки,
без удаления прежних сигнатур**. Измерение platform-artifact-files увеличилось с 987 до 988.

Команды из корня проекта:

```powershell
$env:JAVA_HOME='C:/Program Files/Axiom/AxiomJDK-21'
$maven='C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd'
$args125=@('-B','-o',
  '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-03-m2',
  '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository',
  '-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar')
& $maven @args125 -f platform-telemetry/pom.xml '-Dtest=FieldHistoryTest,FieldHistorySummariesTest' install
& $maven @args125 '-Dtest=PlatformApiBaselineTest,PlatformPublicSurfaceTest' `
  '-Dplatform.api.baseline.artifact=platform-telemetry' '-Dplatform.api.baseline.write=true' `
  '-Dplatform.measurements.write=true' test
& ./work/diagnostics-review-20261201/check-postgresql.ps1 `
  -Tests 'FieldHistorySummariesPersistenceIT,FieldHistoryPersistenceIT,HistoryGridAdapterTest,HistoryGridAdapterPersistenceIT,HistoryPanelCompatibilityTest,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformTelemetryModuleTest' `
  -LogName dg2-12-7-integration.log
```

Модуль: **8 тестов, failures/errors/skipped=0, BUILD SUCCESS**.
Намеренное обновление baseline/измерений: **14 тестов, failures/errors/skipped=0, BUILD SUCCESS**.
Окончательный целевой H2/PostgreSQL/API/совместимости прогон с проверкой baseline без режима
записи: **33 теста, failures/errors/skipped=0, BUILD SUCCESS**.
На обеих СУБД размеры 1/50/200 подтвердили `pagePlusBatchSelects=3 batchSelects=1 businessTables=0`.
Проверены отсутствие бизнес-таблиц, историческое имя, маскированные/секретные значения вне
DTO, неизменяемость/порядок карты, удаление между запросами, отсутствие/нечитаемость payload,
неизвестная версия, передача ошибки БД. Регрессии 12.5/12.6 и прежнего HistoryPanel прошли.
Временный PostgreSQL остановлен и его каталог удалён скриптом; рабочая БД не использовалась.

Логи: `work/diagnostics-review-20261201/dg2-12-7-module.log`,
`dg2-12-7-baseline.log`, `dg2-12-7-integration.log`.
Полный набор тестов проекта и визуальная приёмка не запускались. Коммит/push не выполнялись.
