package com.example.fairline.comparison;

import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Base of the PostgreSQL variants that detect conflicts instead of waiting for a lock: a conflicting hold
 * rolls back and the whole transaction runs again.
 *
 * <p>Releasing only lowers a user's hold count, so it needs no conflict detection. Queue and admission
 * operations still use the schedule row lock of {@link JdbcReservationStore}.
 */
abstract class JdbcRetryingReservationStore implements ReservationStore {
    private static final int MAX_ATTEMPTS = 100;

    protected final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final JdbcReservationStore scheduleLocked;
    private final LongAdder retries = new LongAdder();

    JdbcRetryingReservationStore(DataSource dataSource, int isolationLevel) {
        jdbc = new JdbcTemplate(dataSource);
        // Unlike DataSourceTransactionManager, this translates a serialization failure raised by COMMIT.
        transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
        transaction.setIsolationLevel(isolationLevel);
        transaction.setTimeout(30);
        scheduleLocked = new JdbcReservationStore(dataSource);
    }

    /** Number of rolled back and repeated transactions since this store was created. */
    public long retries() {
        return retries.sum();
    }

    protected <T> T retrying(Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transaction.execute(status -> action.get());
            } catch (ConcurrencyFailureException conflict) {
                if (attempt == MAX_ATTEMPTS) throw conflict;
                retries.increment();
            }
        }
    }

    protected long activeHolds(long concert, long schedule, String user) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM comparison_hold WHERE concert_id=? AND schedule_id=?
                AND user_id=? AND expires_at>clock_timestamp()
                """, Long.class, concert, schedule, user);
    }

    protected boolean takeSeat(long concert, long schedule, long seat, String user) {
        return jdbc.update("""
                INSERT INTO comparison_hold(concert_id,schedule_id,seat_id,user_id,expires_at)
                VALUES (?,?,?,?,clock_timestamp()+INTERVAL '5 minutes')
                ON CONFLICT(concert_id,schedule_id,seat_id) DO UPDATE
                SET user_id=EXCLUDED.user_id, expires_at=EXCLUDED.expires_at
                WHERE comparison_hold.expires_at<=clock_timestamp()
                """, concert, schedule, seat, user) == 1;
    }

    protected static OptimisticLockingFailureException versionChanged() {
        return new OptimisticLockingFailureException("user hold version changed");
    }

    @Override
    public String owner(long concert, long schedule, long seat) {
        return scheduleLocked.owner(concert, schedule, seat);
    }

    @Override
    public boolean release(long concert, long schedule, long seat, String user) {
        return retrying(() -> jdbc.update("""
                DELETE FROM comparison_hold WHERE concert_id=? AND schedule_id=? AND seat_id=?
                AND user_id=? AND expires_at>clock_timestamp()
                """, concert, schedule, seat, user) == 1);
    }

    @Override
    public int releaseAll(long concert, long schedule, String user) {
        return retrying(() -> jdbc.update("""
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
