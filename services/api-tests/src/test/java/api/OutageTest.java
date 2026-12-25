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
import static org.awaitility.Awaitility.await;

// tz/02 §§4-5. Port 18090 runs the same Gateway with unavailable downstreams and a one-token bucket.
class OutageTest {
    // Merchant GlobalExceptionHandler wraps a failed request for the card pool.
    @Test
    void merchantWithoutGateway() throws Exception {
        var body = Map.of("count", 1, "scenario", "grocery");
        try {
            compose("stop", "gateway");
            var response = given().spec(service(MERCHANT_PORT)).body(body)
                .when().post("/api/simulator/merchant/run")
                .then();
            response.spec(error(502, "Card management", "/api/cards"));
            response.body("error", equalTo("External service error"));
        } finally {
            compose("start", "gateway");
        }
    }

    @Test
    void degraded() {
        given().spec(service(OFFLINE_GATEWAY_PORT))
            .when().get("/health")
            .then()
                .statusCode(503)
                .body("status", equalTo("degraded"), "services.switch", equalTo("unavailable"),
                        "services.logger", equalTo("unavailable"), "services.authorization", equalTo("unavailable"),
                        "services.cardManagement", equalTo("unavailable"));
    }

    @ParameterizedTest(name = "[{index}] {arguments}")
    @CsvSource({"GET,/api/cards,cardManagement", "GET,/api/cards/{pan},cardManagement",
            "POST,/api/cards,cardManagement", "POST,/api/cards/generate,cardManagement",
            "PATCH,/api/cards/{pan},cardManagement", "DELETE,/api/cards/{pan},cardManagement",
            "POST,/api/cards/bulk-update,cardManagement", "POST,/api/cards/{pan}/reserve,cardManagement",
            "POST,/api/cards/{pan}/rollback,cardManagement", "GET,/api/transactions/search,logger",
            "GET,/api/transactions/export,logger", "GET,/api/dashboard/stats,logger",
            "GET,/api/dashboard/recent,logger", "GET,/api/dashboard/charts,logger",
            "POST,/api/simulator/terminal/run,terminalSimulator",
            "POST,/api/simulator/terminal/start-continuous,terminalSimulator",
            "POST,/api/simulator/terminal/stop,terminalSimulator",
            "POST,/api/simulator/merchant/run,merchantSimulator", "POST,/api/simulator/merchant/fee,merchantSimulator"})
    // Gateway application.yml route metadata and DownstreamErrorFilter.
    void unavailable(String method, String path, String source) {
        String url = path.replace("{pan}", digits(16));

        given().spec(service(OFFLINE_GATEWAY_PORT))
            .when().request(method, url)
            .then()
                .statusCode(503)
                .body("error", equalTo("SERVICE_UNAVAILABLE"), "serviceName", equalTo(source),
                        "message", containsString("temporarily unavailable"));
    }

    @Test
    @DisplayName("При превышении лимита Gateway возвращает 429 и Retry-After")
    void switchAndRateLimit() {
        var request = payment(card(), 1);
        await().atMost(Duration.ofSeconds(4)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                given().spec(service(OFFLINE_GATEWAY_PORT)).body(request)
                    .when().post(TX)
                    .then()
                        .statusCode(503)
                        .body("serviceName", equalTo("switch"), "error", equalTo("SERVICE_UNAVAILABLE")));

        given().spec(service(OFFLINE_GATEWAY_PORT)).body(request)
            .when().post(TX)
            .then().statusCode(429).header("Retry-After", "1")
                .body("error", equalTo("RATE_LIMIT_EXCEEDED"), "retryAfterMs", equalTo(1000),
                        "message", equalTo("Too many requests. Try again later."));
    }

    // Only the isolated Compose project created by scripts/api-tests.ps1 is controlled here.
    static void compose(String command, String name) throws Exception {
        String file = System.getProperty("stack");
        if (file == null || !java.nio.file.Path.of(file).getFileName().toString().matches("lr5-[0-9]+[.]json")) {
            throw new IllegalStateException("Use scripts/api-tests.ps1 or pass -Dstack for the test project");
        }
        var args = new ArrayList<>(List.of("docker", "compose", "-f", file, command));
        args.addAll(command.equals("stop") ? List.of("--timeout", "3") : List.of("--wait", "--wait-timeout", "150"));
        args.add(name);
        int exit = new ProcessBuilder(args).inheritIO().start().waitFor();
        assertThat(command + " " + name, exit, equalTo(0));
    }

    @Test
    @DisplayName("После отказа брокера баланс восстановлен, записи в поиске нет")
    // tz/03 §4, architecture.md: publisher confirms and compensation.
    void brokerRollback() throws Exception {
        String pan = card();
        var tx = payment(pan, 300);

        try {
            compose("stop", "rabbitmq");

            given().spec(gateway()).body(tx)
                .when().post(TX)
                .then()
                    .statusCode(200)
                    .body("responseCode", equalTo("96"), "declineReason", equalTo("System error"),
                            "status", equalTo("DECLINED"), "stan", equalTo(tx.get("stan")));
            balance(pan, 1000);
        } finally {
            compose("start", "rabbitmq");
        }

        // Prove the consumer works again before monitoring the negative window.
        String other = card();

        given().spec(gateway()).body(payment(other, 1))
            .when().post(TX)
            .then().statusCode(200).body("responseCode", equalTo("00"));
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(300)).untilAsserted(() ->
                given().spec(gateway()).queryParam("pan", other)
                    .when().get(SEARCH)
                    .then().statusCode(200).body("total", equalTo(1)));
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(6)).pollInterval(Duration.ofMillis(250))
                .untilAsserted(() -> given().spec(gateway()).queryParam("pan", pan)
                        .when().get(SEARCH)
                        .then()
                            .statusCode(200)
                        .body("total", equalTo(0), "transactions", hasSize(0)));
        balance(pan, 1000);
    }

    @Test
    // tz/03 §4: retry exhausted, Switch returns a business decline.
    void authUnavailable() throws Exception {
        var tx = payment(card(), 300);
        try {
            compose("stop", "authorization");

            given().spec(service(SWITCH_PORT)).body(tx)
                .when().post(ROUTE)
                .then()
                    .statusCode(200)
                    .body("status", equalTo("DECLINED"), "responseCode", equalTo("05"),
                            "declineReason", equalTo("Authorization service unavailable"));
        } finally {
            compose("start", "authorization");
        }
    }

    @Test
    // AuthControllerImpl.rollback maps SERVICE_UNAVAILABLE to HTTP 503.
    void cmsUnavailable() {
        String pan = card();
        var body = reservation(pan, digits(12), 1);

        given().spec(service(OFFLINE_AUTH_PORT)).body(body)
            .when().post(UNDO)
            .then()
                .statusCode(503)
                .body("responseCode", equalTo("96"), "declineReason", equalTo("SERVICE_UNAVAILABLE"));
    }
}
