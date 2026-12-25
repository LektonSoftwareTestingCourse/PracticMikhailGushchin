package api;

import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.util.*;
import java.time.*;

import static api.support.Data.*;
import static api.support.Http.*;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.awaitility.Awaitility.await;

// tz/06-07, TerminalRunRequest, SimulatorRequest and SimulationController.
class SimulatorTest {
    private static final String TERMINAL = "/api/simulator/terminal/";
    private static final String MERCHANT = "/api/simulator/merchant/";
    private static final String SOURCE = "Merchant acquirer simulator";

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"normal", "mixed", "high_value", "night_time", "declines_test"})
    @DisplayName("Терминал возвращает итог для одной операции")
    void terminal(String scenario) {
        card(50000000, 50000000, 50000000);
        status(card(), "BLOCKED");
        var request = Map.of("count", 1, "scenario", scenario, "tps", 1);

        var response = given().spec(gateway()).body(request)
            .when().post(TERMINAL + "run")
            .then();

        assertSingleTransaction(response);
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"grocery", "electronics", "restaurant", "travel"})
    @DisplayName("Мерчант возвращает итог для одной операции")
    void merchant(String scenario) {
        card(50000000, 50000000, 50000000);
        var request = Map.of("count", 1, "scenario", scenario);

        var response = given().spec(gateway()).body(request)
            .when().post(MERCHANT + "run")
            .then();

        assertSingleTransaction(response);
    }

    private ValidatableResponse assertSingleTransaction(ValidatableResponse response) {
        response.statusCode(200)
                .body("totalSubmitted", equalTo(1))
                .body("transactions", hasSize(1))
                .body("transactions[0].status", oneOf("APPROVED", "DECLINED"))
                .body("elapsedMs", greaterThanOrEqualTo(0))
                .body("transactions[0].stan", matchesPattern("[0-9]{6}"));

        var result = response.extract().jsonPath();
        int expectedApproved = "APPROVED".equals(result.getString("transactions[0].status")) ? 1 : 0;
        assertThat(result.getInt("approved"), equalTo(expectedApproved));
        assertThat(result.getInt("declined"), equalTo(1 - expectedApproved));
        return response;
    }

    @Test
    void feeMatchesStoredTransaction() {
        card();
        var simulation = Map.of("count", 1, "scenario", "electronics", "mccCodes", List.of("5411"));
        var existingIds = new HashSet<>(given().spec(gateway())
                .queryParam("mcc", "5411").queryParam("limit", 500)
            .when().get(SEARCH)
            .then().statusCode(200)
                .extract().jsonPath().<String>getList("transactions.id"));
        Instant started = Instant.now();

        var response = given().spec(gateway()).body(simulation)
            .when().post(MERCHANT + "run")
            .then();

        var result = assertSingleTransaction(response).extract().jsonPath();

        String stan = result.getString("transactions[0].stan");
        String rrn = result.getString("transactions[0].rrn");
        String own = "transactions.findAll { it.stan == '" + stan + "' && it.acquiringFee != null"
                + (rrn == null ? "" : " && it.rrn == '" + rrn + "'") + " }";

        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
            var rows = given().spec(gateway()).queryParam("mcc", "5411")
                .queryParam("dateFrom", LocalDate.now(ZoneOffset.UTC).minusDays(1).toString())
                .when().get(SEARCH)
                .then()
                    .statusCode(200)
                    .extract().jsonPath().<Map<String, Object>>getList(own)
                    .stream()
                    .filter(row -> !existingIds.contains(row.get("id").toString()))
                    .filter(row -> !Instant.parse(row.get("createdAt").toString()).isBefore(started))
                    .toList();
            assertThat(rows, hasSize(1));
            var row = rows.getFirst();
            var request = new HashMap<>(row);
            request.keySet().retainAll(Set.of("pan", "amount", "terminalId", "stan", "transmissionDateTime"));

            given().spec(gateway()).body(request)
                .when().post(MERCHANT + "fee")
                .then()
                    .statusCode(200)
                    .body("acquirerFee", equalTo(row.get("acquiringFee")));
        });
    }

    @Test
    void noFee() {
        var request = payment(card(), 1);

        given().spec(gateway()).body(request)
            .when().post(MERCHANT + "fee")
            .then().spec(error(404, SOURCE, "not found"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"pan", "stan", "transmissionDateTime", "terminalId"})
    void requiredFeeField(String field) {
        var request = payment(card(), 1);
        request.remove(field);

        given().spec(gateway()).body(request)
            .when().post(MERCHANT + "fee")
            .then().spec(error(400, SOURCE, field));
    }

    @Test
    void continuous() {
        card();
        var body = Map.of("transactionType", "NORMAL", "tps", 1);

        try {
            given().spec(gateway()).body(body)
                .when().post(TERMINAL + "start-continuous")
                .then().statusCode(200).body(emptyString());

            given().spec(gateway()).body(body)
                .when().post(TERMINAL + "start-continuous")
                .then().spec(error(422,
                    "terminal-simulator", "already running"));
        } finally {
            given().spec(gateway())
                .when().post(TERMINAL + "stop")
                .then().statusCode(200).body(emptyString());
        }
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"count,0", "tps,0", "scenario,unknown"})
    void invalidRun(String field, String value) {
        for (String base : List.of(TERMINAL, MERCHANT)) {
            var request = new HashMap<String, Object>();
            request.put("scenario", base.equals(TERMINAL) ? "normal" : "grocery");
            request.put("count", 1);
            request.put("tps", 1);
            request.put(field, field.equals("scenario") ? value : Integer.valueOf(value));

            given().spec(gateway()).body(request)
                .when().post(base + "run")
                .then().spec(error(400,
                    base.equals(TERMINAL) ? "terminal-simulator" : SOURCE, field.equals("scenario") ? value : field));
        }
    }

    @Test
    void noMerchants() {
        card();
        var request = Map.of("count", 1, "scenario", "grocery", "mccCodes", List.of("0000"));

        given().spec(gateway()).body(request)
            .when().post(MERCHANT + "run")
            .then().spec(error(404, SOURCE, "0000"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"tps,0", "transactionType,INVALID"})
    void badContinuous(String field, String value) {
        var request = new HashMap<String, Object>(Map.of("tps", 1, "transactionType", "NORMAL"));
        request.put(field, field.equals("tps") ? 0 : value);

        given().spec(gateway()).body(request)
            .when().post(TERMINAL + "start-continuous")
            .then().spec(error(400, "terminal-simulator", field));
    }
}
