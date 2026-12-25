package com.example.SKALA_Mini_Project_1.modules.events.cleanup;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

/**
 * Debezium이 Kafka로 전달한 ticketing_outbox 행을 보존 기간이 지나면 삭제한다.
 * Outbox Event Router는 DELETE 이벤트를 걸러 내므로 삭제가 Kafka로 전파되지 않는다.
 *
 * <p>전달 여부는 replication slot의 confirmed_flush_lsn으로 판단한다. Debezium은 Kafka 전송과 오프셋 저장이
 * 끝난 위치까지만 이 값을 올린다. 한 실행에서 (현재 WAL 위치, 삭제 기준 시각)을 기억해 두고, 이후 실행에서 slot이
 * 그 위치를 지난 것을 확인하면 기준 시각 이전의 행을 삭제한다. 커넥터가 멈춰 있거나 slot이 없으면 삭제하지 않는다.
 */
@Service
@ConditionalOnProperty(name = "ticketing.outbox.cleanup.enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class OutboxCleanupService {

    private final JdbcTemplate jdbcTemplate;
    private final String slotName;
    private final Duration retention;
    private final int batchSize;

    private Checkpoint checkpoint;

    public OutboxCleanupService(
            JdbcTemplate jdbcTemplate,
            @Value("${ticketing.outbox.cleanup.slot-name:debezium_ticketing_slot}") String slotName,
            @Value("${ticketing.outbox.cleanup.retention:7d}") Duration retention,
            @Value("${ticketing.outbox.cleanup.batch-size:1000}") int batchSize
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.slotName = slotName;
        this.retention = retention;
        this.batchSize = batchSize;
    }

    /** @return 삭제한 행 수 */
    public synchronized int cleanUp() {
        int deleted = 0;
        if (checkpoint != null) {
            if (!isDelivered(checkpoint.walPosition())) {
                return 0;
            }
            deleted = deleteCreatedBefore(checkpoint.cutoff());
            log.info("Outbox cleanup deleted {} rows created before {}", deleted, checkpoint.cutoff());
        }
        checkpoint = new Checkpoint(
                jdbcTemplate.queryForObject("SELECT pg_current_wal_lsn()::text", String.class),
                OffsetDateTime.now(ZoneOffset.UTC).minus(retention));
        return deleted;
    }

    private boolean isDelivered(String walPosition) {
        List<Boolean> confirmed = jdbcTemplate.queryForList("""
                SELECT confirmed_flush_lsn >= ?::pg_lsn
                FROM pg_replication_slots
                WHERE slot_name = ? AND database = current_database()
                """, Boolean.class, walPosition, slotName);
        if (confirmed.isEmpty()) {
            log.warn("Outbox cleanup skipped: replication slot '{}' does not exist", slotName);
            return false;
        }
        if (!Boolean.TRUE.equals(confirmed.get(0))) {
            // Debezium은 다음 이벤트를 처리할 때 직전 위치를 확정하므로, 이벤트가 뜸하면 정상 상태에서도 여기에 온다.
            log.info("Outbox cleanup postponed: slot '{}' has not confirmed {}", slotName, walPosition);
            return false;
        }
        return true;
    }

    /** 긴 트랜잭션과 대량 잠금을 피하도록 batchSize씩 나눠 각각 커밋한다. */
    private int deleteCreatedBefore(OffsetDateTime cutoff) {
        int total = 0;
        int deleted;
        do {
            deleted = jdbcTemplate.update("""
                    DELETE FROM ticketing.ticketing_outbox
                    WHERE id IN (
                        SELECT id FROM ticketing.ticketing_outbox
                        WHERE created_at < ?
                        ORDER BY id
                        LIMIT ?
                    )
                    """, cutoff, batchSize);
            total += deleted;
        } while (deleted == batchSize);
        return total;
    }

    private record Checkpoint(String walPosition, OffsetDateTime cutoff) {
    }
}
