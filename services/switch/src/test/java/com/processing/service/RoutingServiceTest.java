package com.processing.service;

import com.processing.config.SwitchProperties;
import com.processing.exception.UnknownBinException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RoutingServiceTest {
    private final RoutingService service = new RoutingService(new SwitchProperties(
            "1", Map.of("400000", "ISS001", "400001", "ISS002"), null, null, null, null, null, null));

    @ParameterizedTest(name = "pan={0}, issuer={1}")
    @CsvSource({"4000001234567899, ISS001", "4000011234567899, ISS002"})
    void shouldSelectIssuerWhenFirstSixDigitsMatch(String pan, String expectedIssuer) {
        // Act
        String issuer = service.getIssuerIdByPan(pan);

        // Assert
        assertThat(issuer).isEqualTo(expectedIssuer);
    }

    @ParameterizedTest(name = "unknown pan={0}")
    @NullSource
    @ValueSource(strings = {"40000", "9999991234567899"})
    void shouldRejectPanWhenBinIsMissingOrUnknown(String pan) {
        // Act & Assert
        assertThrows(UnknownBinException.class, () -> service.getIssuerIdByPan(pan));
    }
}
