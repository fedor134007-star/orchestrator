# Документация платформы

Общая документация по всем модулям монорепозитория «Платёжная платформа».

| Файл | Что показывает |
|---|---|
| [`c4-container.puml`](c4-container.puml) | C4-контейнеры всей платформы: individuals-api, person-service, transaction-service, их БД, Kafka, Keycloak, Payment Provider, Nexus, наблюдаемость |

## Sequence-диаграммы

| Файл | Сценарий |
|---|---|
| [`sequences/01-registration.puml`](sequences/01-registration.puml) | Регистрация: individuals-api → person-service → Keycloak (с компенсацией) |
| [`sequences/02-login.puml`](sequences/02-login.puml) | Вход через Keycloak |
| [`sequences/03-refresh-token.puml`](sequences/03-refresh-token.puml) | Обновление токена |
| [`sequences/04-current-user.puml`](sequences/04-current-user.puml) | Профиль текущего пользователя |
| [`sequences/05-person-create.puml`](sequences/05-person-create.puml) | person-service: создание агрегата + аудит Envers |
| [`sequences/06-person-update.puml`](sequences/06-person-update.puml) | person-service: PATCH + аудит |
| [`sequences/07-person-delete.puml`](sequences/07-person-delete.puml) | person-service: soft / hard удаление |
| [`sequences/08-transaction-deposit.puml`](sequences/08-transaction-deposit.puml) | transaction-service: пополнение |
| [`sequences/09-transaction-withdrawal.puml`](sequences/09-transaction-withdrawal.puml) | transaction-service: вывод |
| [`sequences/10-transaction-transfer.puml`](sequences/10-transaction-transfer.puml) | transaction-service: перевод |

## Документация по отдельным сервисам

| Сервис | Где |
|---|---|
| transaction-service | [`../transaction-service/docs/`](../transaction-service/docs/) — C4, компоненты, блок-схема, модель данных, жизненный цикл статусов |

## Как отрендерить

* **IntelliJ IDEA** — плагин *PlantUML Integration*;
* **VS Code** — расширение *PlantUML*, `Alt+D`;
* **онлайн** — <https://www.plantuml.com/plantuml/uml/>.

`c4-container.puml` использует C4-PlantUML (`!includeurl`) — при рендере нужен доступ в интернет.
Sequence-диаграммы — обычный PlantUML, без внешних зависимостей.
