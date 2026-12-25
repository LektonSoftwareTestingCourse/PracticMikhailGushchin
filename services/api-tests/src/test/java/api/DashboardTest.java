package api;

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

// tz/08 §§4-5, DashboardController and ChartsFilter.
class DashboardTest {
    private static final String DASH = "/api/dashboard/";

    @Test
    @DisplayName("Сохранённая операция учитывается в статистике и последних платежах")
    void statsAndRecent() {
        var row = record(digits(16));
        int before = given().spec(gateway())
            .when().get(DASH + "stats")
            .then()
                .statusCode(200)
                .body("totalTransactions", greaterThanOrEqualTo(0)).extract().path("totalTransactions");
        store(row);

        var stats = given().spec(gateway())
            .when().get(DASH + "stats")
            .then()
                .statusCode(200)
                .body("totalTransactions", greaterThanOrEqualTo(before + 1), "approvedCount", greaterThanOrEqualTo(1),
                        "approvalRate", notNullValue(), "averageAmount", notNullValue(), "totalAmount", notNullValue(),
                        "transactionsPerMinute", greaterThanOrEqualTo(1), "avgProcessingTimeMs", notNullValue())
                .extract().jsonPath();
        assertThat(stats.getInt("approvedCount") + stats.getInt("declinedCount"), equalTo(stats.getInt("totalTransactions")));

        given().spec(gateway()).queryParam("limit", 500)
            .when().get(DASH + "recent")
            .then()
                .statusCode(200)
                .body("id", hasItem(row.get("id")), "size()", lessThanOrEqualTo(500));

        given().spec(gateway()).queryParam("limit", 1)
            .when().get(DASH + "recent")
            .then()
                .statusCode(200)
                .body("$", hasSize(1), "[0].createdAt", notNullValue());
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"day", "hour"})
    void charts(String unit) {
        Instant now = Instant.now();
        store(record(digits(16)));

        given().spec(gateway()).queryParam("from", now.minusSeconds(30).toString()).queryParam("to", now.plusSeconds(30).toString())
                .queryParam("granularity", unit)
            .when().get(DASH + "charts")
            .then()
                .statusCode(200)
                .body("approved.sum()", greaterThanOrEqualTo(1), "[0].timestamp", notNullValue());
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"recent,limit,0,positive", "recent,limit,501,500", "charts,granularity,week,hour or day",
            "charts,from,X,from", "charts,to,X,to"})
    void invalid(String path, String key, String value, String detail) {
        given().spec(gateway()).queryParam(key, value)
            .when().get(DASH + path)
            .then().spec(error(400, "transaction-logger", detail));
    }

    @Test
    void rejectsReversedChartRange() {
        var query = Map.of("from", "2026-01-02T00:00:00Z", "to", "2026-01-01T00:00:00Z");

        given().spec(gateway()).queryParams(query)
            .when().get(DASH + "charts")
            .then()
                .statusCode(400)
                .body("serviceName", equalTo("transaction-logger"), "error", equalTo("Validation error"));
    }
}
