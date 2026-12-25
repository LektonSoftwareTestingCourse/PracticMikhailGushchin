package api;

import io.restassured.builder.ResponseSpecBuilder;
import io.restassured.specification.ResponseSpecification;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.util.*;
import java.time.*;

import static api.support.Data.*;
import static api.support.Http.*;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.awaitility.Awaitility.await;

// tz/02 §1-2, TransactionRequestValidator and TransactionValidationFilter.
class GatewayTest {
    // OpenAPI maxLength, Switch pads short identifiers before Authorization.
    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"terminalId,TERM001", "merchantId,MERCH123456789"})
    void shortIdentifier(String field, String value) {
        var tx = payment(card(), 1);
        tx.put(field, value);

        given().spec(gateway()).body(tx)
            .when().post(TX)
            .then()
                .statusCode(200)
                .body("responseCode", equalTo("00"), "stan", equalTo(tx.get("stan")));
    }

    @Test
    void optionalTerminalType() {
        var body = payment(card(), 1);
        body.remove("terminalType");

        given().spec(gateway()).body(body)
            .when().post(TX)
            .then()
                .statusCode(200)
                .body("status", equalTo("APPROVED"), "responseCode", equalTo("00"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"amount", "transmissionDateTime"})
    void unreadable(String field) {
        var body = payment(card(), 1);
        body.put(field, "invalid");

        given().spec(gateway()).body(body)
            .when().post(TX)
            .then().spec(validationError("Request body must be valid JSON"));
    }

    @Test
    @DisplayName("Платёж с нулевой суммой не попадает в журнал")
    void invalidPaymentNeverStored() {
        String pan = card();

        given().spec(gateway()).body(payment(pan, 0))
            .when().post(TX)
            .then().spec(validationError("Field 'amount' must be > 0"));

        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> given().spec(gateway()).queryParam("pan", pan)
                        .when().get(SEARCH)
                        .then()
                        .statusCode(200).body("total", equalTo(0), "transactions", hasSize(0)));
        balance(pan, 1000);
    }

    @Test
    void health() {
        given().spec(gateway())
            .when().get("/health")
            .then().statusCode(200).contentType("application/json")
                .body("status", equalTo("ok"), "service", equalTo("gateway"), "version", equalTo("1.0.0"))
                .body("services.switch", equalTo("ok"), "services.authorization", equalTo("ok"),
                        "services.logger", equalTo("ok"), "services.cardManagement", equalTo("ok"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"mti", "stan", "pan", "processingCode", "amount", "currencyCode",
            "transmissionDateTime", "terminalId", "merchantId", "mcc", "acquirerId"})
    @DisplayName("Отсутствие обязательного поля вызывает ошибку валидации")
    void required(String field) {
        var request = payment(card(), 1);
        request.remove(field);

        given().spec(gateway()).body(request)
            .when().post(TX)
            .then().spec(validationError("Field '" + field + "' is required"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"mti,0200,must be '0100'", "mti,100,must be '0100'", "mti,00100,must be '0100'",
            "pan,400000000000000,must be exactly 16 digits", "pan,40000000000000000,must be exactly 16 digits",
            "pan,400000000000000A,must be exactly 16 digits", "stan,' ',is required",
            "amount,-1,must be > 0", "amount,0,must be > 0",
            "currencyCode,64,must be exactly 3 characters", "currencyCode,0643,must be exactly 3 characters",
            "mcc,123,must be exactly 4 digits", "mcc,12345,must be exactly 4 digits",
            "mcc,54X1,must be exactly 4 digits"})
    @DisplayName("Нарушение одного правила формата даёт 400")
    void format(String field, String value, String rule) {
        var request = payment(card(), 1);
        request.put(field, field.equals("amount") ? Integer.valueOf(value) : value);

        given().spec(gateway()).body(request)
            .when().post(TX)
            .then().spec(validationError("Field '" + field + "' " + rule));
    }

    @Test
    void malformedJson() {
        given().spec(gateway()).body("{\"mti\":\"0100\"")
            .when().post(TX)
            .then().spec(validationError("Request body must be valid JSON"));
    }

    private ResponseSpecification validationError(String message) {
        return new ResponseSpecBuilder().expectStatusCode(400)
                .expectBody("serviceName", equalTo("gateway"))
                .expectBody("error", equalTo("VALIDATION_ERROR"))
                .expectBody("message", equalTo(message))
                .expectBody("timestamp", notNullValue())
                .expectBody("$", hasKey("retryAfterMs"))
                .expectBody("retryAfterMs", nullValue()).build();
    }
}
