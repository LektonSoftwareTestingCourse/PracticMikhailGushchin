package com.processing.service;

import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.config.SwitchProperties;
import com.processing.exception.AuthorizationException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AuthorizationClientTest {
    private static final String URL = "http://authorization.test";
    private static final String RRN = "612312345678";
    private MockRestServiceServer server;
    private AuthorizationClient client;

    @BeforeEach
    void setUp() {
        var builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        var properties = new SwitchProperties("1", null, URL, null, null, null,
                new SwitchProperties.RetryProperties(1, null), null);
        var retry = Retry.of("auth", RetryConfig.custom().maxAttempts(1).build());
        client = new AuthorizationClient(properties, builder.build(), retry, CircuitBreaker.ofDefaults("auth"));
    }

    @AfterEach
    void verifyRequests() {
        server.verify();
    }

    @ParameterizedTest(name = "authorization status={0}, code={1}")
    @CsvSource({"APPROVED, 00", "DECLINED, 51"})
    void shouldReturnDecisionWhenAuthorizationResponds(String status, String code) {
        // Arrange
        var request = request();
        respond("authorize", decision(status, code));

        // Act
        var result = client.authorize(request);

        // Assert
        assertThat(result.status()).isEqualTo(status);
        assertThat(result.responseCode()).isEqualTo(code);
    }

    @ParameterizedTest(name = "invalid authorization body={0}")
    @ValueSource(strings = {"", "{\"status\":\"PENDING\"}"})
    void shouldSignalUnavailableWhenDecisionIsMissingOrInvalid(String body) {
        // Arrange
        var request = request();
        respond("authorize", body);

        // Act
        var error = assertThrows(AuthorizationException.class, () -> client.authorize(request));

        // Assert
        assertThat(error.getStan()).isEqualTo(request.stan());
    }

    @ParameterizedTest(name = "rollback status={0}, code={1}")
    @CsvSource({"APPROVED, 00", "DECLINED, 14"})
    void shouldReturnRollbackResultWhenDecisionIsFinal(String status, String code) {
        // Arrange
        var request = request();
        server.expect(requestTo(URL + "/api/internal/rollback"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.rrn").value(RRN))
                .andExpect(jsonPath("$.pan").value(request.pan()))
                .andExpect(jsonPath("$.amount").value(request.amount().intValueExact()))
                .andRespond(withSuccess(decision(status, code), MediaType.APPLICATION_JSON));

        // Act
        var result = client.rollback(request, RRN);

        // Assert
        assertThat(result.status()).isEqualTo(status);
        assertThat(result.responseCode()).isEqualTo(code);
    }

    @ParameterizedTest(name = "invalid rollback body={0}")
    @ValueSource(strings = {"", "{\"status\":\"PENDING\"}"})
    void shouldLeaveRollbackUnconfirmedWhenDecisionIsMissingOrInvalid(String body) {
        // Arrange
        var request = request();
        respond("rollback", body);

        // Act
        var result = client.rollback(request, RRN);

        // Assert
        assertThat(result).isNull();
    }

    private void respond(String operation, String body) {
        server.expect(requestTo(URL + "/api/internal/" + operation))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    private static String decision(String status, String code) {
        return """
                {"status":"%s","responseCode":"%s"}
                """.formatted(status, code);
    }

    private static AuthorizationRequest request() {
        return new AuthorizationRequest("0100", "000123", "4000001234567899", "000000",
                BigDecimal.TEN, "643", Instant.parse("2026-03-31T12:00:00Z"),
                "TERM0001", "POS", "MERCH0000000001", "5411", "ACQ001", "ISS001");
    }
}
