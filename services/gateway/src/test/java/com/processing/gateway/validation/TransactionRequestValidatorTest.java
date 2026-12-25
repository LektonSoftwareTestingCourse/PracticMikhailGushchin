package com.processing.gateway.validation;

import com.processing.common.dto.authorization.AuthorizationRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class TransactionRequestValidatorTest {
    private static final String PAN = "4000001234567899";
    private static final String STAN = "000123";
    private static final Instant TIME = Instant.parse("2026-03-31T12:00:00Z");
    private final TransactionRequestValidator validator = new TransactionRequestValidator();

    @Test
    void shouldAcceptOneKopeckWhenRequiredFieldsAreValid() {
        // Arrange
        var request = validRequest().build();

        // Act & Assert
        assertDoesNotThrow(() -> validator.validate(request));
    }

    @ParameterizedTest(name = "{index}: {0}")
    @MethodSource("invalidRequests")
    void shouldExplainViolatedRuleWhenRequestIsInvalid(String expectedMessage, AuthorizationRequest request) {
        // Act & Assert
        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(TransactionValidationException.class)
                .hasMessageContaining(expectedMessage);
    }

    private static Stream<Arguments> invalidRequests() {
        return Stream.of(
                arguments("Request body is required", null),
                arguments("Field 'mti' must be '0100'", validRequest().mti("0200").build()),
                arguments("Field 'stan' is required", validRequest().stan(" ").build()),
                arguments("Field 'pan' is required", validRequest().pan(null).build()),
                arguments("Field 'pan' must be exactly 16 digits", validRequest().pan("400000123456789").build()),
                arguments("Field 'pan' must be exactly 16 digits", validRequest().pan("40000012345678990").build()),
                arguments("Field 'pan' must be exactly 16 digits", validRequest().pan("400000123456789X").build()),
                arguments("Field 'amount' is required", validRequest().amount(null).build()),
                arguments("Field 'amount' must be > 0", validRequest().amount(BigDecimal.ZERO).build()),
                arguments("Field 'amount' must be > 0", validRequest().amount(BigDecimal.valueOf(-1)).build()),
                arguments("Field 'currencyCode' must be exactly 3 characters",
                        validRequest().currencyCode("64").build()),
                arguments("Field 'currencyCode' must be exactly 3 characters",
                        validRequest().currencyCode("6430").build()),
                arguments("Field 'mcc' must be exactly 4 digits", validRequest().mcc("541").build()),
                arguments("Field 'mcc' must be exactly 4 digits", validRequest().mcc("54110").build()),
                arguments("Field 'mcc' must be exactly 4 digits", validRequest().mcc("541X").build()),
                arguments("Field 'transmissionDateTime' is required",
                        validRequest().transmissionDateTime(null).build()),
                arguments("Field 'processingCode' is required", validRequest().processingCode(null).build()),
                arguments("Field 'terminalId' is required", validRequest().terminalId(null).build()),
                arguments("Field 'merchantId' is required", validRequest().merchantId(null).build()),
                arguments("Field 'acquirerId' is required", validRequest().acquirerId(null).build())
        );
    }

    private static AuthorizationRequest.AuthorizationRequestBuilder validRequest() {
        return AuthorizationRequest.builder()
                .mti("0100")
                .stan(STAN)
                .pan(PAN)
                .processingCode("000000")
                .amount(BigDecimal.ONE)
                .currencyCode("643")
                .transmissionDateTime(TIME)
                .terminalId("TERM0001")
                .terminalType("POS")
                .merchantId("MERCH0000000001")
                .mcc("5411")
                .acquirerId("ACQ001");
    }
}
