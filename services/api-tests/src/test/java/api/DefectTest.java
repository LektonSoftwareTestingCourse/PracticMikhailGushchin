package api;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.util.*;
import java.time.Duration;

import static api.support.Data.*;
import static api.support.Http.*;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.awaitility.Awaitility.await;

// Separate strict contract checks. Run with -Dgroups=defect -DexcludedGroups=none.
@Tag("defect")
class DefectTest {
    @Test
    void patchStatus() {
        // CardController declares 400 for invalid patch data.
        given().spec(service(CMS_PORT)).body(Map.of("status", "BAD"))
            .when().patch(CARDS + "/" + card())
            .then().spec(error(400, "card-management", "status"));
    }

    // api-spec AuthorizationRequest, tz/02 §2. Use a disposable project for invalid messages.
    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"stan,12345", "stan,1234567", "processingCode,12345", "processingCode,1234567",
            "stan,12345X", "processingCode,11111X", "currencyCode,RUB", "terminalId,123456789",
            "merchantId,1234567890123456", "terminalType,OTHER"})
    void gatewayField(String field, String value) {
        var tx = payment(card(), 1);
        tx.put(field, value);

        given().spec(gateway()).body(tx)
            .when().post(TX)
            .then().spec(error(400, "gateway", field));
    }

    @Test
    void defaultCurrency() {
        // CardCreateRequest in openapi.yaml marks currency as optional.
        var body = draft(1, 2, 3);
        body.remove("currencyCode");

        given().spec(gateway()).body(body)
            .when().post(CARDS)
            .then().statusCode(201).body("currencyCode", equalTo("643"));
    }

    @Test
    // openapi.yaml: CardCreateRequest.cardholderName.maxLength = 255.
    void holderLength() {
        var body = draft(1, 2, 3);
        body.put("cardholderName", "A".repeat(255));

        given().spec(gateway()).body(body)
            .when().post(CARDS)
            .then()
                .statusCode(201)
                .body("cardholderName", equalTo(body.get("cardholderName")));
        body.put("cardholderName", "A".repeat(256));

        var response = given().spec(gateway()).body(body)
            .when().post(CARDS)
            .then();
        response.spec(error(400, "card-management", "cardholderName"));
        response.body("message", containsString("255"));
    }

    @Test
    // openapi.yaml: ReserveRequest.required includes amount.
    void amountRequired() {
        String path = CARDS + "/" + card() + "/reserve";

        given().spec(service(CMS_PORT)).body(Map.of("rrn", digits(12)))
            .when().post(path)
            .then().spec(error(400, "card-management", "amount"));
    }

    @Test
    void cardPageSize() {
        // tz/05 §2 defaults to 50. Ensure that at least 11 cards exist.
        given().spec(gateway()).body(Map.of("count", 11, "bins", List.of("400000")))
            .when().post(CARDS + "/generate")
            .then().statusCode(201).body("generated", equalTo(11));
        var page = given().spec(gateway())
            .when().get(CARDS)
            .then().statusCode(200).extract().jsonPath();
        assertThat(page.getList("cards"), hasSize(Math.min(50, page.getInt("total"))));
    }

    @Test
    void rollbackAmount() {
        // tz/04 reversal must only return what was reserved.
        String pan = card();
        String path = CARDS + "/" + pan;
        String rrn = digits(12);

        given().spec(gateway()).body(Map.of("amount", 100, "rrn", rrn))
            .when().post(path + "/reserve")
            .then().statusCode(200).body("availableBalance", equalTo(900));
        var response = given().spec(gateway()).body(reservation(pan, rrn, 101))
            .when().post(path + "/rollback");

        balance(pan, response.statusCode() == 200 ? 1000 : 900);
        if (response.statusCode() == 200) {
            response.then().body("availableBalance", equalTo(1000));
        } else {
            response.then().spec(error(400, "card-management", "amount"));
        }
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"status,BAD", "startDate,bad", "endDate,bad", "limit,bad"})
    void cardParameter(String field, String value) {
        // CardController: invalid query parameters -> 400
        // Avoid opening the shared Gateway circuit after three consecutive CMS failures.
        given().spec(service(CMS_PORT)).queryParam(field, value)
            .when().get(CARDS)
            .then().spec(error(400, "card-management", field));
    }

    @Test
    @DisplayName("По api-spec ответ на 0100 должен содержать 0110")
    void responseMti() {
        // api-spec §3 AuthorizationResponse
        var tx = payment(card(), 1);
        tx.put("issuerId", "ISS001");

        var response = given().spec(service(AUTH_PORT)).body(tx)
            .when().post(AUTH)
            .then().statusCode(200)
                .body("status", equalTo("APPROVED"), "responseCode", equalTo("00"),
                        "stan", equalTo(tx.get("stan")));

        response.body("mti", equalTo("0110"));
    }

    @Test
    void expiryFormat() {
        // tz/05 §2
        given().spec(gateway()).body(draft(1, 2, 3))
            .when().post(CARDS)
            .then()
                .statusCode(201)
                .body("expiryDate", matchesPattern("(0[1-9]|1[0-2])[0-9]{2}"));
    }

    @Test
    void limitOrder() {
        // Card.withData requires daily <= monthly. Check consistency on creation.
        given().spec(gateway()).body(draft(100, 301, 300))
            .when().post(CARDS)
            .then().spec(error(400, "card-management", "larger"));
    }

    @Test
    void priority() {
        // tz/04 §2, steps 4-6
        var tx = payment(card(50, 100, 1000), 101);

        given().spec(gateway()).body(tx)
            .when().post(TX)
            .then()
                .statusCode(200)
                .body("responseCode", equalTo("61"), "declineReason", equalTo("EXCEEDS_AMOUNT_LIMIT"));
    }

    @Test
    void cmsFailure() {
        // tz/04 §5
        var body = payment(card(), 1);
        body.put("issuerId", "ISS001");

        given().spec(service(OFFLINE_AUTH_PORT)).body(body)
            .when().post(AUTH)
            .then()
                .statusCode(503)
                .body("responseCode", equalTo("05"), "declineReason", equalTo("ISSUER_TIMEOUT"));
    }

    @Test
    void validationMessage() {
        // practice §4: identify field and violated rule.
        var request = payment(card(), 1);
        request.put("issuerId", "ISS001");
        request.remove("stan");

        given().spec(service(AUTH_PORT)).body(request)
            .when().post(AUTH)
            .then()
                .statusCode(400)
                .body("message", allOf(containsString("stan"), containsString("blank")));
    }

    @Test
    void dateMessage() {
        // practice §4, ValidDateRange
        given().spec(gateway()).queryParam("dateFrom", "2026-02-01").queryParam("dateTo", "2026-01-01")
            .when().get(SEARCH)
            .then()
                .statusCode(400)
                .body("message", allOf(containsString("dateFrom"), containsString("dateTo")));
    }

    @Test
    void terminalWithoutTps() {
        // api-spec §4
        card();

        given().spec(gateway()).body(Map.of("count", 1, "scenario", "normal"))
            .when().post("/api/simulator/terminal/run")
            .then().statusCode(200).body("totalSubmitted", equalTo(1));
    }

    @Test
    void merchants() {
        // docs/api/openapi.yaml
        given().spec(gateway())
            .when().get("/api/simulator/merchants")
            .then().statusCode(200).body("id", not(empty()));
    }

    @Test
    void start() {
        // docs/api/openapi.yaml
        given().spec(gateway()).body(Map.of("count", 1, "scenario", "normal", "tps", 1))
            .when().post("/api/simulator/terminal/start")
            .then().statusCode(202).body("runId", notNullValue(), "status", notNullValue());
    }

    @Test
    void simulatorStatus() {
        // docs/api/openapi.yaml
        given().spec(gateway())
            .when().get("/api/simulator/terminal/status")
            .then().statusCode(200).body("status", notNullValue());
    }

    @Test
    void rollbackReleasesLimit() {
        // tz/04, Reversal
        String pan = card(200, 100, 200);
        var tx = payment(pan, 100);
        tx.put("issuerId", "ISS001");
        String rrn = given().spec(service(AUTH_PORT)).body(tx)
            .when().post(AUTH)
            .then()
                .statusCode(200)
                .body("responseCode", equalTo("00")).extract().path("rrn");

        given().spec(service(AUTH_PORT)).body(reservation(pan, rrn, 100))
            .when().post(UNDO)
            .then().statusCode(200).body("responseCode", equalTo("00"));
        balance(pan, 200);

        var next = payment(pan, 100);
        next.put("issuerId", "ISS001");
        var response = given().spec(service(AUTH_PORT)).body(next)
            .when().post(AUTH);

        if (response.statusCode() == 400) {
            response.then().body("status", equalTo("DECLINED"), "responseCode", equalTo("61"),
                    "declineReason", equalTo("EXCEEDS_AMOUNT_LIMIT"), "stan", equalTo(next.get("stan")));
        }
        assertThat("Authorization after rollback", response.statusCode(), equalTo(200));
        response.then().body("responseCode", equalTo("00"), "status", equalTo("APPROVED"));
    }

    @Test
    @DisplayName("Сумма должна быть целым числом копеек")
    void fractionalAmount() {
        String pan = card();
        var request = payment(pan, 1);
        request.put("amount", new java.math.BigDecimal("1.5"));

        // OpenAPI AuthorizationRequest.amount: integer, minimum 1.
        given().spec(gateway()).body(request)
            .when().post(TX)
            .then().spec(error(400, "gateway", "amount"))
                .body("message", anyOf(containsStringIgnoringCase("integer"),
                        containsStringIgnoringCase("whole"), containsStringIgnoringCase("fraction")));

        balance(pan, 1000);
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5))
                .pollInterval(Duration.ofMillis(250)).untilAsserted(() ->
                given().spec(gateway()).queryParam("pan", pan)
                    .when().get(SEARCH)
                    .then().statusCode(200).body("total", equalTo(0), "transactions", hasSize(0)));
    }
}
