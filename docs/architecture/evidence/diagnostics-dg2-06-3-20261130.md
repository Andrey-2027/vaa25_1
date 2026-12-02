# ДГ2-06.3 — исторические подписи родителя и ссылок

Дата: 30.11.2026, Europe/Moscow. Реализован захват исторических представлений
в существующем field-аудите с сохранением публикации после commit из 06.1–06.2.

Статус: **06.3 технически выполнен**. Следующий подэтап — 06.4.

## Исходное состояние и решение

История хранила entity/id и массив изменений, без кода/имени родителя. Для ссылки
listener использовал Hibernate.getClass и getDisplayName: эти вызовы могли загрузить
прокси или связь внутри бизнес-геттера. После удаления родителя его подпись восстановить
из сохранённой истории было невозможно.

Добавление фиктивных полей подписи в массив изменений исказило бы fieldCount,
а замена массива новым envelope сломала бы существующий просмотр. Поэтому минимальная
часть хранения из 06.8 выполнена уже в 06.3: nullable record_code/record_name,
расширенный FieldChangeRecord с сохранённым восьмиаргументным конструктором и отдельный
аддитивный скрипт. Версия формата, подробности строк, индексы/поиск и новый UI остаются
в соответствующих следующих этапах.

Новый внутренний FieldAuditLabels читает состояние события и уже доступные поля.
Для родителя INSERT/UPDATE используется state, DELETE — deletedState. Пути код/имя
берутся из RlsLabels, без декларации — code/name. Дополнительная объявленная подпись
получается через существующий DeclaredNameSource/DeclaredNameBridge.

У моста появился совместимый default-вариант Class + Map. В него передаются только
захваченные скаляры и вложенные карты, после удаления маскируемых значений; управляемых
JPA-объектов там нет. Реализация в platform-core использует уже разрешённые пути
InstanceNameResolver. Старые lambda-провайдеры сохраняют совместимость; их потенциально
небезопасный объектный callback при flush не вызывается. Прямой зависимости telemetry
от core/приложения не добавлено, отдельный SPI не создавался.

## Сохранённые данные и ограничения

- Код/имя родителя — отдельные колонки, без увеличения fieldCount. Они захвачены в момент
  события и не зависят от последующего чтения, переименования или удаления записи.
- Прежние field/old/new и счётчики разделов сохраняются. Для ссылок дополнительно
  записываются oldReference/newReference: type, id, доступные code/name и loaded.
  Старый просмотр продолжает читать строковые old/new, не разбирая новую метаинформацию.
- Неинициализированный прокси даёт persistentClass и internalIdentifier без загрузки,
  включая строгий режим JPA proxy compliance. Неизвестные code/name остаются null.
- Бизнес-геттеры, getDisplayName, произвольный toString и Hibernate.getClass(proxy)
  при захвате подписей не вызываются. Доступные вложенные поля читаются без инициирования
  lazy-состояния. Недоступные сведения не восстанавливаются отдельным запросом.
- Маскируемый ссылочный атрибут сохраняет *** без reference-метаданных. Маскируемые
  поля исключаются также из путей подписи и карты, переданной провайдеру имени.
- Подписи ограничены размером колонок: code 200, name 500; сокращение не разрывает
  UTF-16 surrogate pair. Общие типы значений и видимые признаки лимитов относятся к 06.7.
- После flush транзакционный издатель удерживает прежние неизменяемые FieldChangeRecord
  с готовым JSON; повторного обхода сущностей в afterCommit нет. Rollback и health
  сохраняют контракт 06.1–06.2, атомарный outbox не добавляется.

В 06.3 не менялись whitelist строк, правила наследования аудита, свёртка повторений,
server search и интерфейс истории. Для строки, уже включённой в аудит, сохранён путь
к родителю с безопасным чтением его ID/доступной подписи; включение строк через родителя
и NomAttributeValue остаются в 06.4.

## Обновление существующей PostgreSQL

До запуска нового writer применить:

```text
scripts/telemetry-history-labels-postgresql.sql
```

Скрипт дважды проверен на H2/PostgreSQL: ADD COLUMN IF NOT EXISTS, обе колонки nullable.
Существующие строки сохраняют null; имена из текущих бизнес-таблиц не подставляются.
Базовый scripts/entity-change-log.sql и JPA-модель обновлены для новых установок.
Старый конструктор FieldChangeRecord пишет null-подписи и прежний payload.
Рабочая БД пользователя не изменялась; миграция проверялась только в изолированных схемах.

API baseline обновлён намеренно для telemetry/core: сохранены существующие сигнатуры,
добавлены новый конструктор/аксессоры подписей и state-варианты моста. Новые публичные
типы, расширение legacy-allowlist и смена ролей типов не понадобились. Reviewed-состав
telemetry включает новый package-private helper. Обновлены fingerprints двух модулей
и генерируемый замер количества файлов платформы.

## Целевые проверки

Основной сценарий из корня workspace:

```powershell
./target/diagnostics-dg2-06-3/check-postgresql.ps1 `
  -Tests 'FieldAuditLabelsIT,FieldAuditTransactionsIT,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformTelemetryModuleTest,PlatformArchitectureTest,PlatformCoreBoundaryTest' `
  -LogName final-tests.log
```

**32 теста, 0 failures/errors/skipped, BUILD SUCCESS**.
После дополнения проверок повторно выполнено:
`./target/diagnostics-dg2-06-3/check-postgresql.ps1 -Tests 'FieldAuditLabelsIT' -LogName labels-final.log`
— **2 теста, 0 failures/errors/skipped, BUILD SUCCESS**. Подтверждены сохранение
объявленного имени через state-вариант моста и соответствие fieldCount реальному
массиву изменений без искусственных полей подписей. Лог: labels-final.log.
Лог: target/diagnostics-dg2-06-3/final-tests.log. Проверка API telemetry/core выполнялась
без write-флага, после отдельного намеренного обновления baseline (api-update.log).

Проверены сохранение кода/имени и reference-метаданных, переименование и удаление,
ленивые ссылки/родитель, RlsLabels с codeSpec/nomenclature.name, маскирование,
ограничение длины/Unicode и повторная миграция со старым конструктором.
Счётчик Hibernate prepared statements при flush увеличивается только на ожидаемый
INSERT/UPDATE; прокси остаются неинициализированными. Запись самого аудита после commit
является ожидаемым отдельным JDBC INSERT, а не дополнительным чтением подписи.

Регрессия FieldAuditTransactionsIT подтверждает commit/rollback, поздний flush,
границы срока операции, native Hibernate, REQUIRES_NEW и отказ аудита с health.
Сообщения audit_commit_probe — намеренный CHECK-отказ в этом негативном сценарии.

Модули:

- `mvn -B -o -f platform-telemetry/pom.xml -Dtest=TelemetrySeamBridgesTest,FieldAuditSelfTestMeasurementTest install`
  — **5 тестов прошли**, telemetry-final.log.
- `mvn -B -o -f platform-core/pom.xml -Dtest=InstanceNameAuditStateTest test`
  — **3 теста прошли**, core-module-tests.log: объявленные пути из карт, жизненный цикл
  регистрации моста и совместимость старой lambda без вызова объектного пути.
- `./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` — **exit 0**,
  dependencies-validation.log; fingerprints: telemetry 132 файла, core 193.

Логи находятся в target/diagnostics-dg2-06-3. Maven 3 из IntelliJ IDEA 2025.2.3,
AxiomJDK 21, offline repo target/diagnostics-dg2-03-m2 с tail C:/Users/strim/.m2/repository,
явный Mockito javaagent 5.20.0. PostgreSQL 17 — временный кластер 127.0.0.1:55470,
случайные схемы и пароль, остановка/удаление в finally.

Первый прогон подтвердил сценарии PostgreSQL, но H2-тест ошибочно приводил возвращённый
JSON byte[] к Object.toString; чтение стенда исправлено на UTF-8. Ошибки декодирования
не исправлялись перекодированием исходников. Полные прогоны приложения и браузера не
запускались: пользовательский интерфейс в 06.3 не меняется.

Завершающая проверка `git diff --check` — exit 0. `git check-ignore` подтвердил,
что оба изменённых плана остаются локальными. После последнего интеграционного
прогона порт 55470 свободен, временных каталогов pg-* в каталоге проверки нет.
