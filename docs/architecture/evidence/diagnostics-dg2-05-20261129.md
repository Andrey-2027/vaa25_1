# ДГ2-05 — завершение хранения трасс и проверка перезапуска

Дата: **29.11.2026**, Europe/Moscow. **ДГ2-05 технически завершён.**
Оставшийся подэтап **05.6** прошёл на полном Spring Boot/Vaadin-приложении
в двух последовательных JVM с одной PostgreSQL. Исправлений рабочего кода не потребовалось.
Результаты 05.1–05.5 и ссылки на их прогоны сохранены в
[общем плане](../../plans/diagnostics-rework-work-plan-v2.md#дг2-05-хранение-трасс-только-в-бд-и-жизненный-цикл).

## Стенд и способ проверки

Отдельный временный кластер PostgreSQL 17.10 на `127.0.0.1:55461`, база
`diagnostics_restart`, схема `public`. PostgreSQL продолжала работать между двумя
запусками приложения; схема и данные повторно не создавались.
Пользовательская PostgreSQL и её данные не использовались.

Запускался `org.ip.Application` с актуальным `platform-telemetry`, профилем `test`,
на `127.0.0.1:18116`. Тестовый драйвер открывал окна через штатный `TraceService`,
снимал состояние БД/сервиса и вызывал `ApplicationContext.close()` по файловому сигналу.
После завершения первого процесса запускался новый процесс с теми же настройками подключения.
Это два полных запуска приложения с Tomcat, JPA и Hikari, а не пересоздание одного сервиса в памяти.

Chromium входил как тестовый `admin` и открывал штатный `/lists/nomenclature`.
Так получена настоящая TRACE `listPage:Nomenclature`, без вставки синтетического payload.
Тестовый маршрут `/diagnostics-restart-probe` содержал штатный `TracePanel`, через который
после перезапуска открывались подробности и скачивались файлы.
Маршрут и драйвер находятся только в локальных материалах проверки и не включены в приложение.

## Результаты 05.6

| Проверка | Фактический результат |
| --- | --- |
| Один экземпляр, разные запуски | `instanceId=diagnostics-restart-probe` сохранён; PID `19172` → `27112` |
| Новый `runId` | `730eb9b5-1d5b-46ca-9942-32c218587ccf` → `26945192-897f-4d35-a20f-db1fb4d0e46d` |
| Настоящая TRACE до остановки | Запись **#8**, 12 JDBC-выполнений; сохранены все 12 текстов и интервалов, `complete=true`, пропусков нет |
| Сохранность записи | После перезапуска ID, payload и происхождение #8 не изменились; исходный `runId` остался в строке и payload |
| Открытие | Chromium открыл #8 в штатном диалоге подробностей с водопадом и SQL |
| Скачивание | Получены `trace-8.json` и `trace-8.txt` через настоящие HTTP-загрузки. JSON побайтно совпал с payload до остановки; TXT сохранил исходный `runId`, JDBC и SQL |
| Действующее окно | После загрузки из БД `adminActive=true`; строковое значение срока и все сохранённые окна совпали точно, включая микросекунды |
| Исходный срок | До и после рестарта: **29.11.2026 11:12:59,672900 МСК** (`2026-11-29T08:12:59.672900Z`) |
| Фактическое истечение | Первое наблюдение `adminActive=false`, активных окон 0 — **11:12:59,720138 МСК**, через 47,238 мс после исходного срока. Проверка опрашивала сервис раз в 100 мс; это время наблюдения, не измерение точного момента переключения |
| Истёкшие окна | Личное `expired-probe` и общее `*` остались выключены. Посторонний пользователь также не получил TRACE |
| Продолжение сбора после рестарта | Обычное открытие списка записало TRACE **#16** с новым `runId`; 12 JDBC-интервалов, `complete=true` |
| Штатная остановка | Оба процесса завершились с кодом 0. В обоих логах `Graceful shutdown complete`, затем публикация последнего окна, закрытие JPA и Hikari; ошибок/таймаутов остановки нет |
| Файловое хранение | Автоматический каталог `logs/traces` не создан; JSON/TXT существуют только как результаты запрошенного скачивания |

JSON #8: **7039 байт**, SHA-256
`2cb9a509ef7655e411cbec8f7eb5528f448c77eb659e91a91f76008bbcea9eb0`.

## Команды и результаты

Из корня репозитория; Maven — bundled Maven IntelliJ IDEA 2025.2.3,
JDK — `C:/Program Files/Axiom/AxiomJDK-21`.

```powershell
$mvn = 'C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd'
$env:JAVA_HOME = 'C:/Program Files/Axiom/AxiomJDK-21'
$repo = '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-03-m2'
$tail = '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository'
$agent = '-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar'
& $mvn -B -o -f platform-telemetry/pom.xml $agent $repo $tail install
& $mvn -B -o $repo $tail -DskipTests -Dvaadin.skip=true compile
& ./target/diagnostics-dg2-05-6/check-restart.ps1
node target/diagnostics-dg2-05-6/verify-evidence.cjs
& ./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly
```

- Модуль: **BUILD SUCCESS; 151 тест, 0 failures/errors/skipped**.
- Приложение: **BUILD SUCCESS**.
- Сквозной сценарий: **exit 0**, все 7 итоговых проверок `PASS`.
- Независимая проверка сохранённых материалов: **exit 0, PASS**; точное совпадение
  сроков, строк БД и JSON, разные происхождения двух запусков, подтверждённое истечение.
- `ValidateOnly`: **exit 0**; manifest, граф зависимостей, POM edges, координаты,
  layout и fingerprints валидны.

Первый запуск Maven без явного Mockito javaagent завис при динамическом attach;
остановлен, затем приведённая выше команда с javaagent завершилась успешно.
Из песочницы TCP к локальной PostgreSQL был запрещён; сквозной сценарий выполнен
с разрешённым локальным подключением. Отказов проверки приложения это не выявило.

## Материалы

- [Итог сквозного прогона](../../../target/diagnostics-dg2-05-6/result.log),
  [независимая проверка](../../../target/diagnostics-dg2-05-6/evidence-check.json).
- [Состояние первого запуска](../../../target/diagnostics-dg2-05-6/first.json),
  [состояние второго](../../../target/diagnostics-dg2-05-6/second.json),
  [наблюдение истечения](../../../target/diagnostics-dg2-05-6/second.expiration.json).
- [Строка TRACE до остановки](../../../target/diagnostics-dg2-05-6/first.traces.json),
  [строки после рестарта](../../../target/diagnostics-dg2-05-6/second.traces.json).
- [Скачанный JSON](../../../target/diagnostics-dg2-05-6/after-restart.json),
  [скачанный TXT](../../../target/diagnostics-dg2-05-6/after-restart.txt),
  [снимок открытой трассы](../../../target/diagnostics-dg2-05-6/after-restart.png).
- [Первый процесс](../../../target/diagnostics-dg2-05-6/first.log),
  [второй процесс](../../../target/diagnostics-dg2-05-6/second.log),
  [проверка Chromium](../../../target/diagnostics-dg2-05-6/second-browser.log).
- [Модуль](../../../target/diagnostics-dg2-05-6/module.log),
  [компиляция приложения](../../../target/diagnostics-dg2-05-6/application-compile.log),
  [ValidateOnly](../../../target/diagnostics-dg2-05-6/validate.log).
- [Драйвер полного приложения](../../../target/diagnostics-dg2-05-6/RestartProbe.java),
  [сценарий стенда](../../../target/diagnostics-dg2-05-6/check-restart.ps1),
  [браузерный сценарий](../../../target/diagnostics-dg2-05-6/check-browser.cjs),
  [проверка материалов](../../../target/diagnostics-dg2-05-6/verify-evidence.cjs).

Проверка повторяема в текущем workspace: сценарий компилирует драйвер, используя
сохранённый classpath `target/diagnostics-dg2-05-ui/run.args`, и создаёт новый тестовый кластер.
После проверки оба приложения и тестовая PostgreSQL остановлены; действующего стенда по URL нет.
Полная регрессия остальных этапов диагностики здесь не выполнялась.
Коммит/push не выполнялись; планы остаются локальными.
