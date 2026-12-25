package com.example.SKALA_Mini_Project_1.modules.events.cleanup;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import static org.assertj.core.api.Assertions.assertThat;

/** 실제 PostgreSQL의 logical replication slot으로, 전달이 확인된 행만 삭제되는지 검증한다. */
@Testcontainers
@Tag("seat-integration")
class OutboxCleanupIntegrationTest {

    private static final String SLOT = "outbox_cleanup_test_slot";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withCommand("postgres", "-c", "wal_level=logical")
            .withCopyFileToContainer(MountableFile.forClasspathResource("seat-test/sql/01-schema.sql"),
                    "/docker-entrypoint-initdb.d/01-schema.sql");

    private JdbcTemplate jdbc;
    private OutboxCleanupService cleanup;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        jdbc.execute("TRUNCATE ticketing.ticketing_outbox");
        jdbc.queryForList("SELECT pg_create_logical_replication_slot(?, 'pgoutput')", SLOT);
        cleanup = new OutboxCleanupService(jdbc, SLOT, Duration.ofDays(7), 2);
    }

    @AfterEach
    void dropSlot() {
        jdbc.queryForList("SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE slot_name = ?", SLOT);
    }

    @Test
    void deletesOnlyExpiredRowsAfterTheSlotConfirmsThem() {
        insert(5, "8 days");
        insert(3, "6 days");

        assertThat(cleanup.cleanUp()).as("first run only records a checkpoint").isZero();
        confirmSlot();

        assertThat(cleanup.cleanUp()).as("all batches are deleted").isEqualTo(5);
        assertThat(rowCount()).isEqualTo(3);
    }

    @Test
    void keepsRowsWhileTheConnectorHasNotConfirmedThem() {
        insert(5, "8 days");
        cleanup.cleanUp();

        assertThat(cleanup.cleanUp()).isZero();
        assertThat(rowCount()).isEqualTo(5);

        confirmSlot();
        assertThat(cleanup.cleanUp()).as("resumes once the slot catches up").isEqualTo(5);
    }

    @Test
    void keepsRowsWhenTheSlotDoesNotExist() {
        insert(5, "8 days");
        cleanup.cleanUp();
        dropSlot();

        assertThat(cleanup.cleanUp()).isZero();
        assertThat(rowCount()).isEqualTo(5);
    }

    private void insert(int count, String age) {
        jdbc.update("""
                INSERT INTO ticketing.ticketing_outbox
                    (event_id, event_type, event_version, producer, aggregate_type, created_at, publish_status, retry_count)
                SELECT gen_random_uuid(), 'booking.confirmed', 'v1', 'ticketing-service', 'booking',
                       now() - ?::interval, 'PENDING', 0
                FROM generate_series(1, ?)
                """, age, count);
    }

    /** Debezium이 Kafka 전송을 마치고 slot 위치를 올리는 동작을 대신한다. */
    private void confirmSlot() {
        List<?> advanced = jdbc.queryForList(
                "SELECT pg_replication_slot_advance(?, pg_current_wal_lsn())::text", String.class, SLOT);
        assertThat(advanced).hasSize(1);
    }

    private long rowCount() {
        return jdbc.queryForObject("SELECT count(*) FROM ticketing.ticketing_outbox", Long.class);
    }
}
