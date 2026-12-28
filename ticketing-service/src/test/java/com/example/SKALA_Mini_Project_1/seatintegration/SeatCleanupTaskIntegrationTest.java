package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.global.redis.RedisLockRepository;
import com.example.SKALA_Mini_Project_1.modules.bookings.repository.BookingRepository;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.service.SeatCleanupService;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/** Issue #27: the cleanup task and its retries. The scheduler is off, so each test decides when the tasks run. */
class SeatCleanupTaskIntegrationTest extends BookingCleanupScope {
    @MockitoSpyBean RedisLockRepository failingLocks;
    @Autowired SeatCleanupService cleanups;
    @Autowired BookingRepository bookingRepository;
    @Autowired TransactionTemplate transaction;

    @Test
    void rolledBackBookingEndLeavesNoTaskAndNoCleanup() throws Exception {
        enter(101);
        UUID booking = holdAndBook401(101);

        transaction.executeWithoutResult(status -> {
            end(booking, "cancel");
            status.setRollbackOnly();
        });
        cleanups.processDueTasks();

        assertThat(tasks()).isZero();
        assertThat(owner(401)).isEqualTo("101");
        assertThat(hasAccess(101)).isTrue();
        assertThat(active()).isEqualTo("1");
    }

    @Test
    void taskCannotBeRequestedOutsideTheTransactionOfTheBooking() throws Exception {
        UUID booking = holdAndBook401(101);
        assertThatThrownBy(() -> cleanups.request(bookingRepository.findById(booking).orElseThrow(), 201L))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    /** The process stops after the commit: only the committed task is left of the cleanup. */
    @Test
    void stopBetweenCommitAndCleanupIsRecoveredFromTheTask() throws Exception {
        enter(101);
        enter(102);
        UUID booking = holdAndBook401(101);
        failCleanup();
        end(booking, "confirm");
        restoreCleanup();
        assertThat(owner(401)).isEqualTo("101");
        assertThat(tasks()).isEqualTo(1);

        cleanups.processDueTasks();

        assertThat(owner(401)).isNull();
        assertThat(hasAccess(101)).isFalse();
        assertThat(active()).isEqualTo("1");
        assertThat(tasks()).isZero();
    }

    /** The process stops after the cleanup and before the task is deleted: the cleanup runs again, late. */
    @Test
    void repeatedCleanupKeepsTheNewHoldAndSession() throws Exception {
        enter(101);
        enter(102);
        end(holdAndBook401(101), "expire");
        assertThat(owner(401)).as("already cleaned up after the commit").isNull();
        assertThat(active()).isEqualTo("1");
        assertThat(tasks()).isEqualTo(1);
        enter(101);
        holdAndBook401(101);

        cleanups.processDueTasks();

        assertThat(owner(401)).isEqualTo("101");
        assertThat(redis.opsForSet().members(holds(101))).containsExactly("401");
        assertThat(hasAccess(101)).isTrue();
        assertThat(active()).isEqualTo("2");
        assertThat(tasks()).isZero();
    }

    @Test
    void concurrentWorkersDecrementActiveOnce() throws Exception {
        enter(101);
        enter(102);
        UUID booking = holdAndBook401(101);
        failCleanup();
        end(booking, "cancel");
        restoreCleanup();

        concurrent(4, index -> {
            cleanups.processDueTasks();
            return null;
        });

        assertThat(active()).isEqualTo("1");
        assertThat(tasks()).isZero();
    }

    @Test
    void failuresBackOffThenWaitForAnOperator() throws Exception {
        UUID booking = holdAndBook401(101);
        failCleanup();
        end(booking, "cancel");

        int[] expectedWaitSeconds = {5, 10, 20, 40, 60, 60, 60, 60, 60};
        for (int attempt = 1; attempt <= 9; attempt++) {
            cleanups.processDueTasks();
            cleanups.processDueTasks(); // not due yet: must not count as an attempt
            assertThat(jdbc.queryForObject("select attempt_count from ticketing.seat_cleanup_tasks", Integer.class))
                    .isEqualTo(attempt);
            Double wait = jdbc.queryForObject("select extract(epoch from next_attempt_at - now())::float8 "
                    + "from ticketing.seat_cleanup_tasks", Double.class);
            assertThat(wait).isBetween(expectedWaitSeconds[attempt - 1] - 3.0, (double) expectedWaitSeconds[attempt - 1]);
            jdbc.update("update ticketing.seat_cleanup_tasks set next_attempt_at = now()");
        }
        assertThat(cleanups.getSummary().pendingCount()).isEqualTo(1);
        assertThat(cleanups.getSummary().oldestPendingCreatedAt()).isNotNull();

        cleanups.processDueTasks();

        assertThat(cleanups.getSummary().pendingCount()).isZero();
        assertThat(cleanups.getSummary().failedCount()).isEqualTo(1);
        var failed = cleanups.getFailedTasks().getFirst();
        assertThat(failed.bookingId()).isEqualTo(booking);
        assertThat(failed.lastError()).contains("injected");

        restoreCleanup();
        cleanups.processDueTasks();
        assertThat(owner(401)).as("a failed task is not retried automatically").isEqualTo("101");
        cleanups.retryFailedTask(failed.taskId());
        cleanups.processDueTasks();
        assertThat(owner(401)).isNull();
        assertThat(tasks()).isZero();
    }

    @Test
    void lateConfirmationOfAnExpiredBookingEndsItsSession() throws Exception {
        enter(101);
        enter(102);
        UUID booking = holdAndBook401(101);
        jdbc.update("update ticketing.bookings set expires_at = now() - interval '1 second' where id = ?", booking);

        end(booking, "confirm");

        assertThat(jdbc.queryForObject("select status from ticketing.bookings where id=?", String.class, booking))
                .isEqualTo("CANCELED");
        assertThat(owner(401)).isNull();
        assertThat(hasAccess(101)).isFalse();
        assertThat(active()).isEqualTo("1");
    }

    /** Deployment: a hold written by the previous version has no token. */
    @Test
    void holdWithoutTokenIsReleasedOnlyByABookingWithoutToken() throws Exception {
        redis.opsForValue().set(key(401), "101", Duration.ofMinutes(5));
        redis.opsForSet().add(holds(101), "401");
        UUID booking = book401(101);
        assertThat(jdbc.queryForObject("select hold_token from ticketing.booking_items where booking_id=?",
                String.class, booking)).isNull();

        end(booking, "cancel");
        assertThat(owner(401)).isNull();

        seats.reserveSeatTemporary(301L, 401L, 101L);
        cleanups.processDueTasks();
        assertThat(owner(401)).isEqualTo("101");
    }

    private long tasks() {
        return jdbc.queryForObject("select count(*) from ticketing.seat_cleanup_tasks", Long.class);
    }

    private void failCleanup() {
        doThrow(new QueryTimeoutException("injected")).when(failingLocks).releaseSeatHold(any(), any(), any(), any());
    }

    private void restoreCleanup() {
        doCallRealMethod().when(failingLocks).releaseSeatHold(any(), any(), any(), any());
    }
}
