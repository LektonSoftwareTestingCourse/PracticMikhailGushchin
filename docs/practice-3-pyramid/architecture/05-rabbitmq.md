# А5. Топология RabbitMQ

## Чего не хватало

В `architecture.md` перечислены очереди и обменники, но по таблице трудно проследить, куда уходит сообщение при ошибке.

## Что сделано

Я показал оба маршрута, их потребителей и очереди ошибок. Сплошные линии показывают маршрутизацию внутри брокера, пунктирные обозначают обмен по AMQP.

## Диаграмма

```mermaid
flowchart LR
    SW["Switch<br/>Publisher confirms без ожидания"]
    CMS["Card Management<br/>Outbox, до 3 попыток отправки"]
    LOG["Transaction Logger<br/>TransactionLogListener"]
    NS["Notification Service<br/>CardEventListener"]

    subgraph MQ["RabbitMQ"]
        TX["smp.transactions<br/>topic"] -->|"transaction.log"| TQ["transaction-log<br/>x-max-delivery=3"]
        TQ -->|"по заданию при повторных ошибках<br/>3 доставки"| TD["smp.transactions.dlx<br/>direct"]
        TD -->|"transaction-log"| TL["transaction-log-dlq<br/>TTL 60 с"]
        CX["smp.card-events<br/>topic"] -->|"card.*"| CQ["card-notifications<br/>x-max-delivery=3"]
        CQ -->|"по заданию при повторных ошибках<br/>3 доставки"| CD["smp.card-events.dlx<br/>direct"]
        CD -->|"card-notifications"| CL["card-notifications-dlq<br/>TTL 60 с"]
    end

    SW -.->|"AMQP transaction.log<br/>По ТЗ confirm за 2 с"| TX
    CMS -.->|"AMQP card.CardServicePatchEvent"| CX
    TQ -.->|"доставка"| LOG
    CQ -.->|"доставка"| NS
```

### Подтверждения и повторы

- **Публикация Switch.** По [ТЗ Switch](../../../tz/03-switch.md) брокер должен подтвердить отправку за 2 секунды. В коде подтверждения включены, но Switch их не ждёт.
- **Повторная доставка потребителю.** В TC-P3-15 потребитель каждый раз возвращает сообщение в очередь (`nack`, `requeue=true`). По заданию после трёх неудачных доставок оно должно попасть через DLX в DLQ. В коде указан `x-max-delivery=3`. Фактическое число доставок проверяется на брокере. При отказе без возврата в очередь сообщение может попасть в DLQ сразу. TTL 60 секунд действует в DLQ.
- **Повторы outbox.** Если отправка из CMS трижды завершается исключением, запись в БД получает статус `FAILED`. Эти попытки происходят на стороне отправителя, ещё до обработки в Notification.

## Подтверждение по коду

| Связь | Что происходит | Файлы |
|---|---|---|
| Switch и smp.transactions | Ключ публикации `transaction.log`. Метод не ждёт confirm за 2 с. | [LoggerClient.java](../../../services/switch/src/main/java/com/processing/service/LoggerClient.java), [switch/application.yml](../../../services/switch/src/main/resources/application.yml) |
| smp.transactions, transaction-log, smp.transactions.dlx и transaction-log-dlq | Основная очередь связана через DLX с очередью ошибок на 60 с. | [switch/RabbitMQConfig.java](../../../services/switch/src/main/java/com/processing/config/RabbitMQConfig.java), [transaction-logger/RabbitMQConfig.java](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/config/RabbitMQConfig.java) |
| transaction-log и Transaction Logger | Потребитель передаёт транзакцию на сохранение. | [TransactionLogListener.java](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/listener/TransactionLogListener.java) |
| Card Management и outbox | После PATCH событие карты сохраняется в outbox. | [CardServiceImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java), [CardServicePatchEvent.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/events/CardServicePatchEvent.java), [CardEventNotifierImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/events/CardEventNotifierImpl.java) |
| Outbox и smp.card-events | Имя события входит в ключ. На третьей ошибке отправки ставится FAILED. | [OutboxProcessor.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxProcessor.java), [OutboxEventProcessorImpl.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxEventProcessorImpl.java), [card-management/application.properties](../../../services/card-management/src/main/resources/application.properties) |
| smp.card-events, card-notifications, smp.card-events.dlx и card-notifications-dlq | Ключи `card.*` попадают в основную очередь. TTL в DLQ равен 60 с. | [card-management/RabbitMQConfig.java](../../../services/card-management/src/main/java/com/processing/cardmanagement/config/RabbitMQConfig.java), [notification-service/RabbitMQConfig.java](../../../services/notification-service/src/main/java/com/processing/notification/config/RabbitMQConfig.java) |
| card-notifications и Notification Service | Потребитель сохраняет тип события и его содержимое. | [notification-service/CardEventListener.java](../../../services/notification-service/src/main/java/com/processing/notification/listener/CardEventListener.java) |
