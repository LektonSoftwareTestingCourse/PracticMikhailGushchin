# Практика 6. Интеграционное тестирование СМП

## 1. Граница уровней

В ЛР4 [AuthServiceImplTest](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java) проверяет решение сервиса при замоканном `upsertLimitUsage` (1 или 0). В ЛР6 [LimitUsageRepositoryIT](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java) проверяет реальный SQL в PostgreSQL, включая ключ конфликта, условия обновления и сохранённые суммы. В отличие от HTTP-проверки ЛР5, здесь также проверяются резерв, расход и запись после обработки RabbitMQ.

**Почему H2 это не поймал бы.** В отдельной копии три сценария [CardRepositoryIT](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java) проверены на H2 2.3.232 (H2Dialect, `ddl-auto=create-drop`, `TRUNCATE TABLE cards`, Flyway отключён). Hibernate создаёт безусловную уникальность PAN, а частичный индекс PostgreSQL из [V5.8](../../services/card-management/src/main/resources/db/migration/V5.8__optimize_indexes_by_ignoring_unused_data.sql) исключает строки `DELETED`. На H2 round-trip и отказ для активного дубля прошли, повторная выдача после мягкого удаления дала `PanCollisionException` (SQLState 23505). Результат 2/3 показывает, что зелёный тест на H2 не гарантирует соответствие схеме PostgreSQL.

## 2. Persistence-checklist

| Проверка | Где и что проверяется |
| --- | --- |
| Round-trip | `readsAllFieldsAfterCommit` сравнивает прочитанный объект Card с исходным, включая UUID, срок, суммы и время создания. |
| Целостность | Второй активный PAN даёт `PanCollisionException`, первая карта остаётся прежней. После `deleted()` репозиторий видит новую карту, SQL находит старую по UUID со статусом DELETED. |
| Чистая БД | Card Management применяет Flyway V5.1–V5.8 на пустом PostgreSQL, Hibernate валидирует схему до запуска тестов. |
| Диалект | [LimitUsageRepository](../../services/authorization/src/main/java/com/processing/authorization/repositories/LimitUsageRepository.java) выполняет `INSERT ... ON CONFLICT (pan, usage_date) DO UPDATE`. Таблицу создаёт Hibernate с `ddl-auto=update`, Flyway в Authorization создаёт только последовательность `rrn_seq`. |
| Транзакции | Первая запись даёт 1. При 75 + 25 остаётся одна строка со значениями 100 и 100. При 75 + 26 результат 0 и обе суммы остаются 75. На следующий день после 100 расход 50 доводит месячную сумму до 150, ещё 1 отклоняется и при обновлении существующего дня, и при попытке вставки на следующий день. Все суммы в копейках. |

## 3. Изоляция

- Статические контейнеры на класс: отдельный PostgreSQL 16 с `@ServiceConnection` для каждого JPA-среза; для [PaymentFlowIT](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/integration/PaymentFlowIT.java) — отдельный [стенд](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/integration/PaymentStack.java) с сетью Docker, случайными портами, PostgreSQL, RabbitMQ и WireMock 3.13.1. Сервисы используют разные таблицы общей БД; готовность проверяется по HTTP. Контейнеры переиспользуются в рамках класса без конфликтов портов.
- В `@BeforeEach` команда `TRUNCATE ... RESTART IDENTITY CASCADE` очищает таблицы сценария, сохраняя BIN из V5.2; также очищаются очереди и журнал WireMock. Для независимых сценариев используются новые PAN, STAN, RRN и UUID.
- В `@DataJpaTest` отключена общая транзакция (`NOT_SUPPORTED`), чтобы читать данные после завершения отдельных транзакций Spring Data. Используются `saveAndFlush`, `save`, `TransactionTemplate` и отдельное чтение. В цепочке HTTP и JDBC разделены. Асинхронный эффект проверяется Awaitility каждые 100 мс до 5 с.

## 4. Цепочка одобренной покупки

```mermaid
flowchart LR
    T[PaymentFlowIT] -->|POST /api/internal/route| S[Switch]
    S -->|POST /api/internal/authorize| A[Authorization]
    A -->|карта и резерв| C[Card Management]
    S -->|transaction.log| R[RabbitMQ · managed]
    R -->|transaction-log| L[Transaction Logger]
    C -->|cards, reservations| D[(PostgreSQL · managed)]
    A -->|limit_usage| D
    L -->|transactions| D
    A -->|GET /api/bin/400000| B[BIN Lookup · unmanaged · WireMock]
    S -->|POST /api/simulator/merchant/fee| M[Merchant Acquirer · unmanaged · WireMock]
```

В задании указан `/api/internal/authorize`, но вход Switch по [ТЗ](../../tz/03-switch.md) и [RouteController](../../services/switch/src/main/java/com/processing/controller/RouteController.java) — `/api/internal/route`. Прямой вызов Authorization пропустил бы RabbitMQ. RRN отсутствует в запросе, поэтому сверяется STAN, а 12-значный RRN берётся из ответа.

Покупка на 300 при балансе 1000 и лимитах 500/2000 проверяется по следующим результатам:

- HTTP 200, APPROVED, код 00;
- остаток 700 и резерв RESERVED по PAN/RRN;
- дневной и месячный расход 300 по PAN и дате UTC;
- запись Logger с теми же RRN, STAN, PAN, суммой и комиссией 5 из [заглушки эквайера](../../services/transaction-logger/src/test/resources/mappings/fee.json).

Вызов [BIN Lookup](../../services/transaction-logger/src/test/resources/mappings/bin.json) подтверждается журналом WireMock: авторизация может продолжиться и при недоступности BIN.

## 5. DLQ и воспроизведение

[Switch](../../services/switch/src/main/java/com/processing/config/RabbitMQConfig.java) объявляет DLX и DLQ с TTL 60 с, [Logger](../../services/transaction-logger/src/main/java/com/processing/transactionlogger/config/RabbitMQConfig.java) — основную очередь. Оборванный JSON публикуется в `smp.transactions` (`transaction.log`); в DLQ проверяются байты, причина `rejected`, пустая основная очередь и одна доставка по трассе брокера. Затем корректный `TransactionRequest` сохраняется в БД Logger; сверяются UUID, RRN, STAN и PAN.

Из корня репозитория с JDK 21, Maven и запущенным Docker выполнить подряд

```shell
mvn -B -ntp -f services/pom.xml -Pintegration-tests clean verify
mvn -B -ntp -f services/pom.xml -Pintegration-tests verify
```

В [workflow integration-tests](../../.github/workflows/integration-tests.yml) настроено выполнение обеих команд на одном runner и сохранение двух наборов Failsafe-отчётов. Локальные XML: `services/{card-management,authorization,transaction-logger}/target/failsafe-reports/`.

### Результаты локальных прогонов

В двух последовательных прогонах на JDK 21 и Maven 3.9.9 сборка завершилась успешно. В каждом прогоне выполнены 3 теста CardRepositoryIT, 4 теста LimitUsageRepositoryIT и 2 теста PaymentFlowIT.

| Команда | Интеграционные тесты | Unit-тесты | Падения / ошибки / пропуски |
| --- | ---: | ---: | --- |
| clean verify | 9 | 77 | 0 / 0 / 0 |
| verify | 9 | 77 | 0 / 0 / 0 |

Локальные результаты относятся к предыдущей редакции тестов. Для текущей версии результаты обоих запусков в CI сохраняются в артефактах `failsafe-first` и `failsafe-second`.
