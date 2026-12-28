package com.example.fairline.comparison;

import javax.sql.DataSource;
import org.springframework.transaction.TransactionDefinition;

/**
 * PostgreSQL seat holds without explicit locks. SERIALIZABLE aborts one of two transactions whose
 * count-then-insert would break the four-seat limit (SQLSTATE 40001), and the aborted one is retried.
 */
public final class JdbcSerializableReservationStore extends JdbcRetryingReservationStore {
    public JdbcSerializableReservationStore(DataSource dataSource) {
        super(dataSource, TransactionDefinition.ISOLATION_SERIALIZABLE);
    }

    @Override
    public HoldResult hold(long concert, long schedule, long seat, String user) {
        return retrying(() -> {
            if (activeHolds(concert, schedule, user) >= 4) return HoldResult.LIMIT_EXCEEDED;
            return takeSeat(concert, schedule, seat, user) ? HoldResult.HELD : HoldResult.ALREADY_HELD;
        });
    }
}
