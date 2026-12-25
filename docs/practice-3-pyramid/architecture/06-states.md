# А6. Состояния карты, результат авторизации и откат резерва

## Чего не хватало

В проекте перечислены статусы карты и описана логика авторизации, но нет диаграмм переходов между состояниями.

## Что сделано

На первой схеме показано, как меняется статус карты. На второй показано, как решение об оплате связано с резервом и его откатом.

## 1. Состояния карты

В описании карты не хватало начальных состояний и удаления. Для наглядности показаны переходы через ACTIVE. Метод `withData` допускает и прямую смену одного неактивного статуса на другой. Для смены статуса используются PATCH или массовое обновление. Удаление возможно из любого состояния внутри рамки.

```mermaid
stateDiagram-v2
    state "Карта до удаления" as CARD {
        [*] --> ACTIVE : POST /api/cards или генерация активной карты
        [*] --> INACTIVE : генератор выбрал статус INACTIVE
        [*] --> BLOCKED : генератор выбрал статус BLOCKED
        ACTIVE --> BLOCKED : PATCH устанавливает status=BLOCKED
        BLOCKED --> ACTIVE : PATCH снимает блокировку, status=ACTIVE
        ACTIVE --> INACTIVE : PATCH устанавливает status=INACTIVE
        INACTIVE --> ACTIVE : PATCH активирует карту, status=ACTIVE
        ACTIVE --> EXPIRED : в запросе явно задан status=EXPIRED
        EXPIRED --> ACTIVE : в запросе явно задан status=ACTIVE
    }
    [*] --> CARD : создание карты
    note right of EXPIRED
        Отказ по сроку возможен и у ACTIVE.
        Проверка даты не меняет статус карты.
    end note
    CARD --> DELETED : DELETE /api/cards/{pan} помечает карту удалённой
    DELETED --> [*] : обычный GET больше не находит карту
```

## 2. Результат авторизации и откат
В `TransactionStatus` есть только APPROVED и DECLINED. У резерва свои состояния RESERVED и ROLLED_BACK. Схема связывает решение Authorization, состояние резерва и итоговый ответ Switch.

```mermaid
stateDiagram-v2
    state "Авторизация" as AUTH
    state "Попытка отката" as TRY
    state "Резерв ROLLED_BACK" as RB
    state "Ответ DECLINED, код 96" as ERR
    [*] --> AUTH : получен запрос на авторизацию
    AUTH --> DECLINED : проверка карты отклонена до резерва
    AUTH --> APPROVED : CMS сохранил резерв RESERVED, Authorization вернул код 00
    DECLINED --> [*] : Switch возвращает клиенту причину отказа
    APPROVED --> [*] : отправка в RabbitMQ без исключения, ответ 00
    APPROVED --> TRY : LoggerClient вернул false после одобрения
    TRY --> RB : CMS отменил резерв и восстановил баланс
    TRY --> ERR : откат отклонён или нет ответа от Authorization
    RB --> ERR : Switch сообщает об ошибке публикации
    ERR --> [*] : клиент получил DECLINED с кодом 96
```

## Подтверждение по коду

| Связь | Что происходит | Файлы |
|---|---|---|
| Создание карты и ACTIVE | При одиночном создании карта активна. | [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [card-management/CardStatus.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/CardStatus.java) |
| Генерация и ACTIVE, INACTIVE, BLOCKED | Генератор назначает один из трёх начальных статусов. | [CardGeneratorService.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardGeneratorService.java) |
| PATCH, массовое обновление и статус карты | Запрос явно задаёт новый статус карты. | [CardController.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/controllers/CardController.java), [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [CardModelStatus.java](../../../services/common/src/main/java/com/processing/common/dto/cardmanagement/CardModelStatus.java), [card-management/Card.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Card.java) |
| DELETE и DELETED | Карта остаётся в БД, но обычный GET её не находит. | [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [card-management/Card.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Card.java), [CardEntity.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/CardEntity.java) |
| Проверка карты и DECLINED | Блокировка даёт код 05, истёкший срок даёт 54. | [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [DeclineOutcome.java](../../../services/authorization/src/main/java/com/processing/authorization/constants/DeclineOutcome.java), [AuthorizationResponse.java](../../../services/common/src/main/java/com/processing/common/dto/authorization/AuthorizationResponse.java) |
| Резерв RESERVED и APPROVED | Authorization одобряет платёж после успешного резерва. | [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [card-management/Reservation.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Reservation.java), [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [TransactionStatus.java](../../../services/common/src/main/java/com/processing/common/dto/transactionlogger/TransactionStatus.java) |
| APPROVED и результат публикации | Если отправка прошла без исключения, клиент получает 00. | [RouteService.java](../../../services/switch/src/main/java/com/processing/service/RouteService.java), [LoggerClient.java](../../../services/switch/src/main/java/com/processing/service/LoggerClient.java) |
| Ошибка публикации и попытка отката | Switch запрашивает откат только после одобрения. | [RouteService.java](../../../services/switch/src/main/java/com/processing/service/RouteService.java), [AuthorizationClient.java](../../../services/switch/src/main/java/com/processing/service/AuthorizationClient.java), [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java) |
| Откат резерва и ROLLED_BACK | CMS меняет статус резерва и возвращает сумму на карту. | [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [card-management/Reservation.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Reservation.java), [ReservationStatus.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/ReservationStatus.java), [card-management/Card.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Card.java) |
| Результат отката и ответ DECLINED 96 | Код 96 возвращается даже при неудачном откате. | [RouteService.java](../../../services/switch/src/main/java/com/processing/service/RouteService.java), [AuthorizationResponse.java](../../../services/common/src/main/java/com/processing/common/dto/authorization/AuthorizationResponse.java) |
