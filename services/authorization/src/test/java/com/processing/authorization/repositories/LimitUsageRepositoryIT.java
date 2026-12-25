package com.processing.authorization.repositories;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitUsageRepositoryIT {

    private static final LocalDate DAY = LocalDate.of(2026, 3, 10);
    private static final BigDecimal DAILY_LIMIT = BigDecimal.valueOf(100);
    private static final BigDecimal MONTHLY_LIMIT = BigDecimal.valueOf(150);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    LimitUsageRepository repository;

    private final String pan = "400000" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);

    @BeforeEach
    void clearUsage() {
        jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
    }

    @Test
    void firstPurchaseCreatesUsage() {
        assertThat(spend(DAY, 75)).isOne();

        assertSingleDay(75);
    }

    @Test
    void addsToSameRowUpToDailyLimit() {
        assertThat(spend(DAY, 75)).isOne();

        assertThat(spend(DAY, 25)).isOne();

        assertSingleDay(100);
    }

    @Test
    void oneKopeckOverDailyLimitLeavesBothAmountsIntact() {
        assertThat(spend(DAY, 75)).isOne();
        var before = repository.findAll();

        assertThat(spend(DAY, 26)).isZero();

        assertThat(repository.findAll()).isEqualTo(before);
        assertSingleDay(75);
    }

    @Test
    void carriesMonthlyUsageAndRejectsExcessOnExistingAndNewDays() {
        assertThat(spend(DAY, 100)).isOne();
        LocalDate tomorrow = DAY.plusDays(1);
        assertThat(spend(tomorrow, 50)).isOne();
        var before = repository.findAll();

        assertThat(spend(tomorrow, 1)).isZero();
        assertThat(spend(tomorrow.plusDays(1), 1)).isZero();

        assertThat(repository.findAll()).containsExactlyInAnyOrderElementsOf(before);
        assertThat(before).hasSize(2).filteredOn(row -> row.getUsageDate().equals(tomorrow))
                .singleElement().satisfies(row -> {
                    assertThat(row.getDailyAmount()).isEqualByComparingTo("50");
                    assertThat(row.getMonthlyAmount()).isEqualByComparingTo("150");
                });
    }

    private int spend(LocalDate date, long amount) {
        return transaction.execute(status ->
                repository.upsertLimitUsage(pan, date, BigDecimal.valueOf(amount), DAILY_LIMIT, MONTHLY_LIMIT));
    }

    private void assertSingleDay(long amount) {
        assertThat(repository.findAll()).singleElement().satisfies(row -> {
            assertThat(row.getPan()).isEqualTo(pan);
            assertThat(row.getUsageDate()).isEqualTo(DAY);
            assertThat(row.getDailyAmount()).isEqualByComparingTo(BigDecimal.valueOf(amount));
            assertThat(row.getMonthlyAmount()).isEqualByComparingTo(BigDecimal.valueOf(amount));
        });
    }
}
