package com.example.fairline.comparison;

import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PostgreSQL seat holds serialized per (concert, schedule, user) instead of per schedule.
 *
 * <p>The seat primary key and the expiry-conditional UPSERT already decide the owner of one seat atomically.
 * Only the per-user four-seat limit needs a check-then-act guard, so a transaction-level advisory lock on the
 * user scope replaces the schedule row lock. Different users of the same schedule no longer wait for each other.
 * Queue and admission operations still use the schedule row lock of {@link JdbcReservationStore}.
 */
public final class JdbcUserLockReservationStore implements ReservationStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final JdbcReservationStore scheduleLocked;

    public JdbcUserLockReservationStore(DataSource dataSource) {
        jdbc = new JdbcTemplate(dataSource);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(30);
        scheduleLocked = new JdbcReservationStore(dataSource);
    }

    private <T> T userLocked(long concert, long schedule, String user, Supplier<T> action) {
        return transaction.execute(status -> {
            // A hash collision only adds waiting between two users; it cannot break the limit.
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
                    concert + ":" + schedule + ":" + user);
            return action.get();
        });
    }

    @Override
    public HoldResult hold(long concert, long schedule, long seat, String user) {
        return userLocked(concert, schedule, user, () -> {
            long count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM comparison_hold WHERE concert_id=? AND schedule_id=?
                    AND user_id=? AND expires_at>clock_timestamp()
                    """, Long.class, concert, schedule, user);
            if (count >= 4) return HoldResult.LIMIT_EXCEEDED;
            // Concurrent UPSERTs on one seat wait on the row and re-check the WHERE clause, so only one wins.
            int changed = jdbc.update("""
                    INSERT INTO comparison_hold(concert_id,schedule_id,seat_id,user_id,expires_at)
                    VALUES (?,?,?,?,clock_timestamp()+INTERVAL '5 minutes')
                    ON CONFLICT(concert_id,schedule_id,seat_id) DO UPDATE
                    SET user_id=EXCLUDED.user_id, expires_at=EXCLUDED.expires_at
                    WHERE comparison_hold.expires_at<=clock_timestamp()
                    """, concert, schedule, seat, user);
            return changed == 1 ? HoldResult.HELD : HoldResult.ALREADY_HELD;
        });
    }

    @Override
    public String owner(long concert, long schedule, long seat) {
        return scheduleLocked.owner(concert, schedule, seat);
    }

    @Override
    public boolean release(long concert, long schedule, long seat, String user) {
        return userLocked(concert, schedule, user, () -> jdbc.update("""
                DELETE FROM comparison_hold WHERE concert_id=? AND schedule_id=? AND seat_id=?
                AND user_id=? AND expires_at>clock_timestamp()
                """, concert, schedule, seat, user) == 1);
    }

    @Override
    public int releaseAll(long concert, long schedule, String user) {
        return userLocked(concert, schedule, user, () -> jdbc.update("""
                DELETE FROM comparison_hold WHERE concert_id=? AND schedule_id=?
                AND user_id=? AND expires_at>clock_timestamp()
                """, concert, schedule, user));
    }

    @Override
    public void enter(long concert, long schedule, String user, long score) {
        scheduleLocked.enter(concert, schedule, user, score);
    }

    @Override
    public Long rank(long concert, long schedule, String user) {
        return scheduleLocked.rank(concert, schedule, user);
    }

    @Override
    public boolean leaveQueue(long concert, long schedule, String user) {
        return scheduleLocked.leaveQueue(concert, schedule, user);
    }

    @Override
    public String admit(long concert, long schedule, String user, int capacity) {
        return scheduleLocked.admit(concert, schedule, user, capacity);
    }

    @Override
    public String consume(String token) {
        return scheduleLocked.consume(token);
    }

    @Override
    public long active(long concert, long schedule) {
        return scheduleLocked.active(concert, schedule);
    }

    @Override
    public long decrementActive(long concert, long schedule) {
        return scheduleLocked.decrementActive(concert, schedule);
    }
}
