# ДГ2-13.5 — обычные секции и сводки по разделам

Дата: 04.12.2026. Подэтап выполнен в пересмотренном объёме. ДГ2-13 целиком не закрыт.
Основание — окончательный вердикт пользователя и обсуждение «ИсторияСущностей_Уточнения1.txt»:
атрибуты не выделяются, разные секции получают отдельные вкладки. Ранние предложения
об особой роли, новом владельце и keyed-записи не приняты автоматически.

## Изменения

Удалены неиспользуемые `HistoryAttribute`, `HistoryAttributeMetadata` и отдельный тест
валидатора роли. Исходники/проверки/актуальные API baseline больше не ссылаются на эти типы.
Убрана добавленная в 13.4 прямая зависимость telemetry → contracts: оставшиеся обращения
к аннотациям в захвате — прежние строковые/reflection-контракты; новых compile-импортов нет.
Contracts по-прежнему приходит транзитивно через settings. Reviewed-состав и точные зависимости
модулей сверены тестами. Протокол 13.4 оставлен историческим, без переписывания результатов.

`FieldHistory.Summary` расширен неизменяемым `sections`: до 12 SectionSummary, каждый с key
позиции в снимке, полным техническим path до 512 UTF-16 единиц, RowCounts и собственными
признаками ограничений. Позиционные ключи совпадают с подробностями; одинаковые пути не сливаются.
Это ограниченный список, а не карта с потерей повторяющихся записей старого/некорректного снимка.
Слишком длинные пути пропускаются с SUMMARY_TRUNCATED, не превращаются усечением в другой ключ.

Счётчики каждой секции читаются общим sectionCounts, который используется в подробностях.
Общий итог остаётся прежним: capture, а при его отсутствии — доступные итоги всех секций,
включая не вошедшие в ограниченную разбивку. Он не распределяется по догадке и не прибавляется
повторно. Старый пятиаргументный конструктор Summary сохранён и задаёт пустую разбивку.
Неизвестные значения остаются null, отсутствие разбивки не означает нулевое число строк.
Ни old/new, ни ID/имена строк, ни подписи значений/ссылок в SectionSummary не передаются.

HistoryLabels кэширует названия секций из TableSectionMetadata.title по владельцу и сохранённому
ключу типа строки; без объявления используется технический ключ. HistoryPanel выводит отдельные
счётчики секций, без повторного общего итога; старые производители без разбивки сохраняют fallback.
Подписи ограничены 80 символами, текст сводки — 1024, усечение явно обозначено и Unicode-безопасно.
Значения остаются в подробностях. Не вводились новые переключатели/настройки или специальная
логика класса NomAttributeValue. Сами вкладки и полная панель — следующий подэтап 13.6.

Сверена первая страница пользовательского PDF по ранее отрисованному
`work/diagnostics-dg2-13-4/mockup-1.png`: список содержит подписи и счётчики, без old/new;
компактность и отдельные технические сведения сохраняются. Новое решение о вкладках
имеет приоритет над прежним макетом. Живая браузерная визуальная приёмка здесь не проводилась.

## Обычный захват и поиск

Production-захват, модель сущностей, способ бизнес-сохранения, JSON и DDL не менялись.
Фактический ключ секции в текущем снимке — простое имя класса строки (`PrdSpecMtr`,
`PrdSpecOper`, `NomAttributeValue`), а не имя коллекции родителя. Это проверено на реальных событиях.

FieldAuditAcceptanceIT на настоящих прикладных mappings/Hibernate/commit/writer проверяет:
две секции спецификации с совпадающими номерами, добавление/повторное изменение/удаление,
rollback, подписи загруженных ссылок, идентификаторы незагруженных ссылок, маскирование
имени атрибута и реальный лимит 205 строк. Для считываемых снимков дополнительно сверены
ключи/счётчики обычных секций в Summary и Details. Старые проверки количества SQL сохранены:
захват не инициализирует proxy и не добавляет SELECT ради подписи во flush.

Новый NomenclatureHistorySectionsIT использует настоящий Spring-контекст, lifecycle,
MetadataDrivenAggregateSaveService с EventSource.UI и ввод enteredValue — тот же серверный
путь, которым сохраняется карточка. Это интеграционная проверка серверной границы формы,
не автоматизированное нажатие кнопки в браузере. На временной H2 проверены:

- имя типа атрибута сохранено как имя обычной строки секции;
- номер строки отсутствует, оба поля attrType/attrValue остаются в подробностях;
- нормализованное значение сохранено и читается;
- после переименования AttributeType поиск по старому сохранённому имени находит событие;
- сводка содержит счётчик секции без имени строки и значения.

При первом запуске фикстура не установила функцию JSON-поиска H2; тест завершился ошибкой
IPRO_HISTORY_CONTAINS. Подготовка исправлена выполнением существующего
scripts/telemetry-history-search-h2.sql. Production-код для обхода ошибки не менялся.
Окончательный повторный прогон без write-флагов зелёный.
Без подписи читатель сохраняет её отсутствие и доступный ID; понятный UI fallback относится к 13.6.

## Команды и результаты

Логи, runner временного PostgreSQL и копии XML-отчётов:
`work/diagnostics-dg2-13-5/`.
JDK: `C:/Program Files/Axiom/AxiomJDK-21`.
Maven: `C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd`.
Общие флаги всех Maven-команд: `-B -o`,
`-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-13-1-m2`,
`-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository`.
Для telemetry и приложения также передан
`-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar`.

```powershell
mvn -f platform-contracts/pom.xml clean install
mvn -f platform-telemetry/pom.xml clean install
```

Результат: **6 и 187 тестов соответственно, BUILD SUCCESS, exit 0**;
failures/errors/skipped = 0. XML сохранены в contracts-reports/telemetry-reports.

```powershell
mvn '-Dtest=PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformContractsModuleTest,PlatformTelemetryModuleTest,HistoryPanelTest,HistoryLabelsTest,HistoryGridAdapterTest,HistoryPanelCompatibilityTest,NomenclatureHistorySectionsIT,NomAttributeValueItemFormTest' '-Dplatform.api.baseline.artifact=platform-contracts,platform-telemetry' test
```

Результат финального application.log: **51 тест, BUILD SUCCESS, exit 0**, без пропусков/ошибок.
Это проверка после намеренного обновления только затронутых baseline и d1-surface-measurements;
в финальном прогоне нет platform.api.baseline.write/platform.measurements.write.
XML сохранены в application-reports. Подтверждены старый конструктор, неизменяемость,
лимиты/повторяющиеся пути/старые снимки, подписи из метаданных, отсутствие N+1 и кэш 600 событий.

```powershell
./work/diagnostics-dg2-13-5/check-postgresql.ps1 -Tests 'FieldAuditAcceptanceIT,FieldHistorySummariesPersistenceIT,FieldHistoryPersistenceIT,HistoryGridAdapterPersistenceIT,FieldAuditLabelsIT,FieldAuditRowDetailsIT' -LogName postgresql.log
```

Результат: **12 тестов, BUILD SUCCESS, exit 0**, failures/errors/skipped = 0;
каждый из шести классов проверил H2 и PostgreSQL 17.10. XML — postgresql-reports.
Runner поднимает новый изолированный кластер только на 127.0.0.1:15486, проверяет абсолютный
путь перед удалением, останавливает сервер и удаляет кластер/временный пароль в finally.
Рабочая БД не использовалась. Для loopback-тестов требовался запуск вне сетевого sandbox.

Измерено на обеих СУБД:

- summaries для 1/50/200 событий с двумя секциями — **один пакетный SELECT**, бизнес-таблиц нет;
- search + summaries — **3 SELECT** (COUNT, страница, пакет), значения/имена строк не выходят в сводку;
- настоящий DataProvider панели: initial/filter/reset — **1 COUNT + 1 страница + 1 пакет**;
- догрузка — **0 COUNT + 1 страница + 1 пакет**; поиск за первыми 2000 событиями сохранён.

```powershell
./scripts/diagnose-source-fingerprint.ps1 -ProjectId platform-contracts
./scripts/diagnose-source-fingerprint.ps1 -ProjectId platform-telemetry
./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly
./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly -AllowSourceDrift
```

Обновлены только собственные v2 fingerprints:
contracts 44 файла, `b87c21d2d3c3711c31f787d1f3b02fcbbe63222c64444bf0130d3978a9c1b33a`;
telemetry 143 файла, `ce159818a5d23985351504ce5fd33697febd16cdca233951c6ed2294c69a2d21`.
Строгий ValidateOnly подтвердил оба, затем завершился **exit 1** на прежнем drift platform-query:
expected `16ce4352…`, actual `32317378…`. Чужие исходники/fingerprint не исправлялись.
Диагностический ValidateOnly -AllowSourceDrift — **exit 0**, DAG/POM/координаты корректны;
это не выдаётся за прохождение строгого гейта.

`git diff --check` по затронутым tracked-файлам — exit 0.
Планы, notes и данный evidence локальные; коммита/push нет.

## Границы результата

Вкладки/полная правая панель — 13.6; operation/instance/run — 13.7; лента — 13.8.
Адресная запись строк секций в этот этап не входит. Объёмная приёмка 100 011 событий,
полный итоговый прогон приложения, реальная MS SQL и пользовательская визуальная приёмка
этими целевыми проверками не закрываются.
