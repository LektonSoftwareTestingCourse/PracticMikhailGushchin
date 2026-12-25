package com.processing.service;

import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.authorization.RollbackResponse;
import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.exception.AuthorizationException;
import com.processing.exception.UnknownBinException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteServiceTest {
    private static final String PAN = "4000001234567899";
    private static final String STAN = "000123";
    private static final String RRN = "612312345678";
    private static final String ISSUER = "ISS001";

    @Mock
    private RoutingService routing;

    @Mock
    private AuthorizationClient authorization;

    @Mock
    private AcquiringFeeClient fees;

    @Mock
    private LoggerClient logger;

    private RouteService service;

    @BeforeEach
    void setUp() {
        service = new RouteService(routing, authorization, fees, logger);
    }

    @Test
    void shouldDeclineWithoutAuthorizationWhenBinIsUnknown() {
        // Arrange
        var request = request("9999991234567899");
        when(routing.getIssuerIdByPan(request.pan())).thenThrow(new UnknownBinException("999999"));
        when(logger.log(any())).thenReturn(true);

        // Act
        var result = service.route(request);

        // Assert
        assertThat(result.status()).isEqualTo("DECLINED");
        assertThat(result.responseCode()).isEqualTo("14");
        verify(authorization, never()).authorize(any());
    }

    @Test
    void shouldPublishDeclinedTransactionWhenBinIsUnknown() {
        // Arrange
        var request = request("9999991234567899");
        when(routing.getIssuerIdByPan(request.pan())).thenThrow(new UnknownBinException("999999"));
        when(logger.log(any())).thenReturn(true);

        // Act
        service.route(request);

        // Assert
        var transaction = publishedTransaction();
        assertThat(transaction.stan()).isEqualTo(STAN);
        assertThat(transaction.status()).isEqualTo(TransactionStatus.DECLINED);
        assertThat(transaction.declineReason()).isEqualTo("CARD_NOT_FOUND");
    }

    @Test
    void shouldReturnApprovalWithoutRollbackWhenLoggerConfirms() {
        // Arrange
        var request = request(PAN);
        givenApprovedRoute(request);

        // Act
        var result = service.route(request);

        // Assert
        assertThat(result).isEqualTo(approved());
        verify(authorization, never()).rollback(any(), any());
    }

    @Test
    void shouldPublishApprovedTransactionWhenLoggerConfirms() {
        // Arrange
        var request = request(PAN);
        givenApprovedRoute(request);

        // Act
        service.route(request);

        // Assert
        var transaction = publishedTransaction();
        assertThat(transaction.status()).isEqualTo(TransactionStatus.APPROVED);
        assertThat(transaction.mti()).isEqualTo("0100");
        assertThat(transaction.stan()).isEqualTo(STAN);
        assertThat(transaction.amount()).isEqualByComparingTo(request.amount());
        assertThat(transaction.rrn()).isEqualTo(RRN);
        assertThat(transaction.issuerId()).isEqualTo(ISSUER);
        assertThat(transaction.acquiringFee()).isEqualByComparingTo(BigDecimal.TEN);
    }

    @ParameterizedTest(name = "rollback decision={0}")
    @MethodSource("rollbackResults")
    void shouldReverseApprovalAndReturnSystemErrorWhenPublishFails(RollbackResponse rollback) {
        // Arrange
        var request = request(PAN);
        var routed = request.withIssuerId(ISSUER);
        when(routing.getIssuerIdByPan(PAN)).thenReturn(ISSUER);
        when(authorization.authorize(routed)).thenReturn(approved());
        when(logger.log(any())).thenReturn(false);
        when(authorization.rollback(routed, RRN)).thenReturn(rollback);

        // Act
        var result = service.route(request);

        // Assert
        verify(authorization).rollback(routed, RRN);
        assertThat(result.status()).isEqualTo("DECLINED");
        assertThat(result.responseCode()).isEqualTo("96");
        assertThat(result.stan()).isEqualTo(STAN);
    }

    @Test
    void shouldKeepDeclineWithoutRollbackWhenPublishFails() {
        // Arrange
        var request = request(PAN);
        var decline = new AuthorizationResponse("0110", STAN, null, null, "51",
                "DECLINED", "INSUFFICIENT_FUNDS", null);
        when(routing.getIssuerIdByPan(PAN)).thenReturn(ISSUER);
        when(authorization.authorize(request.withIssuerId(ISSUER))).thenReturn(decline);
        when(logger.log(any())).thenReturn(false);

        // Act
        var result = service.route(request);

        // Assert
        assertThat(result).isEqualTo(decline);
        verify(authorization, never()).rollback(any(), any());
    }

    @Test
    void shouldPublishZeroProcessingTimeWhenAuthorizationOmitsIt() {
        // Arrange
        var request = request(PAN);
        var decline = new AuthorizationResponse("0110", STAN, null, null, "51",
                "DECLINED", "INSUFFICIENT_FUNDS", null);
        when(routing.getIssuerIdByPan(PAN)).thenReturn(ISSUER);
        when(authorization.authorize(request.withIssuerId(ISSUER))).thenReturn(decline);
        when(logger.log(any())).thenReturn(true);

        // Act
        service.route(request);

        // Assert
        assertThat(publishedTransaction().processingTimeMs()).isZero();
    }

    @Test
    void shouldReportDeclineWhenAuthorizationIsUnavailable() {
        // Arrange
        var request = request(PAN);
        when(routing.getIssuerIdByPan(PAN)).thenReturn(ISSUER);
        when(authorization.authorize(request.withIssuerId(ISSUER)))
                .thenThrow(new AuthorizationException(STAN, 3, "timeout"));
        when(logger.log(any())).thenReturn(true);

        // Act
        var result = service.route(request);

        // Assert
        assertThat(result.status()).isEqualTo("DECLINED");
        assertThat(result.responseCode()).isEqualTo("05");
        assertThat(publishedTransaction().status()).isEqualTo(TransactionStatus.DECLINED);
        verify(authorization, never()).rollback(any(), any());
    }

    private void givenApprovedRoute(AuthorizationRequest request) {
        when(routing.getIssuerIdByPan(PAN)).thenReturn(ISSUER);
        when(authorization.authorize(request.withIssuerId(ISSUER))).thenReturn(approved());
        when(fees.fetchAcquiringFee(request.transmissionDateTime(), STAN, PAN, request.terminalId(),
                request.amount())).thenReturn(BigDecimal.TEN);
        when(logger.log(any())).thenReturn(true);
    }

    private TransactionRequest publishedTransaction() {
        var transaction = ArgumentCaptor.forClass(TransactionRequest.class);
        verify(logger).log(transaction.capture());
        return transaction.getValue();
    }

    private static Stream<RollbackResponse> rollbackResults() {
        return Stream.of(new RollbackResponse(RRN, "00", "APPROVED", null, 5),
                new RollbackResponse(RRN, "14", "DECLINED", "TRANSACTION_NOT_FOUND", 5), null);
    }

    private static AuthorizationResponse approved() {
        return new AuthorizationResponse("0110", STAN, RRN, "ABC123", "00", "APPROVED", null, 12);
    }

    private static AuthorizationRequest request(String pan) {
        return new AuthorizationRequest("0100", STAN, pan, "000000", BigDecimal.valueOf(500), "643",
                Instant.parse("2026-03-31T12:00:00Z"), "TERM0001", "POS", "MERCH0000000001",
                "5411", "ACQ001", null);
    }
}
