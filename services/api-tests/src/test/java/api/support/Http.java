package api.support;

import io.restassured.builder.RequestSpecBuilder;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import io.restassured.response.ValidatableResponse;
import io.restassured.builder.ResponseSpecBuilder;
import io.restassured.specification.ResponseSpecification;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

public final class Http {
    public static final int CMS_PORT = 18081;
    public static final int SWITCH_PORT = 18082;
    public static final int AUTH_PORT = 18083;
    public static final int MERCHANT_PORT = 18084;
    public static final int LOGGER_PORT = 18088;
    public static final int OFFLINE_GATEWAY_PORT = 18090;
    public static final int BIN_PORT = 18096;
    public static final int OFFLINE_AUTH_PORT = 18183;

    public static final String CARDS = "/api/cards";
    public static final String TX = "/api/transactions";
    public static final String SEARCH = TX + "/search";
    public static final String LOG = "/api/internal/log";
    public static final String AUTH = "/api/internal/authorize";
    public static final String UNDO = "/api/internal/rollback";
    public static final String ROUTE = "/api/internal/route";

    private static final RequestSpecification BASE = new RequestSpecBuilder()
            .setBaseUri("http://127.0.0.1")
            .setContentType(ContentType.JSON)
            .setConfig(io.restassured.config.RestAssuredConfig.config().logConfig(
                    io.restassured.config.LogConfig.logConfig().enableLoggingOfRequestAndResponseIfValidationFails()))
            .build();

    public static RequestSpecification gateway() {
        return service(18080);
    }

    public static RequestSpecification service(int port) {
        return new RequestSpecBuilder().addRequestSpecification(BASE).setPort(port).build();
    }

    public static ValidatableResponse balance(String pan, int expected) {
        // Direct CMS read bypasses the Gateway GET cache.
        return given().spec(service(CMS_PORT))
            .when().get(CARDS + "/" + pan)
            .then()
                .statusCode(200)
                .body("pan", equalTo(pan), "availableBalance", equalTo(expected));
    }

    public static ResponseSpecification error(int status, String source, String detail) {
        return new ResponseSpecBuilder().expectStatusCode(status)
                .expectBody("serviceName", equalTo(source))
                .expectBody("error", not(blankOrNullString()))
                .expectBody("message", containsStringIgnoringCase(detail))
                .expectBody("timestamp", notNullValue()).build();
    }
}
