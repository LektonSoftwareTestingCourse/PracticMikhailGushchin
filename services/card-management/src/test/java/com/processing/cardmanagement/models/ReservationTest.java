package com.processing.cardmanagement.models;

import com.processing.cardmanagement.exceptions.RollbackAlreadySatisfiedException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReservationTest {
    private static final BigDecimal AMOUNT = BigDecimal.valueOf(125);
    private final Reservation reservation = new Reservation("4000001234567899", AMOUNT, "612312345678");

    @Test
    void shouldLinkRefundToOriginalReservationWhenRollbackStarts() {
        // Act
        var refund = reservation.startRollback(AMOUNT);

        // Assert
        assertThat(refund.reservationId()).isEqualTo(reservation.id());
        assertThat(refund.rrn()).isEqualTo(reservation.rrn());
        assertThat(refund.pan()).isEqualTo(reservation.pan());
        assertThat(refund.rollbackAmount()).isEqualByComparingTo(AMOUNT);
    }

    @Test
    void shouldRejectSecondRefundWhenReservationWasRolledBack() {
        // Arrange
        var refunded = reservation.rolledBack(reservation.startRollback(AMOUNT));

        // Act & Assert
        assertThrows(RollbackAlreadySatisfiedException.class, () -> refunded.startRollback(AMOUNT));
    }

    @Test
    void shouldRejectRefundWhenItReferencesAnotherReservation() {
        // Arrange
        var other = new Reservation(reservation.pan(), AMOUNT, "612312345679");
        var refund = other.startRollback(AMOUNT);

        // Act & Assert
        assertThrows(IllegalArgumentException.class, () -> reservation.rolledBack(refund));
    }
}
