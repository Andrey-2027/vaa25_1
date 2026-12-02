# ДГ2-06.9 — сквозная приёмка сбора истории

Дата: 01.12.2026, Europe/Moscow.

Статус: **06.9 выполнен; ДГ2-06 технически принят в объёме сбора/сохранения истории**.

## Объём приёмки

Проверяется путь от настоящих JPA-сущностей приложения и событий Hibernate до
неизменяемого снимка, commit/rollback и durable-записи entity_change_log. Используются
реальные Hibernate SessionFactory, JpaTransactionManager, Spring JDBC и PostgreSQL/H2.
Методика не подменяет приёмку UI или бизнес-сервисов/RLS: Spring/Vaadin-приложение
и сервисные aggregate handlers в этих сценариях не запускаются. Проверяется именно
модуль сбора/сохранения истории, расположенный на Hibernate-границе.

До 06.9 подробные сценарии выполнялись в основном на специализированных тестовых
сущностях. NomAttributeValue отдельно проверялся подачей событий с Mockito session;
лимиты строк проверялись на уже захваченных снимках. Добавлен FieldAuditAcceptanceIT
с действительными классами приложения и их действительными JPA-отображениями.

Изолированный persistence unit содержит PrdSpec, PrdSpecMtr, PrdSpecOper, Journal,
Nomenclature, NomAttributeValue, AttributeType, AttributeValue, UnitOfMeasurement,
GroupNom, Oper, Workshop, Branch и прежние служебные сущности fixture. Настройка
включения аудита читается из основного application.properties; отдельные классы
строк в whitelist не добавляются. Справочники создаются без аудита до сценариев,
далее включаются поставляемый whitelist родителей и заданные тестом маски полей.

## Матрица

| Критерий | Сквозное подтверждение |
| --- | --- |
| Родитель и строки спецификации | Реальная PrdSpec + PrdSpecMtr + PrdSpecOper записываются одним событием родителя; исторические код/имя, ID/номер строк, quantity и ссылка сохраняются |
| Нет SQL ради подписи | Создание шапки и двух строк — ровно 3 INSERT после явной подготовки ссылок; повторный UPDATE — ровно 2 DML; прокси родителя/номенклатуры остаются неинициализированными |
| Повторные изменения | Qt 1 → 2 → 3 даёт одну изменённую строку, первое old и последнее new; UPDATE → DELETE даёт одну удалённую строку с исходным Qt |
| Rollback реальных строк | INSERT/UPDATE/DELETE PrdSpecMtr с flush и rollback не добавляют историю и не меняют фактическое количество/значение бизнес-строки |
| Маски | comment шапки, route строки и attrType реквизита исключают секрет из текста/подписи/reference-метаданных; значения явно MASKED |
| Исторические подписи | Первоначальные payload и record_name спецификации неизменны после переименования и удаления PrdSpec и связанной Nomenclature |
| Реквизиты номенклатуры | Настоящая NomAttributeValue пишется как событие Nomenclature; INSERT/UPDATE/DELETE, old/new reference ID и доступное имя AttributeValue; rollback удаления не пишет историю |
| Ленивая ссылка реквизита | UPDATE attrValue ссылается на обе неинициализированные ссылки и родителя; только 1 UPDATE, дополнительных SELECT нет |
| Реальный лимит строк | В одной транзакции 205 PrdSpecMtr, UPDATE пропущенной строки и отмена двух INSERT; ровно 208 DML, родитель не загружается, после commit 203 реальные строки и added=203, removed=changed=0 |
| Полнота лимита | rows содержит фактически сохранённые подробности, totalRows=203, omittedRows=203-storedRows и rowsTruncated=true; также действует общий байтовый предел |
| Формат/хранение | payload_version=2 у новых записей; прежний массив/счётчики сохранены; миграция, старые конструкторы/писатели и parser покрыты регрессией 06.8 |

Чтение/инициализация ссылок для подготовки бизнес-действия выполняется явно до
начала замера. В замер включаются persist/flush и весь захват аудита. Отдельный JDBC
INSERT самого аудита после commit ожидаем и не считается лишним чтением подписи.
При удалении родителя работают его настоящие cascade/orphanRemoval; необходимые
бизнес-SELECT каскада не объявляются SELECT, вызванными аудитом.

## Найденное при приёмке исправление

Первый целевой набор (acceptance-tests.log) прошёл: 49 тестов. При дополнительной
сверке реальных RlsLabels у NomAttributeValue выявлен пробел: пути code="nomenclature"
и name="attrType" оканчиваются на загруженной ссылке. Safe-state уже содержал её
code/name, но label ожидал скаляр и возвращал пустую подпись строки.

FieldAuditLabels теперь читает стандартный code/name из уже санитизированной карты
терминальной ссылки. Это не вызов getDisplayName/toString и не обход JPA-сущности
после commit. Для неинициализированной ссылки или отсутствующего code/name остаётся
null; связанные поля не выдумываются. Маски работают до чтения карты.

Добавлены утверждения о code=ATTR-NOM и name=Color у настоящего реквизита, затем
повторная запись с маской attrType: имя строки null, Color отсутствует во всём payload,
reference не сохраняется, значение MASKED. После исправления повторяется весь
целевой набор, поскольку изменился производственный helper. Публичный API и версия
формата не меняются; fingerprint telemetry обновлён штатным алгоритмом, 132 файла.

## Команды

```powershell
./target/diagnostics-dg2-06-9/check-postgresql.ps1 `
  -Tests 'FieldAuditAcceptanceIT,FieldAuditStorageIT,HistoryPanelCompatibilityTest,FieldAuditLimitsIT,FieldAuditFoldingIT,FieldAuditRowDetailsIT,FieldAuditSectionsIT,FieldAuditLabelsIT,FieldAuditTransactionsIT,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformTelemetryModuleTest,PlatformArchitectureTest,PlatformCoreBoundaryTest' `
  -LogName final-tests.log
```

Окончательный результат после исправления: **49 тестов, 0 failures/errors/skipped,
BUILD SUCCESS**. Логи final-tests.log/final-run.log. Приёмочная матрица выполнена
на H2 и PostgreSQL, все PostgreSQL-методы включены, пропусков нет.

Новый acceptance-класс — 2 тестовых метода, каждый содержит всю матрицу на своей БД.
Остальной набор проверяет транзакционные границы и отказы аудита, состояния значений,
маски/байты/200 строк, свёртку, совместимость схемы/API и старого просмотра, архитектуру.
Исходный успешный запуск сохранён отдельно в acceptance-tests.log/acceptance-run.log.

Модуль после исправления:

```text
mvn -B -o -f platform-telemetry/pom.xml -Dtest=TelemetrySeamBridgesTest,FieldAuditSelfTestMeasurementTest install
```

Результат модуля: 5 тестов прошли, BUILD SUCCESS, telemetry-tests.log.
`./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` — exit 0,
dependencies-validation.log. API baseline проверяется без write-флага и не обновляется.
Сообщение CHECK-отказа audit_commit_probe в FieldAuditTransactionsIT — намеренная
проверка health при сбое отдельной записи истории после бизнес-commit.

Логи: target/diagnostics-dg2-06-9. Maven 3 из IntelliJ IDEA 2025.2.3, AxiomJDK 21,
offline repo target/diagnostics-dg2-03-m2 с tail C:/Users/strim/.m2/repository,
Mockito javaagent 5.20.0. PostgreSQL 17 — временный кластер 127.0.0.1:55470,
случайные схемы и очистка в finally. Рабочая БД пользователя не используется.
Полные прогоны не запускаются, браузерный UI не меняется.

Финальный `git diff --check` — exit 0. Оба плана остаются локальными под gitignore;
порт 55470 свободен, временных каталогов pg-* нет. Коммит и push не выполнялись.

## Границы результата

ДГ2-06 закрывает сбор/сохранение истории; новый серверный поиск, JpaFilterGrid основного
списка и InMemoryFilterGrid подробностей относятся к ДГ2-12/13, переходы — к ДГ2-14.
Для запуска нового writer/reader на существующей PostgreSQL остаётся необходимой
миграция scripts/telemetry-history-storage-postgresql.sql из 06.8; на рабочей БД она
в этой приёмке не выполнялась. После commit нет атомарной outbox-гарантии при падении
процесса до записи аудита — эта ранее оговорённая граница сохраняется.
