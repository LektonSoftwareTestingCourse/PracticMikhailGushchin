package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({CardRepositoryPersistenceAdapter.class, CardExpiryDateMapper.class, CardPersistenceMapperImpl.class})
class CardRepositoryIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    CardRepository repository;

    private final String pan = "400000" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);

    @BeforeEach
    void clearCards() {
        jdbc.execute("TRUNCATE cards RESTART IDENTITY CASCADE");
    }

    @Test
    void readsAllFieldsAfterCommit() {
        Card original = newActiveCard();

        repository.create(original);

        assertStored(original);
    }

    @Test
    void rejectsAnotherActiveCardWithoutChangingOriginal() {
        Card original = newActiveCard();
        repository.create(original);

        Card duplicate = newActiveCard();

        assertThatThrownBy(() -> repository.create(duplicate)).isInstanceOf(PanCollisionException.class);

        assertStored(original);
    }

    @Test
    void reusesPanWhileKeepingDeletedCard() {
        Card old = newActiveCard();
        repository.create(old);
        repository.update(old.deleted());

        Card replacement = newActiveCard();

        repository.create(replacement);

        assertStored(replacement);
        assertThat(jdbc.queryForObject("SELECT status FROM cards WHERE id = ? AND pan = ?",
                String.class, old.id(), pan)).isEqualTo("DELETED");
    }

    private void assertStored(Card expected) {
        transaction.executeWithoutResult(status -> assertThat(repository.findByPan(pan)).contains(expected));
    }

    private Card newActiveCard() {
        return new Card(UUID.randomUUID(), pan, "400000", "TEST HOLDER", YearMonth.of(2032, 8),
                CardStatus.ACTIVE, "643", BigDecimal.valueOf(15000), BigDecimal.valueOf(90000),
                BigDecimal.valueOf(23456), "ISS001", Instant.parse("2026-04-15T12:30:00Z"));
    }
}
