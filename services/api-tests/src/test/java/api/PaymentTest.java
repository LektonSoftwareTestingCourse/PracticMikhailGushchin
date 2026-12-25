package api;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.util.*;
import java.time.*;

import static api.support.Data.*;
import static api.support.Http.*;
import static io.restassured.RestAssured.given;
import static io.restassured.module.jsv.JsonSchemaValidator.matchesJsonSchemaInClasspath;
import static org.hamcrest.Matchers.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.awaitility.Awaitility.await;

// api-spec §3, tz/04 §2, AuthControllerImpl, DeclineOutcome, architecture (publisher confirms).
class PaymentTest {
    @Test
    @DisplayName("Одобренный платёж уменьшает баланс и появляется в поиске по RRN")
    void approvedIsStored() {
        String pan = card();
        var tx = payment(pan, 300);

        var response = given().spec(gateway()).body(tx)
            .when().post(TX)
            .then()
                .statusCode(200)
                .body(matchesJsonSchemaInClasspath("schemas/authorization-approved.json"))
                .body("$", hasKey("declineReason"))
                .body("stan", equalTo(tx.get("stan")), "responseCode", equalTo("00"),
                        "status", equalTo("APPROVED"), "declineReason", nullValue(),
                        "processingTimeMs", greaterThanOrEqualTo(0), "rrn", matchesPattern("[0-9]{12}"),
                        "authCode", matchesPattern("[A-Z0-9]{6}"));
        String rrn = response.extract().path("rrn");

        balance(pan, 700);
        String own = "transactions.findAll { it.rrn == '" + rrn + "' }";
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(250)).untilAsserted(() ->
                given().spec(gateway()).queryParam("pan", pan)
                    .when().get(SEARCH)
                    .then()
                        .statusCode(200)
                        .body(own, hasSize(1), own + "[0].stan", equalTo(tx.get("stan")),
                                own + "[0].amount", equalTo(300), own + "[0].status", equalTo("APPROVED")));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"BLOCKED,05,CARD_BLOCKED,403", "INACTIVE,05,CARD_INACTIVE,403",
            "EXPIRED,54,CARD_EXPIRED,403", "later,54,CARD_EXPIRED,403",
            "missing,14,CARD_NOT_FOUND,404", "balance,51,INSUFFICIENT_FUNDS,422",
            "daily,61,EXCEEDS_AMOUNT_LIMIT,400", "monthly,61,EXCEEDS_AMOUNT_LIMIT,400"})
    @DisplayName("Gateway и Authorization возвращают одну причину отказа")
    void decline(String cause, String code, String reason, int http) {
        String pan = switch (cause) {
            case "missing" -> "400000" + digits(10);
            case "daily" -> card(1000, 299, 1000);
            case "monthly" -> card(1000, 300, 599);
            case "balance" -> card(299, 300, 300);
            default -> card();
        };
        var tx = payment(pan, 300);
        if (cause.equals("later")) {
            tx.put("transmissionDateTime", LocalDate.now(ZoneOffset.UTC).plusYears(4) + "T12:00:00Z");
        } else if (cause.equals("monthly")) {
            var first = payment(pan, 300);
            var month = YearMonth.now(ZoneOffset.UTC);
            first.put("transmissionDateTime", month + "-01T12:00:00Z");

            given().spec(gateway()).body(first)
                .when().post(TX)
                .then().statusCode(200).body("responseCode", equalTo("00"));
            tx.put("transmissionDateTime", month + "-02T12:00:00Z");
        } else if (Set.of("BLOCKED", "INACTIVE", "EXPIRED").contains(cause)) {
            status(pan, cause);
        }

        given().spec(gateway()).body(tx)
            .when().post(TX)
            .then()
                .statusCode(200)
                .body("$", allOf(hasKey("rrn"), hasKey("authCode")))
                .body("stan", equalTo(tx.get("stan")), "status", equalTo("DECLINED"),
                        "responseCode", equalTo(code), "declineReason", equalTo(reason),
                        "rrn", nullValue(), "authCode", nullValue());
        tx.put("issuerId", "ISS001");

        given().spec(service(AUTH_PORT)).body(tx)
            .when().post(AUTH)
            .then()
                .statusCode(http)
                .body("status", equalTo("DECLINED"), "responseCode", equalTo(code), "declineReason", equalTo(reason));
        if (cause.equals("BLOCKED")) {
            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(250)).untilAsserted(() ->
                    given().spec(gateway()).queryParam("pan", pan)
                        .when().get(SEARCH)
                        .then()
                            .statusCode(200)
                            .body("transactions[0].stan", equalTo(tx.get("stan")),
                                    "transactions[0].status", equalTo("DECLINED"),
                                    "transactions[0].declineReason", equalTo(reason)));
            balance(pan, 1000);
        }
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(ints = {1, 299, 300})
    void inclusiveLimits(int amount) {
        String pan = card(300, 300, 300);
        var tx = payment(pan, amount);

        given().spec(service(SWITCH_PORT)).body(tx)
            .when().post(ROUTE)
            .then()
                .statusCode(200)
                .body("responseCode", equalTo("00"), "status", equalTo("APPROVED"), "stan", equalTo(tx.get("stan")));
        balance(pan, 300 - amount);
    }

    @Test
    void unknownBin() {
        var request = payment("999999" + digits(10), 1);

        given().spec(service(SWITCH_PORT)).body(request)
            .when().post(ROUTE)
            .then()
                .statusCode(200)
                .body("status", equalTo("DECLINED"), "responseCode", equalTo("14"),
                        "declineReason", equalTo("CARD_NOT_FOUND"), "mti", equalTo("0110"));
    }

    @Test
    void reservationConflict() {
        String pan = card();
        var tx = payment(pan, 1);
        tx.put("issuerId", "ISS001");
        String rrn = given().spec(service(AUTH_PORT)).body(tx)
            .when().post(AUTH)
            .then()
                .statusCode(200)
                .body("responseCode", equalTo("00")).extract().path("rrn");
        // AuthServiceImpl.generateRRN increments a sequence within the same block.
        String next = "%012d".formatted(Long.parseLong(rrn) + 1);

        given().spec(gateway()).body(Map.of("rrn", next, "amount", 1))
            .when().post(CARDS + "/" + pan + "/reserve")
            .then().statusCode(200).body("availableBalance", equalTo(998));

        var another = payment(pan, 1);
        another.put("issuerId", "ISS001");

        given().spec(service(AUTH_PORT)).body(another)
            .when().post(AUTH)
            .then()
                .statusCode(503)
                .body("status", equalTo("DECLINED"), "responseCode", equalTo("96"),
                        "declineReason", equalTo("RESERVATION_FAILED"));
        balance(pan, 998);
    }

    @Test
    void rollbackRestoresBalanceAndRejectsRepeat() {
        String pan = card();
        var tx = payment(pan, 300);
        tx.put("issuerId", "ISS001");
        String rrn = given().spec(service(AUTH_PORT)).body(tx)
            .when().post(AUTH)
            .then()
                .statusCode(200)
                .body("responseCode", equalTo("00"), "status", equalTo("APPROVED")).extract().path("rrn");
        balance(pan, 700);
        var undo = reservation(pan, rrn, 300);

        given().spec(service(AUTH_PORT)).body(undo)
            .when().post(UNDO)
            .then()
                .statusCode(200)
                .body("rrn", equalTo(rrn), "responseCode", equalTo("00"), "status", equalTo("APPROVED"));

        given().spec(service(AUTH_PORT)).body(undo)
            .when().post(UNDO)
            .then()
                .statusCode(409)
                .body("responseCode", equalTo("05"), "declineReason", equalTo("ALREADY_ROLLED_BACK"));
        balance(pan, 1000);
    }

    @Test
    void missingReservation() {
        var undo = reservation(card(), digits(12), 1);

        given().spec(service(AUTH_PORT)).body(undo)
            .when().post(UNDO)
            .then()
                .statusCode(404)
                .body("responseCode", equalTo("14"), "declineReason", equalTo("TRANSACTION_NOT_FOUND"));
    }

    @Test
    @DisplayName("Известный риск: повтор STAN сейчас приводит к двум списаниям")
    void repeatedStanCurrentlyChargesTwice() {
        String pan = card();
        var request = payment(pan, 100);
        var rrns = new ArrayList<String>();

        // Lecture 10: unlike Logger, authorization has no deduplication by STAN.
        for (int i = 0; i < 2; i++) {
            String rrn = given().spec(gateway()).body(request)
                .when().post(TX)
                .then()
                    .statusCode(200)
                    .body("responseCode", equalTo("00"), "status", equalTo("APPROVED"))
                    .extract().path("rrn");
            rrns.add(rrn);
        }

        assertThat(rrns.get(0), not(equalTo(rrns.get(1))));
        balance(pan, 800);

        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(250)).untilAsserted(() ->
                given().spec(gateway()).queryParam("pan", pan)
                    .when().get(SEARCH)
                    .then()
                        .statusCode(200)
                        .body("total", equalTo(2),
                                "transactions.stan", everyItem(equalTo(request.get("stan"))),
                                "transactions.rrn", containsInAnyOrder(rrns.toArray(String[]::new))));
    }
}
