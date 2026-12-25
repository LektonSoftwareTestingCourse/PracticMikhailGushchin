# А4. Последовательность авторизации, отказа и отката

## Чего не хватало

В `architecture.md` нет отдельных последовательностей для заблокированной карты и для отката после одобрения.

## Что сделано

Я разделил путь платежа на три сценария и сопоставил требуемый откат с реализованным. На схемах CMS обозначает Card Management. Между сервисами сплошные стрелки с закрытым наконечником обозначают HTTP-запросы, пунктирные показывают ответы. Открытый наконечник обозначает AMQP. Ветви `par` могут завершиться в любом порядке. Доставка событий карт из outbox показана в А5.

## 1. Happy path. Платёж одобрен

Authorization сначала читает карту, затем обращается в BIN Lookup. Switch после авторизации запрашивает комиссию. Если эквайрер не нашёл запись и ответил 404, Switch продолжает обработку без комиссии.

```mermaid
---
config:
  sequence:
    width: 108
    actorMargin: 24
    mirrorActors: false
---
sequenceDiagram
    actor T as Терминал
    participant G as Gateway
    participant S as Switch
    participant A as Authorization
    participant C as CMS
    participant B as BIN Lookup
    participant M as Эквайрер
    participant Q as RabbitMQ
    participant L as Logger
    T->>G: POST<br/>/api/transactions
    G->>G: Валидация
    G->>S: POST<br/>/api/internal/route
    S->>S: Выбор по BIN
    S->>A: POST<br/>/api/internal/authorize
    A->>C: GET<br/>/api/cards/{pan}
    C-->>A: ACTIVE, срок, баланс и лимиты
    A->>B: GET<br/>/api/bin/{bin}
    B-->>A: Данные эмитента
    A->>A: Проверки, лимиты,<br/>новый RRN
    A->>C: POST<br/>/api/cards/{pan}/reserve
    Note over C: Резерв и запись<br/>в outbox
    C-->>A: HTTP 200<br/>Новый баланс
    A-->>S: APPROVED, 00, RRN
    S->>M: POST<br/>/api/simulator/merchant/fee
    M-->>S: Комиссия<br/>или HTTP 404
    S-)Q: AMQP transaction.log
    par Ответ клиенту
        S-->>G: APPROVED, 00, RRN
        G-->>T: APPROVED, 00, RRN
    and Доставка в журнал
        Q-)L: transaction-log
        L->>L: Запись в БД
    end
```

## 2. Declined. Карта заблокирована

По статусу BLOCKED сервис Authorization отказывает до проверки лимитов и резерва. Switch читает тело ответа даже при HTTP 403. Внешний клиент получает HTTP 200 и бизнес-код отказа 05.

```mermaid
---
config:
  sequence:
    width: 108
    actorMargin: 24
    mirrorActors: false
---
sequenceDiagram
    actor T as Терминал
    participant G as Gateway
    participant S as Switch
    participant A as Authorization
    participant C as CMS
    participant B as BIN Lookup
    participant M as Эквайрер
    participant Q as RabbitMQ
    participant L as Logger
    T->>G: POST<br/>/api/transactions
    G->>G: Валидация
    G->>S: POST<br/>/api/internal/route
    S->>S: Выбор по BIN
    S->>A: POST<br/>/api/internal/authorize
    A->>C: GET<br/>/api/cards/{pan}
    C-->>A: BLOCKED
    A->>B: GET<br/>/api/bin/{bin}
    B-->>A: Данные эмитента
    Note over A,C: BLOCKED<br/>Без изменения лимитов и баланса
    A-->>S: HTTP 403, DECLINED<br/>05, CARD_BLOCKED
    S->>M: POST<br/>/api/simulator/merchant/fee
    M-->>S: Комиссия<br/>или HTTP 404
    S-)Q: AMQP transaction.log с отказом
    par Ответ клиенту
        S-->>G: HTTP 200<br/>DECLINED, 05
        G-->>T: HTTP 200, DECLINED<br/>05, CARD_BLOCKED
    and Доставка отказа в журнал
        Q-)L: transaction-log
        L->>L: Запись в БД
    end
```

## 3. Reversal. Откат после одобрения

В третьем сценарии показан успешный возврат денег. В блоке `alt` верхняя ветка описывает требование из [ТЗ Switch, §3 и §4](../../../tz/03-switch.md), нижняя показывает текущий код. Это два варианта поведения системы.

```mermaid
---
config:
  sequence:
    width: 108
    actorMargin: 24
    mirrorActors: false
---
sequenceDiagram
    actor T as Терминал
    participant G as Gateway
    participant S as Switch
    participant A as Authorization
    participant C as CMS
    participant B as BIN Lookup
    participant M as Эквайрер
    participant Q as RabbitMQ
    T->>G: POST<br/>/api/transactions
    G->>G: Валидация
    G->>S: POST<br/>/api/internal/route
    S->>S: Выбор по BIN
    S->>A: POST<br/>/api/internal/authorize
    A->>C: GET<br/>/api/cards/{pan}
    C-->>A: ACTIVE, срок, баланс и лимиты
    A->>B: GET<br/>/api/bin/{bin}
    B-->>A: Данные эмитента
    A->>A: Проверки, лимиты,<br/>новый RRN
    A->>C: POST<br/>/api/cards/{pan}/reserve
    Note over C: Резерв и запись<br/>в outbox
    C-->>A: HTTP 200<br/>Новый баланс
    A-->>S: APPROVED, 00, RRN
    S->>M: POST<br/>/api/simulator/merchant/fee
    M-->>S: Комиссия<br/>или HTTP 404
    alt По ТЗ Switch
        S-)Q: Публикация transaction.log
        Note over S,Q: Нет publisher confirm за 2 секунды
        S->>A: Reversal, MTI 0400<br/>Исходный RRN
    else В текущем коде
        S-xQ: Ошибка отправки, AmqpException
        Note over S,A: LoggerClient вернул false после APPROVED
        S->>A: POST<br/>/api/internal/rollback<br/>RRN, PAN, сумма
    end
    A->>C: POST<br/>/api/cards/{pan}/rollback
    Note over C: ROLLED_BACK<br/>Откат в outbox
    C-->>A: HTTP 200<br/>Баланс восстановлен
    A-->>S: Откат подтверждён
    S-->>G: DECLINED, 96
    G-->>T: DECLINED, 96
```

`LoggerClient.log()` возвращает `true` сразу после успешного выхода из `convertAndSend`. Поэтому одна только задержка подтверждения сейчас не запускает откат. В `AuthorizationClient.rollback()` используется `RollbackRequest` без MTI. Даже при неудаче отката Switch вернёт код 96. Результат возврата нужно проверять по резерву и балансу.

В [дополнительном задании Authorization](../../../tz/04-authorization.md) reversal также отменяет расход по лимитам. В коде `AuthServiceImpl.rollback()` вызывает CMS, но не корректирует `limit_usage`. После успешного возврата денег сумма по-прежнему учитывается в дневном и месячном расходе. Поэтому следующий платёж может получить отказ по лимиту.

## Подтверждение по коду

| Связь | Что происходит | Файлы |
|---|---|---|
| Терминал и Gateway | Терминал отправляет платёж на `POST<br/>/api/transactions`. | [terminal-simulator/GatewayClient.java](../../../services/terminal-simulator/src/main/java/com/processing/terminalsimulator/client/GatewayClient.java) |
| Gateway и Switch | Шлюз проверяет запрос и меняет путь на `/api/internal/route`. | [TransactionValidationFilter.java](../../../services/gateway/src/main/java/com/processing/gateway/validation/TransactionValidationFilter.java), [gateway/application.yml](../../../services/gateway/src/main/resources/application.yml), [RouteController.java](../../../services/switch/src/main/java/com/processing/controller/RouteController.java) |
| Switch и Authorization | Switch выбирает эмитента и передаёт запрос на авторизацию. | [RoutingService.java](../../../services/switch/src/main/java/com/processing/service/RoutingService.java), [RouteService.java](../../../services/switch/src/main/java/com/processing/service/RouteService.java), [AuthorizationClient.java](../../../services/switch/src/main/java/com/processing/service/AuthorizationClient.java), [AuthControllerImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/controller/AuthControllerImpl.java) |
| Switch и эквайрер | После ответа Authorization Switch запрашивает комиссию даже при BLOCKED. Эквайрер ищет сохранённую сумму. | [RouteService.java](../../../services/switch/src/main/java/com/processing/service/RouteService.java), [AcquirerProvider.java](../../../services/merchant-acquirer/src/main/java/com/processing/merchantacquirer/service/AcquirerProvider.java), [GlobalExceptionHandler.java](../../../services/merchant-acquirer/src/main/java/com/processing/merchantacquirer/exception/GlobalExceptionHandler.java), [MerchantAcquirerClient.java](../../../services/switch/src/main/java/com/processing/service/MerchantAcquirerClient.java) |
| Authorization и Card Management | Сервис читает карту и при одобрении запрашивает резерв. | [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [CardManagementClientImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/client/CardManagementClientImpl.java), [CardController.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/controllers/CardController.java) |
| Authorization и BIN Lookup | После чтения карты клиент запрашивает эмитента по BIN. | [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [BinLookupClient.java](../../../services/authorization/src/main/java/com/processing/authorization/client/BinLookupClient.java) |
| Карта BLOCKED и ответ DECLINED | Authorization возвращает код 05 до резервирования. | [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [DeclineOutcome.java](../../../services/authorization/src/main/java/com/processing/authorization/constants/DeclineOutcome.java), [AuthorizationResponse.java](../../../services/common/src/main/java/com/processing/common/dto/authorization/AuthorizationResponse.java) |
| Резерв и запись outbox | Создание резерва сопровождается записью события карты. | [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [CardEventNotifierImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/events/CardEventNotifierImpl.java) |
| Switch и RabbitMQ | Switch пытается отправить результат до ответа терминалу. | [RouteService.java](../../../services/switch/src/main/java/com/processing/service/RouteService.java), [LoggerClient.java](../../../services/switch/src/main/java/com/processing/service/LoggerClient.java), [switch/application.yml](../../../services/switch/src/main/resources/application.yml) |
| RabbitMQ и Logger | Logger получает одобрения и отказы через одну очередь. | [TransactionLogListener.java](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/listener/TransactionLogListener.java), [transaction-logger/TransactionService.java](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/service/TransactionService.java) |
| Outbox и RabbitMQ | Обработчик отправляет события резерва и отката. | [OutboxEventProcessorImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxEventProcessorImpl.java) |
| RabbitMQ и Notification Service | Получатель сохраняет уведомление по событию карты. | [notification-service/CardEventListener.java](../../../services/notification-service/src/main/java/com/processing/notification/listener/CardEventListener.java) |
| Ошибка публикации и откат | После APPROVED исключение при отправке запускает HTTP-откат без MTI. | [LoggerClient.java](../../../services/switch/src/main/java/com/processing/service/LoggerClient.java), [RouteService.java](../../../services/switch/src/main/java/com/processing/service/RouteService.java), [AuthorizationClient.java](../../../services/switch/src/main/java/com/processing/service/AuthorizationClient.java), [RollbackRequest.java](../../../services/common/src/main/java/com/processing/common/dto/authorization/RollbackRequest.java), [AuthorizationRequest.java](../../../services/common/src/main/java/com/processing/common/dto/authorization/AuthorizationRequest.java) |
| Откат и возврат суммы | CMS находит резерв по RRN и PAN и восстанавливает баланс. | [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [card-management/Reservation.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Reservation.java), [card-management/Card.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Card.java) |
