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

// tz/05 §§2-5, CardController, CardServiceImpl, GlobalExceptionHandler (CMS).
class CardsTest {
    private static final String CMS = "card-management";

    // Binary covering array: all four values for each pair of the seven query parameters.
    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"0,0,0,0,0,0,0", "0,0,1,0,1,1,1", "0,1,0,1,0,1,1", "0,1,1,1,1,0,0",
            "1,0,0,1,1,0,1", "1,0,1,1,0,1,0", "1,1,0,0,1,1,0", "1,1,1,0,0,0,1"})
    void filters(int bin, int issuer, int state, int start, int end, int limit, int offset) {
        Instant now = Instant.now();
        card();
        card();
        var query = new HashMap<String, Object>();
        if (bin == 1) query.put("bin", "400000");
        if (issuer == 1) query.put("issuerId", "ISS001");
        if (state == 1) query.put("status", "ACTIVE");
        if (start == 1) query.put("startDate", now.minusSeconds(5).toString());
        if (end == 1) query.put("endDate", now.plusSeconds(30).toString());
        if (limit == 1) query.put("limit", 1);
        if (offset == 1) query.put("offset", 1);

        var result = given().spec(gateway()).queryParams(query)
            .when().get(CARDS)
            .then()
                .statusCode(200)
                .body("total", greaterThanOrEqualTo(2), "cards", not(empty()));
        if (limit == 1) result.body("cards", hasSize(1));
        if (bin == 1) result.body("cards.bin", everyItem(equalTo("400000")));
        if (issuer == 1) result.body("cards.issuerId", everyItem(equalTo("ISS001")));
        if (state == 1) result.body("cards.status", everyItem(equalTo("ACTIVE")));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"dailyLimit", "monthlyLimit"})
    void negativePatch(String field) {
        var path = CARDS + "/" + card();

        given().spec(gateway()).body(Map.of(field, -1))
            .when().patch(path)
            .then().spec(error(400, CMS, "negative"));
    }

    @Test
    void missingReservationData() {
        String path = CARDS + "/" + card();

        given().spec(gateway()).body(Map.of("amount", 1))
            .when().post(path + "/reserve")
            .then().spec(error(400, CMS, "blank"));

        given().spec(gateway()).body(Map.of("amount", 1, "rrn", digits(12)))
            .when().post(path + "/rollback")
            .then().spec(error(400, CMS, "blank"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"bin", "cardholderName"})
    void requiredField(String field) {
        var body = draft(100, 200, 300);
        body.remove(field);

        given().spec(gateway()).body(body)
            .when().post(CARDS)
            .then().spec(error(400, CMS, "blank"));
    }

    @Test
    void requiredBins() {
        var body = Map.of("count", 1, "bins", List.of());

        given().spec(gateway()).body(body)
            .when().post(CARDS + "/generate")
            .then().spec(error(400, CMS, "empty"));
    }

    @Test
    void blockedReserve() {
        String pan = card();
        status(pan, "BLOCKED");
        var body = Map.of("amount", 1, "rrn", digits(12));

        given().spec(gateway()).body(body)
            .when().post(CARDS + "/" + pan + "/reserve")
            .then().spec(error(409, CMS, "BLOCKED"));
        balance(pan, 1000);
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"ACTIVE", "INACTIVE", "BLOCKED", "EXPIRED"})
    void pageByStatus(String value) {
        String pan = card();
        if (!value.equals("ACTIVE")) status(pan, value);

        var page = given().spec(gateway()).queryParam("status", value).queryParam("limit", 1)
            .when().get(CARDS)
            .then().statusCode(200).body("cards", hasSize(1), "cards[0].status", equalTo(value))
                .extract().jsonPath();

        given().spec(gateway()).queryParam("status", value).queryParam("offset", page.getInt("total"))
            .when().get(CARDS)
            .then().statusCode(200).body("cards", hasSize(0), "total", equalTo(page.getInt("total")));
    }

    @Test
    @DisplayName("Повторное чтение попадает в кеш, PATCH сбрасывает кеш")
    // ResponseCachingGatewayFilterFactory: GET cache, invalidation on PATCH.
    void lifecycleAndCache() {
        String pan = card();
        String path = CARDS + "/" + pan;
        assertThat(checksum(pan), equalTo(0));

        given().spec(gateway())
            .when().get(path)
            .then().statusCode(200).header("X-Cache", "MISS")
                .body("pan", equalTo(pan), "status", equalTo("ACTIVE"), "id", matchesPattern("[a-f0-9-]{36}"),
                        "issuerId", equalTo("ISS001"), "cardholderName", equalTo("IVAN PETROV"),
                        "currencyCode", equalTo("643"), "createdAt", notNullValue());

        given().spec(gateway())
            .when().get(path)
            .then().statusCode(200).header("X-Cache", "HIT").body("pan", equalTo(pan));
        status(pan, "BLOCKED");

        given().spec(gateway())
            .when().get(path)
            .then().statusCode(200).header("X-Cache", "MISS").body("status", equalTo("BLOCKED"));
    }

    private int checksum(String pan) {
        int sum = 0;
        for (int i = 0; i < pan.length(); i++) {
            int n = (pan.charAt(i) - '0') * (i % 2 == 0 ? 2 : 1);
            sum += n > 9 ? n - 9 : n;
        }
        return sum % 10;
    }

    @Test
    void deleteRemovesCard() {
        String path = CARDS + "/" + card();

        given().spec(gateway())
            .when().delete(path)
            .then().statusCode(204).body(emptyString());

        given().spec(gateway())
            .when().get(path)
            .then().spec(error(404, CMS, "not found"));

        given().spec(gateway())
            .when().delete(path)
            .then().spec(error(404, CMS, "not found"));

        given().spec(gateway()).body(Map.of("status", "ACTIVE"))
            .when().patch(path)
            .then().spec(error(404, CMS, "not found"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(ints = {1, 9})
    @DisplayName("PAN из 16 цифр с изменённой контрольной цифрой не найден")
    void wrongLuhnDigit(int delta) {
        String pan = card();
        String other = pan.substring(0, 15) + ((pan.charAt(15) - '0' + delta) % 10);

        given().spec(gateway())
            .when().get(CARDS + "/" + other)
            .then().spec(error(404, CMS, "not found"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"", "12", "X"})
    void panFormat(String suffix) {
        String path = CARDS + "/" + digits(15) + suffix;

        given().spec(gateway())
            .when().get(path)
            .then().spec(error(400, CMS, "exactly 16 digits"));

        given().spec(gateway())
            .when().delete(path)
            .then().spec(error(400, CMS, "exactly 16 digits"));

        given().spec(gateway()).body(Map.of("status", "ACTIVE"))
            .when().patch(path)
            .then().spec(error(400, CMS, "exactly 16 digits"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"bin,12345,6 digits", "bin,1234567,6 digits", "bin,40000X,6 digits",
            "cardholderName,Test,uppercase", "currencyCode,64,3 symbols", "currencyCode,6430,3 symbols",
            "currencyCode,RUB,digits only", "dailyLimit,-1,negative", "monthlyLimit,-1,negative",
            "bin,999999,BIN not found"})
    void createValidation(String field, String value, String rule) {
        var request = draft(100, 200, 300);
        request.put(field, field.endsWith("Limit") ? Integer.valueOf(value) : value);

        given().spec(gateway()).body(request)
            .when().post(CARDS)
            .then().spec(error(value.equals("999999") ? 404 : 400, CMS, rule));
    }

    @Test
    void patchLimits() {
        String path = CARDS + "/" + card();

        given().spec(gateway()).body(Map.of("dailyLimit", 0, "monthlyLimit", 0, "availableBalance", 0))
            .when().patch(path)
            .then().statusCode(200).body("dailyLimit", equalTo(0), "monthlyLimit", equalTo(0),
                        "availableBalance", equalTo(0));

        given().spec(gateway()).body(Map.of("dailyLimit", 1))
            .when().patch(path)
            .then().spec(error(400, CMS, "larger"));
    }

    @Test
    void bulkUpdate() {
        String pan = card();
        var body = Map.of("pans", List.of(pan), "status", "INACTIVE");

        given().spec(gateway()).body(body)
            .when().post(CARDS + "/bulk-update")
            .then().statusCode(200).body("updated", equalTo(1));
        balance(pan, 1000).body("status", equalTo("INACTIVE"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(booleans = {true, false})
    void bulkRequiresOneSelector(boolean both) {
        var body = new HashMap<String, Object>();
        body.put("status", "BLOCKED");
        if (both) {
            body.put("pans", List.of(card()));
            body.put("bins", List.of("999999"));
        }

        given().spec(gateway()).body(body)
            .when().post(CARDS + "/bulk-update")
            .then().spec(error(400, CMS, "must be provided"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"1,400000,201,ok", "0,400000,400,greater than", "10001,400000,400,maximum",
            "1,999999,404,BIN not found", "1,4,400,6 digits"})
    void generate(int count, String bin, int http, String detail) {
        var body = Map.of("count", count, "bins", List.of(bin));

        var response = given().spec(gateway()).body(body)
            .when().post(CARDS + "/generate")
            .then();
        if (http != 201) {
            response.spec(error(http, CMS, detail));
            return;
        }
        String pan = response.statusCode(201).body("cards", hasSize(count), "generated", equalTo(count),
                "cards[0].bin", equalTo(bin), "cards[0].status", oneOf("ACTIVE", "BLOCKED", "INACTIVE", "EXPIRED"))
                .extract().path("cards[0].pan");
        assertThat(checksum(pan), equalTo(0));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"limit,0,400,greater than", "limit,10001,413,10000", "offset,-1,400,negative",
            "bin,12X456,400,6 digits", "issuerId,abc,400,issuerId", "issuerId,12345678901,400,issuerId"})
    void listValidation(String key, String value, int http, String rule) {
        given().spec(gateway()).queryParam(key, value)
            .when().get(CARDS)
            .then().spec(error(http, CMS, rule));
    }

    @Test
    void listByStatusAndDates() {
        String from = Instant.now().minusSeconds(10).toString();
        String pan = card();
        status(pan, "BLOCKED");
        var query = Map.of("startDate", from, "endDate", Instant.now().plusSeconds(10).toString(),
                "status", "BLOCKED", "issuerId", "ISS001", "bin", "400000", "limit", 10000, "offset", 0);

        given().spec(gateway()).queryParams(query)
            .when().get(CARDS)
            .then()
                .statusCode(200)
                .body("cards.pan", hasItem(pan), "cards.status", everyItem(equalTo("BLOCKED")),
                        "cards.bin", everyItem(equalTo("400000")), "cards.issuerId", everyItem(equalTo("ISS001")));

        given().spec(gateway()).queryParam("bin", "999999")
            .when().get(CARDS)
            .then()
                .statusCode(200)
                .body("total", equalTo(0), "cards", hasSize(0));
    }

    @Test
    void reserveAndUndo() {
        String pan = card();
        String path = CARDS + "/" + pan;
        var body = reservation(pan, digits(12), 400);

        given().spec(gateway()).body(body)
            .when().post(path + "/reserve")
            .then().statusCode(200).body("availableBalance", equalTo(600));

        given().spec(gateway()).body(body)
            .when().post(path + "/reserve")
            .then().spec(error(409, CMS, "RRN"));

        given().spec(gateway()).body(body)
            .when().post(path + "/rollback")
            .then().statusCode(200).body("availableBalance", equalTo(1000));

        given().spec(gateway()).body(body)
            .when().post(path + "/rollback")
            .then().spec(error(409, CMS, "already"));
    }

    @Test
    void reserveDenied() {
        String pan = card();
        var body = reservation(pan, digits(12), 1001);
        String path = CARDS + "/" + pan;

        given().spec(gateway()).body(body)
            .when().post(path + "/reserve")
            .then().spec(error(402, CMS, "funds"));

        given().spec(gateway()).body(body)
            .when().post(path + "/rollback")
            .then().spec(error(404, CMS, "reservation"));

        given().spec(gateway()).body(body)
            .when().post(CARDS + "/" + digits(16) + "/reserve")
            .then().spec(error(404, CMS, "not found"));
        balance(pan, 1000);
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"0,,greater than", "-1,,greater than",
            "1,12345678901,12 digits", "1,1234567890123,12 digits", "1,12345678901X,12 digits"})
    void reserveValidation(int amount, String rrn, String rule) {
        String pan = card();
        String path = CARDS + "/" + pan;
        var body = reservation(pan, rrn == null ? digits(12) : rrn, amount);

        given().spec(gateway()).body(body)
            .when().post(path + "/reserve")
            .then().spec(error(400, CMS, rule));

        given().spec(gateway()).body(body)
            .when().post(path + "/rollback")
            .then().spec(error(400, CMS, rule));
    }

    @Test
    @DisplayName("Даты включительны, фильтры и смещение применяются к конкретным картам")
    void filtersHonorDatesAndOffset() {
        String first = card();
        String firstTime = balance(first, 1000).extract().path("createdAt");

        String second = card();
        String secondTime = balance(second, 1000).extract().path("createdAt");
        assertThat(Instant.parse(secondTime), greaterThan(Instant.parse(firstTime)));

        var range = Map.of("startDate", firstTime, "endDate", secondTime, "limit", 1);

        String firstPage = given().spec(gateway()).queryParams(range)
            .when().get(CARDS)
            .then()
                .statusCode(200)
                .body("total", equalTo(2), "cards", hasSize(1))
                .extract().path("cards[0].pan");

        String nextPage = given().spec(gateway()).queryParams(range).queryParam("offset", 1)
            .when().get(CARDS)
            .then()
                .statusCode(200)
                .body("total", equalTo(2), "cards", hasSize(1))
                .extract().path("cards[0].pan");

        // No sort order is promised; the two pages must contain distinct cards.
        assertThat(List.of(firstPage, nextPage), containsInAnyOrder(first, second));

        given().spec(gateway()).queryParams(Map.of("startDate", firstTime, "endDate", firstTime))
            .when().get(CARDS)
            .then()
                .statusCode(200)
                .body("total", equalTo(1), "cards.pan", contains(first));

        given().spec(gateway()).queryParams(Map.of("startDate", secondTime, "endDate", secondTime))
            .when().get(CARDS)
            .then()
                .statusCode(200)
                .body("total", equalTo(1), "cards.pan", contains(second));
    }
}
