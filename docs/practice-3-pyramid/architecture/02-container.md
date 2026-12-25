# А2. C4 Level 2 - контейнеры СМП

## Чего не хватало

В `architecture-diagram.puml` по виду стрелки трудно отличить HTTP-вызов от публикации в очередь. Не видны outbox и работа Switch с подтверждением публикации.

## Что сделано

Я сверил сервисы и порты с [docker-compose.yaml](../../../docker-compose.yaml) и [.env.example](../../../.env.example). В задании указано 11 сервисов. В базовом запуске их 10, плюс PostgreSQL и RabbitMQ. Одиннадцатым на схеме я отдельно показал Autoscaler из профиля `observability`. Он управляет числом терминалов и в обработке платежа не участвует.

На схеме указаны порты хоста и основные рабочие связи без служебных проверок доступности. Сплошные стрелки с пометкой sync обозначают HTTP и JDBC, пунктирные с пометкой async показывают AMQP. Для WebSocket показано, кто открывает соединение.

## Диаграмма

```mermaid
flowchart TB
    TERM["Terminal Simulator<br/>POS-терминал<br/>Порт: 8085"]
    MERCH["Merchant + Acquirer<br/>Simulator<br/>Порт: 8084"]
    GW["Gateway Service<br/>REST API шлюз<br/>Порт: 8080"]
    SW["Switch / Router<br/>Маршрутизация транзакций<br/>Порт: 8082"]
    AUTH["Authorization Service<br/>Проверка и авторизация<br/>Порт: 8083"]
    CMS["Card Management<br/>Управление картами<br/>Порт: 8081<br/>Outbox"]
    LOG["Transaction Logger<br/>Логирование + WebSocket<br/>Порт: 8088"]
    BIN["Bin Lookup Service<br/>Внешний API BIN-ов<br/>Порт: 8096"]
    NS["Notification Service<br/>Уведомления о картах<br/>Порт: 8097"]
    WEB["Web Dashboard<br/>React SPA<br/>Порт: 3000"]
    DB["PostgreSQL<br/>Порт: 5432"]
    RMQ["RabbitMQ<br/>Message Broker<br/>Порты: 5672/15672"]

    subgraph OBS["Дополнительно, профиль observability"]
        AUTO["Autoscaler"]
    end
    AUTO -->|"Управление через Docker Compose"| TERM

    TERM -->|"sync HTTP POST /api/transactions"| GW
    TERM -->|"sync HTTP GET /api/cards"| CMS
    MERCH -->|"sync HTTP POST /api/transactions<br/>GET /api/cards"| GW
    GW -->|"sync HTTP /api/internal/route"| SW
    GW -->|"sync HTTP /api/cards/**"| CMS
    GW -->|"sync HTTP журнал и статистика"| LOG
    GW -->|"sync HTTP управление терминалом"| TERM
    GW -->|"sync HTTP управление мерчантом"| MERCH
    SW -->|"sync HTTP authorize, rollback"| AUTH
    SW -->|"sync HTTP POST /api/simulator/merchant/fee"| MERCH
    AUTH -->|"sync HTTP GET /api/bin/{bin}"| BIN
    AUTH -->|"sync HTTP карта, reserve, rollback"| CMS

    SW -.->|"async AMQP exchange smp.transactions<br/>transaction.log, Switch не ждёт confirm"| RMQ
    RMQ -.->|"async AMQP queue transaction-log"| LOG
    CMS -.->|"async AMQP из outbox<br/>exchange smp.card-events"| RMQ
    RMQ -.->|"async AMQP queue card-notifications"| NS

    CMS -->|"sync JDBC"| DB
    NS -->|"sync JDBC"| DB
    LOG -->|"sync JDBC"| DB
    AUTH -->|"sync JDBC"| DB
    MERCH -->|"sync JDBC"| DB
    WEB -->|"sync HTTP /api/**"| GW
    WEB -->|"WebSocket /ws/transactions"| LOG
```

## Подтверждение по коду

| Связь | Что происходит | Файлы |
|---|---|---|
| Autoscaler и Terminal Simulator | Скрипт читает метрики Gateway из Prometheus и меняет число экземпляров `terminal-simulator` через `docker compose --scale`. | [docker-compose.yaml](../../../docker-compose.yaml), [autoscaler.sh](../../../scripts/autoscaler.sh) |
| Terminal Simulator и Gateway, Card Management | Платежи идут через шлюз, карты загружаются напрямую. | [terminal-simulator/GatewayClient.java](../../../services/terminal-simulator/src/main/java/com/processing/terminalsimulator/client/GatewayClient.java) |
| Merchant Acquirer и Gateway | Оба запроса, за картами и на оплату, идут через шлюз. | [merchant-acquirer/GatewayClient.java](../../../services/merchant-acquirer/src/main/java/com/processing/merchantacquirer/client/GatewayClient.java) |
| Gateway и Switch, Card Management, Logger, симуляторы | Шлюз выбирает сервис по пути HTTP-запроса. | [gateway/application.yml](../../../services/gateway/src/main/resources/application.yml) |
| Dashboard и Gateway, Logger | Прокси отправляет запросы API в Gateway, WebSocket открывает к Logger. | [nginx.conf](../../../services/dashboard/nginx.conf), [useWebSocket.ts](../../../services/dashboard/src/hooks/useWebSocket.ts) |
| Switch и Authorization | Switch отправляет запрос авторизации или отката. | [AuthorizationClient.java](../../../services/switch/src/main/java/com/processing/service/AuthorizationClient.java) |
| Switch и Merchant Acquirer | После ответа Authorization Switch запрашивает комиссию. Если её нет, обработка продолжается. | [AcquirerProvider.java](../../../services/merchant-acquirer/src/main/java/com/processing/merchantacquirer/service/AcquirerProvider.java), [MerchantAcquirerClient.java](../../../services/switch/src/main/java/com/processing/service/MerchantAcquirerClient.java) |
| Authorization и Card Management, BIN Lookup | Сервис читает карту, запрашивает эмитента и управляет резервом. | [CardManagementClientImpl.java](../../../services/authorization/src/main/java/com/processing/authorization/client/CardManagementClientImpl.java), [BinLookupClient.java](../../../services/authorization/src/main/java/com/processing/authorization/client/BinLookupClient.java) |
| Switch и RabbitMQ | Switch публикует результат без ожидания confirm. | [LoggerClient.java](../../../services/switch/src/main/java/com/processing/service/LoggerClient.java), [switch/application.yml](../../../services/switch/src/main/resources/application.yml), [switch/RabbitMQConfig.java](../../../services/switch/src/main/java/com/processing/config/RabbitMQConfig.java) |
| RabbitMQ и Logger | Logger читает очередь `transaction-log`. | [transaction-logger/RabbitMQConfig.java](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/config/RabbitMQConfig.java), [TransactionLogListener.java](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/listener/TransactionLogListener.java) |
| Card Management и RabbitMQ | Обработчик отправляет сохранённые события карт. | [OutboxProcessor.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxProcessor.java), [OutboxEventProcessorImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxEventProcessorImpl.java), [card-management/RabbitMQConfig.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/config/RabbitMQConfig.java) |
| RabbitMQ и Notification Service | Получатель читает очередь `card-notifications`. | [notification-service/RabbitMQConfig.java](../../../services/notification-service/src/main/java/com/processing/notification/config/RabbitMQConfig.java), [notification-service/CardEventListener.java](../../../services/notification-service/src/main/java/com/processing/notification/listener/CardEventListener.java) |
| Card Management и PostgreSQL | Сервис сохраняет карты, резервы, откаты и события. | [CardJpaRepository.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/CardJpaRepository.java), [OutboxJpaAdapter.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/OutboxJpaAdapter.java) |
| Authorization и PostgreSQL | Репозиторий обновляет расход лимитов и получает номера RRN. | [LimitUsageRepository.java](../../../services/authorization/src/main/java/com/processing/authorization/repositories/LimitUsageRepository.java) |
| Merchant Acquirer и PostgreSQL | Сервис читает данные о комиссиях. | [AcquirerFeeRepository.java](../../../services/merchant-acquirer/src/main/java/com/processing/merchantacquirer/repository/AcquirerFeeRepository.java) |
| Logger и PostgreSQL | Logger сохраняет транзакции для поиска. | [TransactionRepository.java](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/repository/TransactionRepository.java) |
| Notification Service и PostgreSQL | Обработчик сохраняет уведомления о картах. | [CardNotificationRepository.java](../../../services/notification-service/src/main/java/com/processing/notification/repository/CardNotificationRepository.java) |
