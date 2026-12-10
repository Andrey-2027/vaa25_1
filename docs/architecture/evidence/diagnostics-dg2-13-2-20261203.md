# ДГ2-13.2 — общий читатель и неизменяемая модель подробностей

Дата: 03.12.2026, Europe/Moscow. Статус: **реализован, целевые проверки пройдены**.
Общий строгий ValidateOnly остаётся красным из-за исходного drift platform-query, см. ниже.

## Результат и совместимость

Добавлены публичные `org.ipro.telemetry.api.FieldHistoryDetails` и `FieldHistoryDetailsReader`.
Прежние FieldHistory, Details(Row, payload), search/count/details/summaries и их конструкторы
сохранены. UI, писатель, JSON и схема БД не менялись. Читатель принимает `(Integer version, String payload)`
или существующий Details, не обращается к БД, метаданным и текущим бизнес-записям.
Проверка прав остаётся у сервиса, выдающего Details; самостоятельный разбор уже полученной строки
не является новым путём чтения БД или обходом прав.

Модель содержит поля, разделы, строки, действия и сохранённые значения/ссылки. Коллекции
копируются в неизменяемые списки/наборы. Ключи строятся по позиции в исходном событии;
одинаковые пути и повторные ID строк не сливаются. Сохраняются технические пути, ID, номер,
код/имя строки, доступный тип и исторические подписи ссылок, loaded, исходная длина и сокращение.

Виды значения: ABSENT, NULL, EMPTY, MASKED, UNAVAILABLE, SCALAR, REFERENCE.
MASKED/ABSENT/NULL/UNAVAILABLE не возвращают прикреплённый сырой текст и ссылки.
Неизвестный kind даёт UNAVAILABLE с UNKNOWN_VALUE_METADATA. В legacy отсутствие стороны
без метаданных означает NOT_RECORDED, а не утверждение ABSENT. Неизвестное/отсутствующее
действие строки не превращается в UPDATE. Legacy и промежуточный JSON читаются без переписывания;
новая неизвестная версия, отсутствие payload и нечитаемый формат различаются.

Сохранённая полнота (RowCounts, capture: omittedFields/omittedSections, лимиты и флаги)
отделена от ограничений чтения DTO. Неизвестные значения остаются null. Ограничение сводки
SUMMARY_TRUNCATED не переносится на полноту подробностей. Ограничение чтения READ_LIMIT
не переписывает source total/stored/omitted и не выдаёт прочитанный список за весь источник.

## Общие правила и выбранное решение

Отдельный UI-парсер дал бы ещё одну интерпретацию масок, старых форм и счётчиков.
Вместо этого существующий FieldHistorySummaries делегирует публичному reader.summarize:
сводка и подробности используют один разбор/валидацию формы и capture-семантику.
При чтении подробностей дерево JSON разбирается один раз. Проекция summaries по-прежнему
отдаёт только пути/счётчики/предупреждения, без значений, ссылок и исходного JSON.
Поисковые предикаты SQL не переписывались; согласованность проверена существующим
56-сценарным корпусом и сравнением доступных значений подробностей с Java-извлечением всех payload корпуса.

Пределы: 1 Mi UTF-16 единиц payload (как у прежней сводки), вложенность JSON 32,
200 разделов, 200 строк глобально и 2000 полей глобально (включая поля строк),
65536 UTF-16 единиц отображаемого значения/подписи. Пути/ID тоже ограничены;
срезы строк не разрывают surrogate pair. Слишком большой документ отклоняется как UNREADABLE,
сокращение DTO явно помечается READ_LIMIT. Числа читаются с BigDecimal, но экспонента,
разворачивающаяся в чрезмерно большой текст, не создаёт неограниченную строку.
Ограничения относятся к разбору старых данных и не меняют бюджеты записи аудита.

## Проверки и команды

Все логи и источники временного стенда: `work/diagnostics-dg2-13-2/`.

Модуль:

```powershell
$env:JAVA_HOME='C:/Program Files/Axiom/AxiomJDK-21'
& 'C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd' -B -o -f platform-telemetry/pom.xml '-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar' '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-13-1-m2' '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository' clean install
```

**184 теста, 0 failures/errors/skipped, BUILD SUCCESS.** Итоговый лог `module-final.log`;
предыдущий финальный по поведению `module.log` также содержит 184 успешных теста.
Новый FieldHistoryDetailsReaderTest: 9 сценариев — виды/маски, capture/длины, legacy,
глобальные бюджеты и ключи, неизменяемость вложенных коллекций, ошибки/версии/экспоненты,
Unicode, отличие сводки от подробностей и все payload общего поискового корпуса.

Приложение / временные H2 и PostgreSQL 17.10:

```powershell
& ./work/diagnostics-dg2-13-2/check-postgresql.ps1 -Tests 'FieldHistoryPersistenceIT,FieldHistorySummariesPersistenceIT,FieldAuditSearchAdaptersIT,HistoryPanelCompatibilityTest,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformTelemetryModuleTest' -LogName integration.log
```

**26 тестов, 0 failures/errors/skipped, BUILD SUCCESS, 53.610 s.** В этом стенде baseline
фильтруется только на изменённый platform-telemetry. Проверены чтение фактически сохранённого
Details новым reader без дополнительных SELECT, сохранность raw JSON, невыдача скрытых значений,
прежние search/count, H2/PG JSON-предикаты, пакетные сводки 1/50/200, старый HistoryPanel,
API baseline и reviewed-границы телеметрии. PostgreSQL изолирован на loopback:15484 и удалён после прогона.
Рабочая БД не использовалась. Браузерные/полный прикладной прогон сюда не входят.

Обновлены только baseline телеметрии, её reviewed-состав в PlatformTelemetryModuleTest
и измерение platform-artifact-files: 988 → 990. Реестр имён, используемых приложением,
не расширен заранее: новые API пока не названы в app main; их использование появится при подключении UI.
Частные/legacy-internal зависимости не добавлялись.

## Fingerprint и общий ValidateOnly

`diagnose-source-fingerprint.ps1 -ProjectId platform-telemetry` использован для вычисления
ordinal v2; в local-dependencies.json обновлена только запись telemetry: 143 файла,
SHA-256 `57756c676624cfc9564d57c5c4cc5612f2764514c2a7d58df5453dab564de6a3`.
Модуль установлен в изолированный Maven-репозиторий; зависимые платформенные модули не менялись,
приложение перескомпилировано и проверено с этим артефактом.

`bootstrap-local-dependencies.ps1 -ValidateOnly` — **exit 1**, drift существующих изменений
platform-query (ожидается `16ce4352…`, фактически `32317378…`). Это изменение было в рабочем
дереве до 13.2; его fingerprint и код в этой задаче не исправлялись.
Диагностический `-ValidateOnly -AllowSourceDrift` завершился с exit 0 и предупреждением;
это не замена строгого гейта и не объявляется его успешным прохождением.
Согласованность собственного fingerprint проверяется отдельно после итоговой сборки.

Первый интеграционный запуск (`integration-before-gates-fix.log`) выявил:
устаревший локальный platform-core с другой сигнатурой DeclaredNameBridge (не входит в изменения),
необновлённое число исходных файлов и преждевременное добавление ещё не используемых app API
в реестр app-ссылок. Последние две причины исправлены; финальный прогон 26 тестов зелёный.
Сигнатуры platform-core не менялись и его baseline не переписывался.

## Следующий шаг

13.3 подключает серверный список. Этот подэтап не реализует UI, роли дополнительных реквизитов,
новые operation/instance/run колонки, ленту или фактический MS SQL. Существующие несвязанные
изменения platform-query и других рабочих файлов сохранены; коммит/push не выполнялись.
