# А3. C4 Level 3 - компоненты Authorization и Card Management

## Чего не хватало

По общей схеме нельзя понять, какой класс принимает решение о платеже и какой отправляет события карт.

## Что сделано

Я проследил вызовы от контроллеров до HTTP-клиентов и репозиториев. Внутри рамок стрелки без подписи обозначают вызовы методов. Для проверки одного правила можно подменить клиентов и репозитории. Для проверки SQL и доставки сообщений нужны PostgreSQL и RabbitMQ соответственно.

## 1. Authorization

```mermaid
flowchart TB
    subgraph AUTH["Authorization"]
        AC["AuthControllerImpl<br/>authorize, rollback"]
        AS["AuthServiceImpl<br/>Проверки, лимиты и резерв"]
        CC["CardManagementClientImpl"]
        BC["BinLookupClient"]
        LR["LimitUsageRepository<br/>upsertLimitUsage, fetchRrnBlock"]
        AC --> AS
        AS --> DO["DeclineOutcome<br/>Причина и код отказа"]
        AS --> CC
        AS --> BC
        AS --> LR
    end
    SW["Switch"] -->|"sync HTTP<br/>POST /api/internal/authorize<br/>POST /api/internal/rollback"| AC
    CC -->|"sync HTTP<br/>GET /api/cards/{pan}<br/>POST reserve и rollback"| CT["Card Management"]
    BC -->|"sync HTTP GET /api/bin/{bin}"| BIN["BIN Lookup"]
    LR -->|"sync JDBC"| DB[("PostgreSQL<br/>Лимиты и номера RRN")]
```

## 2. Card Management

```mermaid
flowchart TB
    subgraph CMS["Card Management"]
        CT["CardController<br/>/api/cards"]
        CS["CardServiceImpl<br/>CRUD, reserve, rollback"]
        CR["CardRepository"]
        RR["ReservationRepository"]
        EN["CardEventNotifierImpl"]
        SCH["OutboxProcessor"]
        OP["OutboxEventProcessorImpl"]
        OR["OutboxRepository"]
        CT --> CS
        CS --> CR
        CS --> BI["BinIssuerServiceImpl"]
        BI --> BR["BinIssuerRepository"]
        CS -->|"резерв"| RR
        CS -->|"откат"| RB["ReservationRollbackRepository"]
        CS --> EN
        EN -->|"сохранить CardOutboxEvent"| OP
        SCH -->|"findPending"| OR
        SCH -->|"processSingleEvent"| OP
        OP -->|"save"| OR
    end
    CLIENT["Authorization и Terminal Simulator"] -->|"sync HTTP"| CT
    GW["Gateway"] -->|"sync HTTP /api/cards"| CT
    DB[("PostgreSQL")]
    BR -->|"sync JDBC"| DB
    CR -->|"sync JDBC"| DB
    RR -->|"sync JDBC"| DB
    RB -->|"sync JDBC"| DB
    OR -->|"sync JDBC"| DB
    OP -.->|"async AMQP<br/>smp.card-events"| MQ{{"RabbitMQ"}}
    MQ -.->|"async AMQP card-notifications"| NS["Notification Service"]
```

## Подтверждение по коду

| Связь | Что происходит | Файлы |
|---|---|---|
| Switch и AuthControllerImpl | Switch передаёт запрос авторизации или отката. | [AuthorizationClient.java](../../../services/switch/src/main/java/com/processing/service/AuthorizationClient.java), [AuthControllerImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/controller/AuthControllerImpl.java) |
| AuthControllerImpl и AuthServiceImpl | Контроллер вызывает сервис и выбирает HTTP-статус ответа. | [AuthControllerImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/controller/AuthControllerImpl.java), [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java) |
| AuthServiceImpl и DeclineOutcome | По причине отказа сервис выбирает код ответа. | [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [DeclineOutcome.java](../../../services/authorization/src/main/java/com/processing/authorization/constants/DeclineOutcome.java) |
| AuthServiceImpl и Card Management | HTTP-клиент читает карту, резервирует или возвращает сумму. | [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [CardManagementClientImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/client/CardManagementClientImpl.java) |
| AuthServiceImpl и BIN Lookup | Клиент ищет эмитента по первым цифрам PAN. | [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [BinLookupClient.java](../../../services/authorization/src/main/java/com/processing/authorization/client/BinLookupClient.java) |
| AuthServiceImpl и LimitUsageRepository | Сервис проверяет лимиты и обновляет сумму расходов. | [AuthServiceImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java), [LimitUsageRepository.java](../../../services/authorization/src/main/java/com/processing/authorization/repositories/LimitUsageRepository.java) |
| LimitUsageRepository и PostgreSQL | Репозиторий обновляет лимиты и получает блок номеров RRN. | [LimitUsageRepository.java](../../../services/authorization/src/main/java/com/processing/authorization/repositories/LimitUsageRepository.java) |
| Gateway, Terminal Simulator, Authorization и CardController | Контроллер принимает запросы на операции с картами. | [gateway/application.yml](../../../services/gateway/src/main/resources/application.yml), [terminal-simulator/GatewayClient.java](../../../services/terminal-simulator/src/main/java/com/processing/terminalsimulator/client/GatewayClient.java), [CardManagementClientImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/client/CardManagementClientImpl.java), [CardController.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/controllers/CardController.java) |
| CardController и CardServiceImpl | Контроллер передаёт операции бизнес-сервису. | [CardController.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/controllers/CardController.java), [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java) |
| CardServiceImpl и BinIssuerServiceImpl, BinIssuerRepository | При создании карты сервис ищет эмитента в локальном справочнике. | [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [BinIssuerServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/BinIssuerServiceImpl.java) |
| CardServiceImpl и репозитории карты, резерва и отката | Отдельно сохраняются карта, резерв и факт отката. | [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [CardRepository.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/CardRepository.java), [ReservationRepository.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/ReservationRepository.java), [ReservationRollbackRepository.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/ReservationRollbackRepository.java) |
| CardServiceImpl, CardEventNotifierImpl и OutboxEventProcessorImpl | Сервис передаёт событие для записи в outbox. | [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [CardEventNotifierImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/events/CardEventNotifierImpl.java), [OutboxEventProcessorImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxEventProcessorImpl.java) |
| OutboxProcessor и OutboxRepository, OutboxEventProcessorImpl | Планировщик выбирает ожидающие события и запускает обработку. | [OutboxProcessor.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxProcessor.java), [OutboxEventProcessorImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxEventProcessorImpl.java) |
| Репозитории Card Management и PostgreSQL | Репозитории работают через JPA и JDBC. | [CardJpaRepository.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/CardJpaRepository.java), [ReservationJpaRepository.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/ReservationJpaRepository.java), [ReservationRollbackJpaRepository.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/ReservationRollbackJpaRepository.java), [BinIssuerJpaRepository.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/BinIssuerJpaRepository.java), [OutboxJpaAdapter.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/OutboxJpaAdapter.java) |
| OutboxEventProcessorImpl и RabbitMQ | Обработчик публикует событие в `smp.card-events`. | [OutboxEventProcessorImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxEventProcessorImpl.java), [card-management/RabbitMQConfig.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/config/RabbitMQConfig.java) |
| RabbitMQ и Notification Service | Потребитель получает событие из очереди уведомлений. | [notification-service/CardEventListener.java](../../../services/notification-service/src/main/java/com/processing/notification/listener/CardEventListener.java) |
