package api;

import io.restassured.builder.ResponseSpecBuilder;
import io.restassured.specification.ResponseSpecification;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.util.*;

import static api.support.Data.*;
import static api.support.Http.*;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

// AuthorizationRequest, RollbackRequest, BinLookupController, Gateway application.yml.
class InternalTest {
    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {AUTH, LOG, ROUTE, UNDO})
    void internalPathsAreNotPublished(String path) {
        given().spec(gateway()).body("{}")
            .when().post(path)
            .then()
                .statusCode(404)
                .body("path", equalTo(path), "error", equalTo("Not Found"), "requestId", notNullValue());
    }

    @Test
    void swagger() {
        given().spec(gateway()).redirects().follow(false)
            .when().get("/docs")
            .then()
                .statusCode(302)
                .header("Location", endsWith("/swagger-ui/index.html"));

        given().spec(gateway())
            .when().get("/v3/api-docs")
            .then().statusCode(200).body("openapi", startsWith("3."));
    }

    @Test
    void routeMalformedJson() {
        given().spec(service(SWITCH_PORT)).body("{")
            .when().post(ROUTE)
            .then()
                .statusCode(400)
                .body("status", equalTo(400), "error", equalTo("Bad Request"), "path", equalTo(ROUTE));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"switch,/api/transactions", "cards,/api/cards", "logger,/api/transactions/search",
            "merchant,/api/simulator/merchant/run", "terminal,/api/simulator/terminal/run"})
    void documentation(String name, String path) {
        given().spec(gateway())
            .when().get("/" + name + "-docs")
            .then()
                .statusCode(200)
                .body("openapi", startsWith("3."), "paths", hasKey(path));
    }

    @Test
    void binLookup() {
        given().spec(service(BIN_PORT)).queryParam("delay", 1)
            .when().get("/api/bin/400000")
            .then()
                .statusCode(200).body("bin", equalTo("400000"), "issuerId", equalTo("ISS001"));

        given().spec(service(BIN_PORT))
            .when().get("/api/bin/999999")
            .then().statusCode(404).body(emptyString());

        given().spec(service(BIN_PORT)).queryParam("fail", true)
            .when().get("/api/bin/400000")
            .then()
                .statusCode(500).body(emptyString());
    }

    @Test
    void merchantsDirect() {
        given().spec(service(MERCHANT_PORT))
            .when().get("/api/simulator/merchants")
            .then()
                .statusCode(200).body("mcc", hasItem("5411"), "id", everyItem(notNullValue()));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @ValueSource(strings = {"mti", "stan", "pan", "processingCode", "amount", "currencyCode",
            "transmissionDateTime", "terminalId", "merchantId", "mcc", "acquirerId", "issuerId"})
    @DisplayName("Отсутствие обязательного поля вызывает ошибку валидации")
    void required(String field) {
        var request = payment(card(), 1);
        request.put("issuerId", "ISS001");
        request.remove(field);

        given().spec(service(AUTH_PORT)).body(request)
            .when().post(AUTH)
            .then().spec(badRequest(AUTH));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"mti,4", "stan,6", "pan,16", "processingCode,6", "currencyCode,3",
            "terminalId,8", "merchantId,15", "mcc,4"})
    void exactLength(String field, int length) {
        var request = payment(card(), 1);
        request.put("issuerId", "ISS001");
        for (int n : List.of(length - 1, length + 1)) {
            request.put(field, digits(n));

            given().spec(service(AUTH_PORT)).body(request)
                .when().post(AUTH)
                .then().spec(badRequest(AUTH));
        }
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"pan,123", "rrn,X", "amount,0", "amount,-1"})
    void invalidRollback(String field, String value) {
        var request = reservation(card(), digits(12), 1);
        request.put(field, field.equals("amount") ? Integer.valueOf(value) : value);

        given().spec(service(AUTH_PORT)).body(request)
            .when().post(UNDO)
            .then().spec(badRequest(UNDO));
    }

    @Test
    void negativeAmount() {
        var request = payment(card(), -1);
        request.put("issuerId", "ISS001");

        given().spec(service(AUTH_PORT)).body(request)
            .when().post(AUTH)
            .then().spec(badRequest(AUTH));
    }

    // Spring returns no validation details. DefectTest.validationMessage checks this separately.
    private ResponseSpecification badRequest(String path) {
        return new ResponseSpecBuilder().expectStatusCode(400)
                .expectBody("status", equalTo(400)).expectBody("error", equalTo("Bad Request"))
                .expectBody("path", equalTo(path)).expectBody("timestamp", notNullValue()).build();
    }
}
