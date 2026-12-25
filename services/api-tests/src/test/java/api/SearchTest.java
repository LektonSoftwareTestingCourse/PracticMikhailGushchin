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

// tz/08 §§3-5, TransactionFilter, TransactionSpecification, OffsetBasedPageRequest.
class SearchTest {
    @Test
    // tz/08 §3: default limit 50 and offset 0.
    void defaultPage() {
        String pan = digits(16);
        for (int i = 0; i < 51; i++) {
            store(record(pan));
        }

        given().spec(gateway()).queryParam("pan", pan)
            .when().get(SEARCH)
            .then()
                .statusCode(200)
                .body("total", equalTo(51), "transactions", hasSize(50), "transactions.pan", everyItem(equalTo(pan)));

        given().spec(gateway())
            .when().get(SEARCH)
            .then()
                .statusCode(200)
                .body("total", greaterThanOrEqualTo(51), "transactions", hasSize(50));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvFileSource(resources = "/search.csv", numLinesToSkip = 1)
    @DisplayName("Попарные сочетания параметров поиска и страниц")
    void combinesSearchFiltersAndPagination(int pan, int merchant, int issuer, int status, int mcc,
                  int from, int to, int reason, int limit, int offset) {
        // At least one of the first three unique identifiers is present in every row.
        var first = record(digits(16));
        first.put("issuerId", "I" + digits(9));
        first.put("status", "DECLINED");
        first.remove("authCode");
        first.put("declineReason", "Insufficient funds");
        first.put("createdAt", Instant.now().minusSeconds(10).toString());
        store(first);
        var second = new HashMap<>(first);
        second.put("id", UUID.randomUUID().toString());
        second.put("stan", digits(6));
        second.put("rrn", digits(12));
        second.put("createdAt", Instant.now().toString());
        store(second);

        String day = first.get("transmissionDateTime").toString().substring(0, 10);
        var query = new HashMap<String, Object>();
        if (pan == 1) query.put("pan", first.get("pan"));
        if (merchant == 1) query.put("merchantId", first.get("merchantId"));
        if (issuer == 1) query.put("issuerId", first.get("issuerId"));
        if (status == 1) query.put("status", "DECLINED");
        if (mcc == 1) query.put("mcc", "5411");
        if (from == 1) query.put("dateFrom", day);
        if (to == 1) query.put("dateTo", day);
        if (reason == 1) query.put("declineReason", "funds");
        if (limit == 1) query.put("limit", 1);
        if (offset == 1) query.put("offset", 1);

        given().spec(gateway()).queryParams(query)
            .when().get(SEARCH)
            .then()
                .statusCode(200)
                .body("total", equalTo(2), "transactions", hasSize(limit + offset == 0 ? 2 : 1),
                        "transactions[0].id", equalTo((offset == 1 ? first : second).get("id")));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"merchantId,other", "issuerId,other", "status,DECLINED", "mcc,5812",
            "dateFrom,2099-01-01", "dateTo,2000-01-01", "declineReason,blocked", "offset,1"})
    void excludesNonMatching(String field, String value) {
        String pan = digits(16);
        store(record(pan));

        given().spec(gateway()).queryParam("pan", pan).queryParam(field, value)
            .when().get(SEARCH)
            .then()
                .statusCode(200)
                .body("total", equalTo(field.equals("offset") ? 1 : 0), "transactions", hasSize(0));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"limit,0,greater than", "limit,501,500", "offset,-1,greater than",
            "status,UNKNOWN,convert", "dateFrom,bad,convert", "dateTo,bad,convert", "limit,X,convert", "offset,X,convert"})
    void badQuery(String field, String value, String rule) {
        for (String path : List.of(SEARCH, TX + "/export")) {
            var response = given().spec(gateway()).queryParam(field, value)
                .when().get(path)
                .then();
            response.spec(error(400, "transaction-logger", field));
            response.body("message", containsStringIgnoringCase(rule));
        }
    }

    @Test
    void reversedDates() {
        var query = Map.of("dateFrom", "2026-01-02", "dateTo", "2026-01-01");

        given().spec(gateway()).queryParams(query)
            .when().get(SEARCH)
            .then()
                .statusCode(400)
                .body("serviceName", equalTo("transaction-logger"), "error", equalTo("Validation error"));
    }

    @Test
    void csvAndSearch() {
        var row = record(digits(16));
        store(row);
        var filter = Map.of("status", "APPROVED", "pan", row.get("pan"), "limit", 500, "offset", 0);

        given().spec(gateway()).queryParams(filter)
            .when().get(SEARCH)
            .then()
                .statusCode(200)
                .body("total", equalTo(1), "transactions[0].id", equalTo(row.get("id")));

        given().spec(gateway()).queryParams(filter)
            .when().get(TX + "/export")
            .then().statusCode(200).contentType("text/csv")
                .header("Content-Disposition", containsString("transactions.csv"))
                .body(containsString("id,mti,stan,rrn,pan"), containsString(row.get("id").toString()));
    }

    @Test
    @DisplayName("Поиск по дате включает обе границы суток UTC")
    void includesWholeUtcDay() {
        String pan = digits(16);
        String day = "2026-01-02";
        var includedIds = new ArrayList<String>();

        for (String time : List.of("2026-01-01T23:59:59Z", "2026-01-02T00:00:00Z",
                "2026-01-02T23:59:59Z", "2026-01-03T00:00:00Z")) {
            var row = record(pan);
            row.put("transmissionDateTime", time);
            store(row);

            if (time.startsWith(day)) {
                includedIds.add(row.get("id").toString());
            }
        }

        given().spec(gateway()).queryParams(Map.of("pan", pan, "dateFrom", day, "dateTo", day))
            .when().get(SEARCH)
            .then()
                .statusCode(200)
                .body("total", equalTo(2), "transactions.id", containsInAnyOrder(includedIds.toArray(String[]::new)));
    }
}
