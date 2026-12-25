package com.processing.authorization.services;

import com.processing.authorization.client.BinLookupClient;
import com.processing.authorization.client.CardManagementClient;
import com.processing.authorization.events.AuthServiceAuthDeclineNoCardEvent;
import com.processing.authorization.events.AuthServiceAuthorizeEvent;
import com.processing.authorization.events.AuthServiceRollbackEvent;
import com.processing.authorization.events.AuthorizationEventNotifier;
import com.processing.authorization.exceptions.CardNotFoundException;
import com.processing.authorization.exceptions.InsufficientFundsException;
import com.processing.authorization.exceptions.RollbackConflictException;
import com.processing.authorization.repositories.LimitUsageRepository;
import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.authorization.RollbackRequest;
import com.processing.common.dto.cardmanagement.CardModel;
import com.processing.common.dto.cardmanagement.CardModelStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceImplTest {
    private static final String PAN = "4000001234567899";
    private static final Instant TRANSMISSION = Instant.parse("2026-03-31T23:59:59Z");
    private static final LocalDate DATE = LocalDate.of(2026, 3, 31);
    private static final YearMonth MONTH = YearMonth.from(DATE);
    private static final BigDecimal PAYMENT = BigDecimal.valueOf(100000);
    private static final BigDecimal DAILY = BigDecimal.valueOf(1000000);
    private static final BigDecimal MONTHLY = BigDecimal.valueOf(5000000);

    @Mock
    private LimitUsageRepository limits;

    @Mock
    private AuthorizationEventNotifier events;

    @Mock
    private BinLookupClient bins;

    @Mock
    private CardManagementClient cards;

    private AuthServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new AuthServiceImpl(limits, events, bins, cards);
    }

    @ParameterizedTest(name = "balance={0}, expiry={1}")
    @CsvSource({"100000, 2026-03", "200000, 2026-04"})
    void shouldApproveWhenBalanceAndExpiryAllowPayment(long balance, YearMonth expiry) {
        // Arrange
        var request = request(PAYMENT, "POS", "5411");
        givenPaymentCanBeApproved(expiry, balance);

        // Act
        var result = service.authorize(request, Instant.now());

        // Assert
        assertThat(result.status()).isEqualTo("APPROVED");
        assertThat(result.responseCode()).isEqualTo("00");
        assertThat(result.rrn()).matches("[0-9]{12}");
        assertThat(result.authCode()).matches("[A-Z0-9]{6}");
    }

    @Test
    void shouldReservePaymentWhenAuthorizationIsApproved() {
        // Arrange
        var request = request(PAYMENT, "POS", "5411");
        givenPaymentCanBeApproved(MONTH, 100000);

        // Act
        var result = service.authorize(request, Instant.now());

        // Assert
        verify(cards).reserve(PAYMENT, result.rrn(), PAN);
    }

    @Test
    void shouldNotifyAboutApprovalWhenAuthorizationIsApproved() {
        // Arrange
        var request = request(PAYMENT, "POS", "5411");
        givenPaymentCanBeApproved(MONTH, 100000);

        // Act
        service.authorize(request, Instant.now());

        // Assert
        verify(events).notify(new AuthServiceAuthorizeEvent(PAN));
    }

    @Test
    void shouldDeclineWithoutReservationWhenLimitUpdateIsRejected() {
        // Arrange
        var request = request(PAYMENT, "POS", "3501");
        givenCard(CardModelStatus.ACTIVE, MONTH, 100000);
        when(limits.upsertLimitUsage(PAN, DATE, PAYMENT, DAILY, MONTHLY)).thenReturn(0);

        // Act
        var result = service.authorize(request, Instant.now());

        // Assert
        assertThat(result.status()).isEqualTo("DECLINED");
        assertThat(result.responseCode()).isEqualTo("61");
        assertThat(result.declineReason()).isEqualTo("EXCEEDS_AMOUNT_LIMIT");
        verify(cards, never()).reserve(any(), any(), any());
    }

    @Test
    void shouldDeclineWithoutReservationWhenLimitStorageIsUnavailable() {
        // Arrange
        var request = request(PAYMENT, "POS", "5411");
        givenCard(CardModelStatus.ACTIVE, MONTH, 100000);
        when(limits.upsertLimitUsage(PAN, DATE, PAYMENT, DAILY, MONTHLY))
                .thenThrow(new DataAccessResourceFailureException("Database unavailable"));

        // Act
        var result = service.authorize(request, Instant.now());

        // Assert
        assertThat(result.status()).isEqualTo("DECLINED");
        assertThat(result.responseCode()).isEqualTo("96");
        assertThat(result.declineReason()).isEqualTo("DB_UNAVAILABLE");
        verify(cards, never()).reserve(any(), any(), any());
    }

    @Test
    void shouldReserveOnceWhenLimitUpdateSucceedsAfterConflict() {
        // Arrange
        var request = request(PAYMENT, "POS", "5411");
        givenCard(CardModelStatus.ACTIVE, MONTH, 100000);
        when(limits.upsertLimitUsage(PAN, DATE, PAYMENT, DAILY, MONTHLY))
                .thenThrow(new DuplicateKeyException("Concurrent insert"))
                .thenReturn(1);

        // Act
        var result = service.authorize(request, Instant.now());

        // Assert
        assertThat(result.status()).isEqualTo("APPROVED");
        assertThat(result.responseCode()).isEqualTo("00");
        verify(cards).reserve(PAYMENT, result.rrn(), PAN);
    }

    @ParameterizedTest(name = "amount={0}, balance={1}")
    @CsvSource({
            "501, 500, POS, 5411",
            "100000, 99999, ATM, 5812",
            "500001, 500000, POS, 5411"
    })
    void shouldDeclineWhenPaymentExceedsBalanceByOne(
            BigDecimal amount, long balance, String terminal, String mcc) {
        // Arrange
        var request = request(amount, terminal, mcc);
        givenCard(CardModelStatus.ACTIVE, MONTH, balance);

        // Act
        var result = service.authorize(request, Instant.now());

        // Assert
        assertThat(result.responseCode()).isEqualTo("51");
        assertDeclinedWithoutChangingLimitsOrFunds(result, "INSUFFICIENT_FUNDS");
    }

    @ParameterizedTest(name = "{0}, expiry offset={1} months")
    @CsvSource({
            "EXPIRED, 36, POS, 5812, 54, CARD_EXPIRED",
            "BLOCKED, 0, ATM, 5411, 05, CARD_BLOCKED",
            "INACTIVE, -1, ECOM, 5411, 05, CARD_INACTIVE",
            "ACTIVE, -1, ATM, 5732, 54, CARD_EXPIRED"
    })
    void shouldDeclineWhenStatusOrExpiryPreventsPayment(
            CardModelStatus status, int months, String terminal, String mcc, String code, String reason) {
        // Arrange
        var request = request(PAYMENT, terminal, mcc);
        givenCard(status, MONTH.plusMonths(months), 200000);

        // Act
        var result = service.authorize(request, Instant.now());

        // Assert
        assertThat(result.responseCode()).isEqualTo(code);
        assertDeclinedWithoutChangingLimitsOrFunds(result, reason);
    }

    @Test
    void shouldDeclineWhenCardIsMissing() {
        // Arrange
        var request = request(PAYMENT, "POS", "5411");
        when(cards.getCard(PAN)).thenThrow(new CardNotFoundException(PAN));

        // Act
        var result = service.authorize(request, Instant.now());

        // Assert
        assertThat(result.responseCode()).isEqualTo("14");
        assertDeclinedWithoutChangingLimitsOrFunds(result, "CARD_NOT_FOUND");
        verify(events).notify(new AuthServiceAuthDeclineNoCardEvent(PAN));
    }

    @Test
    void shouldDeclineWhenFundsRunOutDuringReservation() {
        // Arrange
        var request = request(PAYMENT, "POS", "5411");
        givenCard(CardModelStatus.ACTIVE, MONTH, 100000);
        when(limits.upsertLimitUsage(PAN, DATE, PAYMENT, DAILY, MONTHLY)).thenReturn(1);
        doThrow(new InsufficientFundsException(PAN)).when(cards).reserve(eq(PAYMENT), anyString(), eq(PAN));

        // Act
        var result = service.authorize(request, Instant.now());

        // Assert
        assertThat(result.status()).isEqualTo("DECLINED");
        assertThat(result.responseCode()).isEqualTo("51");
        assertThat(result.declineReason()).isEqualTo("INSUFFICIENT_FUNDS");
        verify(events, never()).notify(any(AuthServiceAuthorizeEvent.class));
    }

    @Test
    void shouldConfirmRollbackWhenCardServiceReturnsFunds() {
        // Arrange
        var request = new RollbackRequest("612312345678", PAN, PAYMENT);

        // Act
        var result = service.rollback(request, Instant.now());

        // Assert
        assertThat(result.status()).isEqualTo("APPROVED");
        assertThat(result.responseCode()).isEqualTo("00");
        assertThat(result.rrn()).isEqualTo(request.rrn());
    }

    @Test
    void shouldForwardRollbackWhenItIsRequested() {
        // Arrange
        var request = new RollbackRequest("612312345678", PAN, PAYMENT);

        // Act
        service.rollback(request, Instant.now());

        // Assert
        verify(cards).rollback(request);
    }

    @Test
    void shouldNotifyAboutRollbackWhenFundsAreReturned() {
        // Arrange
        var request = new RollbackRequest("612312345678", PAN, PAYMENT);

        // Act
        service.rollback(request, Instant.now());

        // Assert
        verify(events).notify(new AuthServiceRollbackEvent(PAN));
    }

    @Test
    void shouldDeclineRollbackWhenFundsWereAlreadyReturned() {
        // Arrange
        var request = new RollbackRequest("612312345678", PAN, PAYMENT);
        doThrow(new RollbackConflictException(request.rrn())).when(cards).rollback(request);

        // Act
        var result = service.rollback(request, Instant.now());

        // Assert
        assertThat(result.status()).isEqualTo("DECLINED");
        assertThat(result.responseCode()).isEqualTo("05");
        assertThat(result.declineReason()).isEqualTo("ALREADY_ROLLED_BACK");
        verify(events, never()).notify(any(AuthServiceRollbackEvent.class));
    }

    private void assertDeclinedWithoutChangingLimitsOrFunds(AuthorizationResponse result, String reason) {
        assertThat(result.status()).isEqualTo("DECLINED");
        assertThat(result.declineReason()).isEqualTo(reason);
        verify(limits, never()).upsertLimitUsage(any(), any(), any(), any(), any());
        verify(cards, never()).reserve(any(), any(), any());
    }

    private void givenPaymentCanBeApproved(YearMonth expiry, long balance) {
        givenCard(CardModelStatus.ACTIVE, expiry, balance);
        when(limits.upsertLimitUsage(PAN, DATE, PAYMENT, DAILY, MONTHLY)).thenReturn(1);
        when(limits.fetchRrnBlock()).thenReturn(42L);
    }

    private void givenCard(CardModelStatus status, YearMonth expiry, long balance) {
        var card = new CardModel(new UUID(0, 1), PAN, "400000", "IVAN IVANOV", expiry, status, "643",
                DAILY, MONTHLY, BigDecimal.valueOf(balance), "ISS001", Instant.EPOCH);
        when(cards.getCard(PAN)).thenReturn(card);
        when(bins.getIssuerId(PAN)).thenReturn(Optional.of("ISS001"));
    }

    private static AuthorizationRequest request(BigDecimal amount, String terminal, String mcc) {
        return new AuthorizationRequest("0100", "000123", PAN, "000000", amount, "643", TRANSMISSION,
                "TERM0001", terminal, "MERCH0000000001", mcc, "ACQ001", "ISS001");
    }
}
