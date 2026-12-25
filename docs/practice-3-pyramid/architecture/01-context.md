# А1. C4 Level 1 - контекст СМП

## Чего не хватало

В `architecture.md` показаны сервисы, но нет отдельной схемы границ СМП и внешних участников.

## Что сделано

СМП показана одним блоком. Терминал, мерчант и BIN Lookup на стенде запущены как отдельные сервисы. Здесь они показаны в своих внешних ролях. Сплошные стрелки обозначают HTTP-запросы, пунктир показывает обновления по WebSocket.

## Диаграмма

```mermaid
flowchart LR
    TERM["POS-терминал<br/>Terminal Simulator"]
    MERCH["Мерчант и эквайрер<br/>Merchant Acquirer"]
    USER["Пользователь дашборда"]
    SMP["СМП<br/>Симулятор процессингового центра"]
    BIN["BIN Lookup<br/>Внешний справочник эмитентов"]

    TERM -->|"HTTP POST /api/transactions<br/>Авторизация"| SMP
    TERM -->|"HTTP GET /api/cards<br/>Тестовые карты"| SMP
    MERCH -->|"HTTP POST /api/transactions<br/>HTTP GET /api/cards"| SMP
    USER -->|"HTTP GET /api/dashboard/stats<br/>Статистика"| SMP
    SMP -.->|"WebSocket /ws/transactions<br/>Новые транзакции"| USER
    SMP -->|"HTTP POST /api/simulator/merchant/fee<br/>Получение комиссии"| MERCH
    SMP -->|"HTTP GET /api/bin/{bin}<br/>Поиск эмитента"| BIN
```

## Подтверждение по коду

| Связь | Что происходит | Файлы |
|---|---|---|
| Терминал и СМП | Терминал получает тестовые карты и отправляет платёж. | [terminal-simulator/GatewayClient.java](../../../services/terminal-simulator/src/main/java/com/processing/terminalsimulator/client/GatewayClient.java) |
| Мерчант и СМП | Мерчант загружает карты и отправляет авторизацию через Gateway. | [merchant-acquirer/GatewayClient.java](../../../services/merchant-acquirer/src/main/java/com/processing/merchantacquirer/client/GatewayClient.java) |
| СМП и эквайрер | Switch запрашивает ранее рассчитанную комиссию. | [AcquirerProvider.java](../../../services/merchant-acquirer/src/main/java/com/processing/merchantacquirer/service/AcquirerProvider.java), [MerchantAcquirerClient.java](../../../services/switch/src/main/java/com/processing/service/MerchantAcquirerClient.java) |
| Браузер и дашборд | Браузер запрашивает статистику и открывает WebSocket. | [useStats.ts](../../../services/dashboard/src/hooks/useStats.ts), [useWebSocket.ts](../../../services/dashboard/src/hooks/useWebSocket.ts) |
| Дашборд и Logger | Logger передаёт новые транзакции через прокси дашборда. | [nginx.conf](../../../services/dashboard/nginx.conf), [transaction-logger/TransactionService.java](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/service/TransactionService.java) |
| СМП и BIN Lookup | Authorization запрашивает эмитента по BIN. | [BinLookupClient.java](../../../services/authorization/src/main/java/com/processing/authorization/client/BinLookupClient.java) |
