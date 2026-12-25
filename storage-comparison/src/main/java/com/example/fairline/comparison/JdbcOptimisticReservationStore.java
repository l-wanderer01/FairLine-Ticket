package com.example.fairline.comparison;

import javax.sql.DataSource;
import org.springframework.transaction.TransactionDefinition;

/**
 * PostgreSQL seat holds guarded by a version number per (concert, schedule, user).
 *
 * <p>A hold reads the version, counts the user's seats, takes the seat and then increments the version only if
 * it is still the one it read. A concurrent hold of the same user changes the version, so the later one rolls
 * back, including its seat, and is retried.
 */
public final class JdbcOptimisticReservationStore extends JdbcRetryingReservationStore {
    public JdbcOptimisticReservationStore(DataSource dataSource) {
        super(dataSource, TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override
    public HoldResult hold(long concert, long schedule, long seat, String user) {
        return retrying(() -> {
            long version = version(concert, schedule, user);
            if (activeHolds(concert, schedule, user) >= 4) return HoldResult.LIMIT_EXCEEDED;
            if (!takeSeat(concert, schedule, seat, user)) return HoldResult.ALREADY_HELD;
            int updated = jdbc.update("""
                    UPDATE comparison_user_version SET version=version+1
                    WHERE concert_id=? AND schedule_id=? AND user_id=? AND version=?
                    """, concert, schedule, user, version);
            if (updated == 0) throw versionChanged();
            return HoldResult.HELD;
        });
    }

    private long version(long concert, long schedule, String user) {
        String select = "SELECT version FROM comparison_user_version WHERE concert_id=? AND schedule_id=? AND user_id=?";
        var versions = jdbc.queryForList(select, Long.class, concert, schedule, user);
        if (!versions.isEmpty()) return versions.getFirst();
        jdbc.update("INSERT INTO comparison_user_version(concert_id,schedule_id,user_id) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                concert, schedule, user);
        return jdbc.queryForObject(select, Long.class, concert, schedule, user);
    }
}
