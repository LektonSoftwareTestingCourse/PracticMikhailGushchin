package com.processing.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class AuthorizationRequestNormalizerTest {
    @ParameterizedTest(name = "terminal ID: {0} -> {1}")
    @CsvSource({
            ",",
            "' ', ' '",
            "TERM123, TERM1230",
            "TERM1234, TERM1234",
            "TERM12345, TERM1234"
    })
    void shouldFormatTerminalIdWhenPreparingAuthorization(String input, String expected) {
        // Act
        String result = AuthorizationRequestNormalizer.normalizeTerminalId(input);

        // Assert
        assertThat(result).isEqualTo(expected);
    }

    @ParameterizedTest(name = "merchant ID: {0} -> {1}")
    @CsvSource({
            ",",
            "' ', ' '",
            "MERCH123456789, MERCH1234567890",
            "MERCH1234567890, MERCH1234567890",
            "MERCH01234567890, MERCH1234567890",
            "MERCH12345678901, MERCH1234567890",
            "STORE01234567890, STORE0123456789"
    })
    void shouldFormatMerchantIdWhenPreparingAuthorization(String input, String expected) {
        // Act
        String result = AuthorizationRequestNormalizer.normalizeMerchantId(input);

        // Assert
        assertThat(result).isEqualTo(expected);
    }
}
