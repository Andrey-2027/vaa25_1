# ДГ2-14.2 — команда истории в карточке

Дата: 09.12.2026. Основание: [план](../../plans/diagnostics-rework-work-plan-v2.md),
[решения 14.1](diagnostics-dg2-14-1-20261209.md).

## Результат и граница этапа

Реализована платформенная команда `item.history` («Ещё → История изменений»)
с optional SPI `RecordHistoryOpener`. Публичные конструкторы ItemForm сохранены.
FormResolver передаёт ленивый provider в named/default custom и generic карточки;
обе формы размещения используют одну командную инфраструктуру. Обновление доступности
выполняется также при attach и смене сущности. При отсутствии адаптера команда скрыта.

Прикладного адаптера ещё нет: реальное открытие общей ленты в диалоге поверх карточки,
policy whitelist/@FieldAudit плюс собственные writers регистров цен/учётных объектов,
пустая история и интеграция с HistoryWorkspace остаются в 14.3.
14.2 проверяет контракт посредством тестового адаптера; пользовательский сквозной показ
этим не объявляется выполненным. Старый ItemHistory reader (limit 200), Grid и собственный
JSON parser удалены; fallback к ним при отсутствии адаптера не выполняется.

## Доступ, ключ и состояние карточки

- Команда видима только аутентифицированному ROLE_ADMIN и поддерживаемому типу.
  Handler повторяет проверку роли до обращения к SPI; изменение прав после показа
  меню не позволяет открыть историю. Адаптер обязан повторять проверку перед чтением.
- Поддержка типа определяется без JDBC и без проверки наличия событий.
- Новый корневой объект получает объяснение о необходимости сохранения; сохранение
  автоматически не вызывается. Неположительный ID отвергается.
- Для секции используются parentEntity/parentField и ID фактического родителя,
  включая наследуемое приватное поле. ID строки никогда не подставляется вместо ID
  родителя. Отсутствующий/незагруженный владелец или неверное отображение дают отказ
  с понятным сообщением, новый родитель — объяснение об отсутствии сохранённой записи.
- Команда получает текущую удерживаемую сущность, не вызывает ItemForm.getEntity(),
  application getter родителя, применение bindings, save или flush. Проверены readonly,
  неизменность dirty baseline и переход сохранённая запись → новый экземпляр.
- Ошибка открытия и отказ доступа не выдаются за пустую историю; технические детали
  исключения в уведомление не попадают.

Маленький встроенный редактор строки секции («OK / Отмена») намеренно скрывает общую
CommandBar и не проходит через FormResolver. В текущий результат входят полноценные
карточки, включая карточки секций. Отдельно запрошенное расширение меню встроенного
редактора не реализовано без решения пользователя; оно не требуется для общего
контракта полноценной карточки и не должно незаметно менять UX редактора строки.

## Архитектурное уточнение относительно 14.1

Получение ID Hibernate proxy через обычный getter может инициировать SQL при JPA
proxy compliance. Прямой вызов Hibernate из platform-vaadin добавил бы ORM-зависимость
в UI и нарушил reviewed внешние границы модуля. Вариант чтения через reflection сам
по себе не решает ID неинициализированного proxy. Поэтому добавлен небольшой
`org.ipro.data.PersistentIdentity` в platform-core: проверка загруженности свойства
и получение Long ID через internal identifier proxy без его инициализации.
Платформа по-прежнему не импортирует org.ip, UI не получает прямую ORM-зависимость.
Тест с настоящим detached Hibernate proxy и `hibernate.jpa.compliance.proxy=true`
подтверждает ноль SQL и отсутствие инициализации.

Последствия: изменены два артефакта, обновлены их API baseline, module reviewed types,
число UI-типов 206 → 207, измерения public surface и разрешённое ребро
`org.ipro.form.registry -> org.ipro.form.spi`. Реестр фактически используемого
приложением API `platform-public-surface.txt` новыми SPI/helper не расширялся:
приложение начнёт использовать SPI только в 14.3, сейчас такие записи были бы stale.
Нового DDL, capture/retention/search semantics и бизнес-транзакций нет.

## Команды и результаты

JDK: `C:/Program Files/Axiom/AxiomJDK-21`.
Maven: `C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.2.3/plugins/maven/lib/maven3/bin/mvn.cmd`.
Во всех Maven-командах использованы общие параметры:

```powershell
-B -o `
  '-Dmaven.repo.local=C:/JavaProject/TestVaadin25/GitVaa25/target/diagnostics-dg2-13-1-m2' `
  '-Dmaven.repo.local.tail=C:/Users/strim/.m2/repository'
```

| Команда (дополнительно к общим параметрам) | Результат | Журнал в work/diagnostics-dg2-14-2/ |
| --- | --- | --- |
| `-f platform-vaadin/pom.xml '-Dtest=ItemHistoryTest,ItemFormCommandPanelTest,ItemFormDialogHostTest,FormResolverTest' test` | 48/0/0/0, BUILD SUCCESS | targeted-final.log |
| `-f platform-core/pom.xml clean install` | 321/0/0/0, BUILD SUCCESS | core-install-final.log |
| `-f platform-vaadin/pom.xml clean install` | 816/0/0/0, BUILD SUCCESS | vaadin-install-final.log |
| `'-Dtest=PlatformApiBaselineTest#artifactPublicSurfaceMatchesItsReviewedBaseline,PlatformPublicSurfaceTest#documentedMeasurementsMatchTheCode' '-Dplatform.api.baseline.artifact=platform-core,platform-vaadin' '-Dplatform.api.baseline.write=true' '-Dplatform.measurements.write=true' test` | 2/0/0/0, BUILD SUCCESS; намеренная запись новых API и измерений | api-record.log |

Числа: tests/failures/errors/skipped. Первые попытки выявили требуемые обновления
reviewed-list и фиксированного количества типов; исправлены, окончательные clean install
прошли. Старые журналы сохранены для прозрачности. Запись API не заменяет последующую
проверку baseline в режиме чтения.

Выбранные корневые гейты (строго с `-Dtest`, не полный прогон):

```powershell
mvn <общие параметры> `
  '-Dtest=PlatformApiBaselineTest,PlatformPublicSurfaceTest,PlatformArchitectureTest,PlatformDependencyDirectionTest,PlatformSubsystemClosureTest,PlatformVaadinModuleTest,PlatformWritePathLifecycleTest,PlatformCoreBoundaryTest,PlatformTelemetryModuleTest,PlatformPackageDependencyMatrixTest,WorkspaceManifestTest' `
  '-Dplatform.api.baseline.artifact=platform-core,platform-vaadin' test
```

Результат: **58/0/0/0, BUILD SUCCESS, exit 0**, 2 мин 49 с; журнал `gates.log`.
API baseline и измерения повторно проверены в режиме чтения.

```powershell
pwsh -NoProfile -File scripts/bootstrap-local-dependencies.ps1 -ValidateOnly
```

Проверены manifest, граф/POM/координаты, layout и все fingerprints; результат:
`Manifest, dependsOn graph, POM edges, published coordinates, workspace layout and source fingerprints are valid.`
Журнал `validate.log`, **exit 0**. ValidateOnly не требует разрешения JDK/Maven.

Новые отпечатки в scripts/local-dependencies.json:

| Артефакт | Файлов | SHA-256 |
| --- | ---: | --- |
| platform-core | 194 | e0b86aa322bc0b7c8094c5790f9adf1ebdfe357dfb40fc03bee473e88db0afd5 |
| platform-vaadin | 343 | c72053bdb6e9fd83f03959d24a9623641de64ac8c414c02e0c168a1687fd86ff |

Полный прогон приложения не запускался. Commit/push не выполнялись.
Следующий этап — 14.3; результаты 14.2 не закрывают 14.3–14.6 и общую приёмку ДГ2-14.
