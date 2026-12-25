package com.processing.cardmanagement.models;

import com.processing.cardmanagement.exceptions.InsufficientFundsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CardTest {
    private static final String PAN = "4000001234567899";
    private static final String RRN = "612312345678";
    private static final BigDecimal BALANCE = BigDecimal.valueOf(500);

    @ParameterizedTest(name = "daily={0}, monthly={1}")
    @CsvSource({"601, 600", "-1, 600", "0, -1"})
    void shouldRejectUpdateWhenLimitsAreInconsistent(BigDecimal daily, BigDecimal monthly) {
        // Arrange
        var card = cardWithStatus(CardStatus.ACTIVE);

        // Act & Assert
        assertThrows(IllegalArgumentException.class, () -> card.withData(CardStatus.ACTIVE, daily, monthly, BALANCE));
    }

    @ParameterizedTest(name = "daily and monthly limit={0}")
    @ValueSource(longs = {0, 600})
    void shouldAcceptUpdateWhenDailyLimitEqualsMonthlyLimit(long limitValue) {
        // Arrange
        var card = cardWithStatus(CardStatus.ACTIVE);
        var limit = BigDecimal.valueOf(limitValue);

        // Act
        var updated = card.withData(CardStatus.ACTIVE, limit, limit, BALANCE);

        // Assert
        assertThat(updated.dailyLimit()).isEqualByComparingTo(limit);
        assertThat(updated.monthlyLimit()).isEqualByComparingTo(limit);
        assertThat(updated.availableBalance()).isEqualByComparingTo(BALANCE);
    }

    @ParameterizedTest(name = "status={0}")
    @EnumSource(value = CardStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "ACTIVE")
    void shouldPreventReservationWhenCardIsNotActive(CardStatus status) {
        // Arrange
        var card = cardWithStatus(status);

        // Act & Assert
        assertThrows(IllegalStateException.class, () -> card.startReservation(BigDecimal.ONE, RRN));
    }

    @Test
    void shouldRejectReservationWhenAmountExceedsBalance() {
        // Arrange
        var card = cardWithStatus(CardStatus.ACTIVE);
        var amount = BigDecimal.valueOf(501);

        // Act & Assert
        assertThrows(InsufficientFundsException.class, () -> card.startReservation(amount, RRN));
    }

    @Test
    void shouldAllowReservationWhenAmountEqualsBalance() {
        // Arrange
        var card = cardWithStatus(CardStatus.ACTIVE);

        // Act
        var reservation = card.startReservation(BALANCE, RRN);

        // Assert
        assertThat(reservation.pan()).isEqualTo(PAN);
        assertThat(reservation.rrn()).isEqualTo(RRN);
        assertThat(reservation.reservationAmount()).isEqualByComparingTo(BALANCE);
        assertThat(reservation.status()).isEqualTo(ReservationStatus.RESERVED);
    }

    @Test
    void shouldDeductReservedAmountWhenApplyingReservation() {
        // Arrange
        var card = cardWithStatus(CardStatus.ACTIVE);
        var amount = BigDecimal.valueOf(125);
        var reservation = new Reservation(PAN, amount, RRN);
        var expectedBalance = BigDecimal.valueOf(375);

        // Act
        var updated = card.withReservation(reservation);

        // Assert
        assertThat(updated.availableBalance()).isEqualByComparingTo(expectedBalance);
    }

    @Test
    void shouldRestoreFundsWhenReservationIsReversed() {
        // Arrange
        var card = cardWithStatus(CardStatus.ACTIVE);
        var amount = BigDecimal.valueOf(125);
        var rollback = new Reservation(PAN, amount, RRN).startRollback(amount);
        var expectedBalance = BigDecimal.valueOf(625);

        // Act
        var updated = card.withRollback(rollback);

        // Assert
        assertThat(updated.availableBalance()).isEqualByComparingTo(expectedBalance);
    }

    @Test
    void shouldRejectReservationWhenItBelongsToAnotherCard() {
        // Arrange
        var card = cardWithStatus(CardStatus.ACTIVE);
        var other = new Reservation("5000001234567899", BigDecimal.TEN, RRN);

        // Act & Assert
        assertThrows(IllegalArgumentException.class, () -> card.withReservation(other));
    }

    @Test
    void shouldRejectRefundWhenItBelongsToAnotherCard() {
        // Arrange
        var card = cardWithStatus(CardStatus.ACTIVE);
        var other = new Reservation("5000001234567899", BigDecimal.TEN, RRN).startRollback(BigDecimal.TEN);

        // Act & Assert
        assertThrows(IllegalArgumentException.class, () -> card.withRollback(other));
    }

    private static Card cardWithStatus(CardStatus status) {
        return new Card(new UUID(0, 1), PAN, "400000", "IVAN IVANOV", YearMonth.of(2030, 12),
                status, "643", BigDecimal.valueOf(800), BigDecimal.valueOf(2400), BALANCE, "ISS001", Instant.EPOCH);
    }
}
