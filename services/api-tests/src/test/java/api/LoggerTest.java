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

// tz/08 §2, TransactionRequest, TransactionMapper.matches, GlobalExceptionHandler.
class LoggerTest {
    @Test
    void createdAtIsNotBusinessData() {
        var row = record(digits(16));
        store(row);
        row.put("createdAt", Instant.now().plusSeconds(1).toString());

        given().spec(service(LOGGER_PORT)).body(row)
            .when().post(LOG)
            .then()
                .statusCode(200)
                .body("id", equalTo(row.get("id")), "createdAt", not(equalTo(row.get("createdAt"))));
    }

    @Test
    @DisplayName("Logger сохраняет один UUID один раз и отклоняет конфликт суммы")
    void redelivery() {
        var row = record(digits(16));
        store(row);

        given().spec(service(LOGGER_PORT)).body(row)
            .when().post(LOG)
            .then()
                .statusCode(200)
                .body("id", equalTo(row.get("id")), "amount", equalTo(300), "status", equalTo("APPROVED"));

        row.put("amount", 301);

        given().spec(service(LOGGER_PORT)).body(row)
            .when().post(LOG)
            .then().spec(error(409, "transaction-logger", row.get("id").toString()))
                .body("error", equalTo("Transaction conflict"), "message", containsString("different data"));

        given().spec(gateway()).queryParam("pan", row.get("pan"))
            .when().get(SEARCH)
            .then()
                .statusCode(200)
                .body("total", equalTo(1), "transactions", hasSize(1),
                        "transactions[0].id", equalTo(row.get("id")), "transactions[0].amount", equalTo(300));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"id", "mti", "stan", "pan", "processingCode", "amount", "currencyCode", "terminalId",
            "merchantId", "mcc", "acquirerId", "status", "transmissionDateTime", "createdAt"})
    @DisplayName("Отсутствие обязательного поля вызывает ошибку валидации")
    void required(String field) {
        var row = record(digits(16));
        row.remove(field);

        given().spec(service(LOGGER_PORT)).body(row)
            .when().post(LOG)
            .then().spec(error(400, "transaction-logger", field + ": must not be"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"stan,12345,6 digits", "stan,1234567,6 digits", "stan,12345A,6 digits",
            "processingCode,12345,6 digits", "processingCode,1234567,6 digits", "processingCode,12345X,6 digits",
            "currencyCode,RUB,3 digits", "currencyCode,12,3 digits", "currencyCode,1234,3 digits",
            "pan,123456789012345,16 digits", "pan,12345678901234567,16 digits", "pan,123456789012345X,16 digits",
            "mcc,123,4 digits", "mcc,12345,4 digits", "mcc,123X,4 digits",
            "amount,0,greater than 0", "amount,-1,greater than 0", "acquiringFee,-1,greater than or equal",
            "processingTimeMs,-1,greater than or equal"})
    @DisplayName("Нарушение одного правила формата даёт 400")
    void format(String field, String value, String rule) {
        var row = record(digits(16));
        row.put(field, Set.of("amount", "acquiringFee", "processingTimeMs").contains(field)
                ? Integer.valueOf(value) : value);

        var response = given().spec(service(LOGGER_PORT)).body(row)
            .when().post(LOG)
            .then();
        response.spec(error(400, "transaction-logger", field + ":"));
        response.body("message", containsString(rule));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"mti,4", "rrn,12", "terminalId,8", "terminalType,10", "merchantId,15",
            "acquirerId,10", "issuerId,10", "declineReason,100", "authCode,6"})
    void length(String field, int max) {
        var row = record(digits(16));
        row.put(field, "1".repeat(max + 1));

        given().spec(service(LOGGER_PORT)).body(row)
            .when().post(LOG)
            .then().spec(error(400, "transaction-logger",
                field + ": size must be between 0 and " + max));
        row.put(field, "1".repeat(max));
        store(row);
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"id", "status", "createdAt", "transmissionDateTime"})
    void unreadable(String field) {
        var row = record(digits(16));
        row.put(field, "INVALID");

        given().spec(service(LOGGER_PORT)).body(row)
            .when().post(LOG)
            .then().spec(error(400, "transaction-logger", "malformed"));
    }
}
