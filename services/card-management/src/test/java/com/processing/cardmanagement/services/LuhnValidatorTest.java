package com.processing.cardmanagement.services;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class LuhnValidatorTest {
    @ParameterizedTest(name = "pan={0}, valid={1}")
    @CsvSource({
            "4000001234567899, true",
            "4000001234567898, false",
            "4000001234567890, false",
            "4111111111111111, true"
    })
    void shouldCheckLastDigitWhenValidatingPan(String pan, boolean expected) {
        // Arrange
        var validator = new LuhnValidator();

        // Act
        boolean valid = validator.isValid(pan);

        // Assert
        assertThat(valid).isEqualTo(expected);
    }
}
