# ДГ2-06.6 — свёртка повторных изменений

Дата: 30.11.2026, Europe/Moscow.

Статус: **06.6 технически выполнен**. Следующий подэтап — 06.7.

## Исходное состояние и решение

В 06.5 rows содержал снимок каждого события Hibernate. Два UPDATE одной строки
давали две подробности и changed=2; INSERT с последующим DELETE выглядел как
добавленная и удалённая строка, хотя после операции её не существовало.
Скалярные изменения родителя также накапливались отдельными элементами по каждому flush.

Свёртка на стороне UI не исправила бы сохранённые счётчики и поиск, а повторное
чтение бизнес-таблиц после commit потеряло бы исходные значения. Выбрана свёртка
неизменяемых захваченных данных внутри существующего FieldAuditAccumulator.
Идентичность строки — раздел + ID внутри накопителя родителя. Область накопителя
по-прежнему определяется FieldAuditPublisher: транзакция, операция и entity/id родителя.
Новые глобальные карты, запросы к БД и публичный SPI не вводятся.

## Итоговая семантика

| Цепочка строки в одном накопителе | Результат |
| --- | --- |
| UPDATE → UPDATE | Одна UPDATE, у каждого поля первое old и последнее new |
| INSERT → UPDATE | Одна INSERT с итоговыми значениями и доступным полным состоянием |
| UPDATE → DELETE | Одна DELETE с доступным исходным состоянием до первого изменения |
| INSERT → DELETE | Нет итоговой строки и счётчиков added/removed |
| INSERT → UPDATE → DELETE | Нет итоговой строки и счётчиков |

Для DELETE после UPDATE имя/код/номер шапки строки также относятся к исходному
состоянию до первого UPDATE. Listener захватывает эти сведения из oldState события;
они не восстанавливаются по текущему объекту или БД. Для INSERT/UPDATE в шапке остаётся
последнее доступное состояние события. Маски применяются до попадания данных в накопитель.

В полях сохраняются первое oldReference и последнее newReference. Переход последней
ссылки в null удаляет newReference, а не оставляет промежуточную ссылку. Порядок
разделов/строк/полей устойчивый: LinkedHashMap по первому появлению ключа.

Счётчики added/removed/changed рассчитываются из итоговых действий строк, а не количества
flush. Пустой после отмены раздел не попадает в payload. Если не осталось других
полей/разделов, запись истории не публикуется: последняя сериализованная snapshot имеет
fieldCount=0, и существующая проверка publisher её отбрасывает. Другие изменения
того же родителя сохраняются. isEmpty накопителя учитывает отменённые строки также
для пути завершения операции без активной транзакции.

Скалярные поля родителя объединяются по имени: первое old/oldReference, последнее
new/newReference. Текущее правило типа INSERT/UPDATE/DELETE родителя не меняется;
полная отмена INSERT+DELETE самостоятельного родителя не заявляется этим подэтапом.
Равные итоговые строковые представления old/new сами по себе не удаляют изменение:
маски/сокращения могут скрывать различие исходных значений. Явные виды значений — 06.7.

Старый addSection(field, op) без ID продолжает считать события: без идентичности строки
достоверная свёртка невозможна. Это внутренний путь совместимости, listener использует
вариант с ID. Старый JSON-массив, поля счётчиков и rows/changes остаются читаемыми.
DDL и публичные сигнатуры не меняются; миграция для 06.6 не нужна. Fingerprint telemetry
обновлён штатным алгоритмом, 132 файла; API baseline не переписывался.

## Целевые проверки

FieldAuditFoldingIT запускает на H2/PostgreSQL цепочки UU, IU, UD, ID, IUD и UUU,
каждую с/без операции и с commit/rollback. Это 24 сценария на каждую БД внутри
двух тестовых методов. Между действиями принудительный flush; проверяется только
ожидаемый DML без дополнительных SELECT, отсутствие публикации до commit,
итоговое действие, счётчики, первые/последние значения, ссылки и маски.

Дополнительно проверены смешанные действия нескольких строк/разделов/родителей,
две операции в одной транзакции, две транзакции в одной операции, native Hibernate
commit/rollback и повторные скалярные изменения родителя.

Основной набор из корня workspace:

```powershell
./target/diagnostics-dg2-06-6/check-postgresql.ps1 `
  -Tests 'FieldAuditFoldingIT,FieldAuditRowDetailsIT,FieldAuditSectionsIT,FieldAuditLabelsIT,FieldAuditTransactionsIT,PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformTelemetryModuleTest,PlatformArchitectureTest,PlatformCoreBoundaryTest' `
  -LogName final-tests.log
```

Результат: **40 тестов, 0 failures/errors/skipped, BUILD SUCCESS**.
Регрессия 06.1–06.5, свёртка 06.6, API baseline без write-флага, публичная поверхность
и границы платформы прошли. Ожидаемый CHECK-отказ audit_commit_probe в логах относится
к негативной проверке health из FieldAuditTransactionsIT; этот тест также прошёл.

Модульная команда:

```text
mvn -B -o -f platform-telemetry/pom.xml -Dtest=TelemetrySeamBridgesTest,FieldAuditSelfTestMeasurementTest install
```

Модульные проверки прошли: 5 тестов, BUILD SUCCESS, telemetry-tests.log.
`./scripts/bootstrap-local-dependencies.ps1 -ValidateOnly` — exit 0,
dependencies-validation.log. Логи находятся в target/diagnostics-dg2-06-6.
Maven 3 из IntelliJ IDEA 2025.2.3, AxiomJDK 21, offline repo target/diagnostics-dg2-03-m2
с tail C:/Users/strim/.m2/repository и Mockito javaagent 5.20.0.
PostgreSQL 17 — временный кластер 127.0.0.1:55470, случайные схемы и очистка в finally.
Рабочая БД не используется; полные прогоны не запускаются.

Финальный `git diff --check` — exit 0. Планы остаются под gitignore; порт 55470
свободен, временных каталогов pg-* нет. Коммит и push не выполнялись.

## Отдельная сверка FilterGrid

Проверены объявления компонентов в src/main/java/org/ip/views/admin:

- JournalPanel.JournalGrid extends FilterGrid с серверным источником операций;
- TracePanel.TraceGrid extends JpaFilterGrid;
- EntitySummaryPanel использует InMemoryFilterGrid для загруженных метаданных;
- HistoryPanel (список и старый диалог полей), OperationDetailsView и OperationQueriesView
  пока используют обычный Vaadin Grid.

План истории (§2 и ДГ2-12/13) предусматривает серверный FilterGrid в основном списке
и InMemoryFilterGrid для полей/строк выбранного загруженного события. Не все таблицы
Диагностики уже приведены к этому варианту. В 06.6 UI не меняется.
