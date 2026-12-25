package com.processing.transactionlogger.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.rabbitmq.client.AMQP.BasicProperties;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class PaymentFlowIT extends PaymentStack {

    private static final int INITIAL_BALANCE = 1000;
    private static final int PURCHASE_AMOUNT = 300;

    private final JdbcTemplate db = database();
    private final String stan = String.valueOf(ThreadLocalRandom.current().nextInt(100000, 1000000));

    @BeforeEach
    void clearPaymentData() throws Exception {
        db.execute("""
                TRUNCATE transactions, limit_usage, reservation_rollbacks, reservations, cards, outbox_event
                RESTART IDENTITY CASCADE
                """);
        try (Connection connection = connect(); Channel channel = connection.createChannel()) {
            channel.queuePurge("transaction-log");
            channel.queuePurge("transaction-log-dlq");
        }
        http(wireMock).delete()
                .uri("/__admin/requests")
                .retrieve().toBodilessEntity();
    }

    @Test
    void approvedPurchaseLeavesMatchingReservationUsageAndLog() {
        JsonNode card = http(cards).post()
                .uri("/api/cards")
                .body(Map.of(
                        "bin", "400000",
                        "cardholderName", "TEST HOLDER",
                        "currencyCode", "643",
                        "initialBalance", INITIAL_BALANCE,
                        "dailyLimit", 500,
                        "monthlyLimit", 2000))
                .retrieve().body(JsonNode.class);

        String pan = card.required("pan").asText();
        assertThat(pan).matches("400000[0-9]{10}");

        Instant sent = Instant.now();
        var purchase = new AuthorizationRequest("0100", stan, pan, "000000", BigDecimal.valueOf(PURCHASE_AMOUNT),
                "643", sent, "TERM0001", "POS", "MERCH0000000001", "5411", "ACQ001", null);

        ResponseEntity<JsonNode> response = http(router).post()
                .uri("/api/internal/route")
                .body(purchase)
                .retrieve().toEntity(JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode result = response.getBody();
        assertThat(result).isNotNull();
        assertThat(result.required("status").asText()).isEqualTo("APPROVED");
        assertThat(result.required("responseCode").asText()).isEqualTo("00");
        assertThat(result.required("stan").asText()).isEqualTo(stan);
        String rrn = result.required("rrn").asText();
        assertThat(rrn).matches("[0-9]{12}");

        assertThat(db.queryForObject("""
                SELECT count(*) FROM reservations WHERE pan = ? AND rrn = ?
                AND reservation_amount = ? AND status = 'RESERVED'
                """, Integer.class, pan, rrn, PURCHASE_AMOUNT)).isOne();

        assertThat(db.queryForObject("SELECT available_balance FROM cards WHERE pan = ?", BigDecimal.class, pan))
                .isEqualByComparingTo(BigDecimal.valueOf(INITIAL_BALANCE - PURCHASE_AMOUNT));

        assertThat(db.queryForObject("""
                SELECT count(*) FROM limit_usage WHERE pan = ? AND usage_date = ?
                AND daily_amount = ? AND monthly_amount = ?
                """, Integer.class, pan, sent.atZone(ZoneOffset.UTC).toLocalDate(),
                PURCHASE_AMOUNT, PURCHASE_AMOUNT)).isOne();

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(db.queryForObject("""
                        SELECT count(*) FROM transactions WHERE rrn = ? AND stan = ? AND pan = ?
                        AND status = 'APPROVED' AND amount = ? AND acquiring_fee = 5
                        """, Integer.class, rrn, stan, pan, PURCHASE_AMOUNT)).isOne());

        JsonNode requests = http(wireMock).post()
                .uri("/__admin/requests/count")
                .body(Map.of("method", "GET", "url", "/api/bin/400000"))
                .retrieve().body(JsonNode.class);
        assertThat(requests.required("count").asInt()).isOne();
    }

    @Test
    void rejectsBrokenJsonOnFirstDeliveryAndStoresNextMessage() throws Exception {
        byte[] malformedJson = ("{\"stan\":\"" + stan + "\"").getBytes(StandardCharsets.UTF_8);
        try (Connection connection = connect(); Channel channel = connection.createChannel()) {
            // x-death counts dead-letter events. The trace also shows any re-deliveries before rejection.
            assertThat(rabbit.execInContainer("rabbitmqctl", "trace_on").getExitCode()).isZero();
            String deliveryTrace = channel.queueDeclare().getQueue();
            channel.queueBind(deliveryTrace, "amq.rabbitmq.trace", "deliver.transaction-log");
            channel.basicPublish("smp.transactions", "transaction.log",
                    new BasicProperties.Builder().contentType("application/json").build(), malformedJson);

            await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
                assertThat(channel.messageCount("transaction-log-dlq")).isOne();
                assertThat(channel.messageCount(deliveryTrace)).isOne();
            });

            var rejectedMessage = channel.basicGet("transaction-log-dlq", true);
            assertThat(rejectedMessage).isNotNull();
            assertThat(rejectedMessage.getBody()).isEqualTo(malformedJson);
            assertThat(rejectedMessage.getProps().getHeaders().get("x-first-death-reason").toString()).isEqualTo("rejected");
            assertThat(channel.messageCount("transaction-log")).isZero();

            var delivery = channel.basicGet(deliveryTrace, true);
            assertThat(delivery).isNotNull();
            assertThat(delivery.getBody()).isEqualTo(malformedJson);
            assertThat(channel.basicGet(deliveryTrace, true)).isNull();

            TransactionRequest next = newValidTransaction();
            var message = new SimpleMessageConverter().toMessage(next, new MessageProperties());
            channel.basicPublish("smp.transactions", "transaction.log",
                    new BasicProperties.Builder()
                            .contentType(message.getMessageProperties().getContentType()).build(), message.getBody());

            await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                    assertThat(db.queryForObject("""
                            SELECT count(*) FROM transactions WHERE id = ? AND rrn = ? AND stan = ? AND pan = ?
                            """, Integer.class, next.id(), next.rrn(), stan, next.pan())).isOne());
        } finally {
            rabbit.execInContainer("rabbitmqctl", "trace_off");
        }
    }

    private TransactionRequest newValidTransaction() {
        var random = ThreadLocalRandom.current();
        String pan = "400000" + random.nextLong(1_000_000_000L, 10_000_000_000L);
        String rrn = String.valueOf(random.nextLong(100_000_000_000L, 1_000_000_000_000L));
        Instant now = Instant.now();
        return new TransactionRequest(UUID.randomUUID(), "0100", stan, rrn, pan, "000000",
                BigDecimal.valueOf(PURCHASE_AMOUNT), "643", "TERM0001", "POS", "MERCH0000000001", "5411",
                "ACQ001", "ISS001", BigDecimal.valueOf(5), TransactionStatus.APPROVED, null, "123456", 12, now, now);
    }
}
