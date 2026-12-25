package api.support;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static api.support.Http.*;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

public final class Data {
    private static final AtomicInteger SEQ = new AtomicInteger(new Random().nextInt(800000));

    public static String digits(int length) {
        var result = new StringBuilder(length);
        var random = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = 0; i < length; i++) result.append(random.nextInt(10));
        return result.toString();
    }

    public static Map<String, Object> draft(int balance, int daily, int monthly) {
        return new HashMap<>(Map.of("bin", "400000", "cardholderName", "IVAN PETROV",
                "currencyCode", "643", "initialBalance", balance, "dailyLimit", daily, "monthlyLimit", monthly));
    }

    public static String card() {
        return card(1000, 2000, 3000);
    }

    public static String card(int balance, int daily, int monthly) {
        return given().spec(gateway()).body(draft(balance, daily, monthly))
            .when().post(CARDS)
            .then()
                .statusCode(201)
                .body("status", equalTo("ACTIVE"), "availableBalance", equalTo(balance),
                        "dailyLimit", equalTo(daily), "monthlyLimit", equalTo(monthly),
                        "pan", matchesPattern("400000[0-9]{10}")).extract().path("pan");
    }

    public static void status(String pan, String value) {
        given().spec(gateway()).body(Map.of("status", value))
            .when().patch(CARDS + "/" + pan)
            .then()
                .statusCode(200).body("pan", equalTo(pan), "status", equalTo(value));
    }

    public static Map<String, Object> reservation(String pan, String rrn, int amount) {
        return new HashMap<>(Map.of("pan", pan, "rrn", rrn, "amount", amount));
    }

    public static Map<String, Object> payment(String pan, int amount) {
        var request = new HashMap<String, Object>();
        request.put("pan", pan);
        request.put("amount", amount);
        request.put("mti", "0100");
        request.put("stan", "%06d".formatted(SEQ.incrementAndGet()));
        request.put("processingCode", "000000");
        request.put("currencyCode", "643");
        request.put("transmissionDateTime", Instant.now().truncatedTo(ChronoUnit.MILLIS).toString());
        request.put("terminalId", "TERM0001");
        request.put("terminalType", "POS");
        request.put("merchantId", "MERCH" + digits(10));
        request.put("mcc", "5411");
        request.put("acquirerId", "ACQ001");
        return request;
    }

    public static Map<String, Object> record(String pan) {
        var row = payment(pan, 300);
        row.put("id", UUID.randomUUID().toString());
        row.put("rrn", digits(12));
        row.put("issuerId", "ISS001");
        row.put("status", "APPROVED");
        row.put("authCode", "ABC123");
        row.put("processingTimeMs", 0);
        row.put("createdAt", row.get("transmissionDateTime"));
        return row;
    }

    public static void store(Map<String, Object> row) {
        given().spec(service(LOGGER_PORT)).body(row)
            .when().post(LOG)
            .then()
                .statusCode(201)
                .body("id", equalTo(row.get("id")), "status", equalTo("stored"));
    }
}
