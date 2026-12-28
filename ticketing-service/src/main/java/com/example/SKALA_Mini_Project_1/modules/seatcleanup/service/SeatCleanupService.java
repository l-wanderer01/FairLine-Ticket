package com.example.SKALA_Mini_Project_1.modules.seatcleanup.service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.SKALA_Mini_Project_1.global.redis.RedisLockRepository;
import com.example.SKALA_Mini_Project_1.global.redis.RedisLockRepository.SeatHold;
import com.example.SKALA_Mini_Project_1.modules.bookings.domain.Booking;
import com.example.SKALA_Mini_Project_1.modules.bookings.domain.BookingItem;
import com.example.SKALA_Mini_Project_1.modules.bookings.repository.BookingItemRepository;
import com.example.SKALA_Mini_Project_1.modules.bookings.repository.BookingRepository;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.domain.SeatCleanupStatus;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.domain.SeatCleanupTask;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.dto.SeatCleanupSummaryResponse;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.dto.SeatCleanupTaskResponse;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.repository.SeatCleanupTaskRepository;
import com.example.SKALA_Mini_Project_1.modules.seats.service.SeatSessionService;

/**
 * Removes the Redis holds and the seat screen session of an ended booking.
 *
 * <p>PostgreSQL and Redis do not share a transaction. The task is committed together with the booking, so the cleanup
 * is not lost if Redis fails or the process stops after the commit. It can run more than once, late or out of order:
 * it only removes the holds and the session whose tokens the booking recorded.
 */
@Service
public class SeatCleanupService {

    private static final Logger log = LoggerFactory.getLogger(SeatCleanupService.class);
    private static final int MAX_TASKS_PER_RUN = 1000;
    private static final int LAST_ERROR_MAX_LENGTH = 1000;

    private final SeatCleanupTaskRepository taskRepository;
    private final BookingRepository bookingRepository;
    private final BookingItemRepository bookingItemRepository;
    private final RedisLockRepository redisLockRepository;
    private final SeatSessionService seatSessionService;
    private final TransactionTemplate transaction;
    private final Duration initialBackoff;
    private final Duration maxBackoff;
    private final int maxAttempts;

    public SeatCleanupService(
            SeatCleanupTaskRepository taskRepository,
            BookingRepository bookingRepository,
            BookingItemRepository bookingItemRepository,
            RedisLockRepository redisLockRepository,
            SeatSessionService seatSessionService,
            PlatformTransactionManager transactionManager,
            @Value("${ticketing.seat-cleanup.retry.initial-backoff-ms:5000}") long initialBackoffMs,
            @Value("${ticketing.seat-cleanup.retry.max-backoff-ms:60000}") long maxBackoffMs,
            @Value("${ticketing.seat-cleanup.retry.max-attempts:10}") int maxAttempts
    ) {
        this.taskRepository = taskRepository;
        this.bookingRepository = bookingRepository;
        this.bookingItemRepository = bookingItemRepository;
        this.redisLockRepository = redisLockRepository;
        this.seatSessionService = seatSessionService;
        this.transaction = new TransactionTemplate(transactionManager);
        this.initialBackoff = Duration.ofMillis(initialBackoffMs);
        this.maxBackoff = Duration.ofMillis(maxBackoffMs);
        this.maxAttempts = maxAttempts;
    }

    /** Must be called in the transaction that ends the booking. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void request(Booking booking, Long concertId) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        SeatCleanupTask task = new SeatCleanupTask();
        task.setId(UUID.randomUUID());
        task.setBookingId(booking.getId());
        task.setStatus(SeatCleanupStatus.PENDING);
        task.setCreatedAt(now);
        task.setNextAttemptAt(now);
        taskRepository.save(task);

        CleanupTarget target = new CleanupTarget(
                booking, concertId, bookingItemRepository.findByBookingId(booking.getId()));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cleanUpImmediately(target);
            }
        });
    }

    /**
     * Frees the seat without waiting for the scheduler. The task stays: deleting it here would need a second database
     * connection while the finished transaction still holds the first. The scheduler repeats the cleanup, which then
     * changes nothing, and deletes the task.
     */
    private void cleanUpImmediately(CleanupTarget target) {
        try {
            cleanUp(target);
        } catch (RuntimeException e) {
            log.warn("Seat cleanup after commit failed and will be retried. bookingId={}, reason={}",
                    target.booking().getId(), e.getMessage());
        }
    }

    /** Stops at the first failure: while Redis is down, every further task would only wait for the timeout. */
    public void processDueTasks() {
        for (int i = 0; i < MAX_TASKS_PER_RUN; i++) {
            if (!Boolean.TRUE.equals(transaction.execute(status -> processNextDueTask()))) {
                return;
            }
        }
    }

    /** @return whether a task was completed */
    private boolean processNextDueTask() {
        SeatCleanupTask task = taskRepository.lockNextDue(OffsetDateTime.now(ZoneOffset.UTC)).orElse(null);
        if (task == null) {
            return false;
        }
        Optional<CleanupTarget> target = loadTarget(task.getBookingId());
        try {
            cleanUp(target.orElseThrow(() -> new IllegalStateException("The booking or its schedule does not exist")));
        } catch (RuntimeException e) {
            recordFailure(task, e);
            return false;
        }
        taskRepository.delete(task);
        return true;
    }

    private Optional<CleanupTarget> loadTarget(UUID bookingId) {
        return bookingRepository.findById(bookingId).flatMap(booking ->
                bookingRepository.findConcertIdByBookingId(bookingId).map(concertId ->
                        new CleanupTarget(booking, concertId, bookingItemRepository.findByBookingId(bookingId))));
    }

    private void cleanUp(CleanupTarget target) {
        Booking booking = target.booking();
        for (BookingItem item : target.items()) {
            redisLockRepository.releaseSeatHold(
                    target.concertId(),
                    booking.getScheduleId(),
                    item.getSeatId(),
                    new SeatHold(String.valueOf(booking.getUserId()), item.getHoldToken()));
        }
        seatSessionService.close(
                booking.getUserId(), target.concertId(), booking.getScheduleId(), booking.getSeatSessionId());
    }

    private void recordFailure(SeatCleanupTask task, RuntimeException e) {
        int attempts = task.getAttemptCount() + 1;
        task.setAttemptCount(attempts);
        task.setLastError(truncate(String.valueOf(e.getMessage())));
        if (attempts >= maxAttempts) {
            task.setStatus(SeatCleanupStatus.FAILED);
            log.error("Seat cleanup gave up after {} attempts. taskId={}, bookingId={}",
                    attempts, task.getId(), task.getBookingId(), e);
            return;
        }
        task.setNextAttemptAt(OffsetDateTime.now(ZoneOffset.UTC).plus(backoff(attempts)));
        log.warn("Seat cleanup failed. taskId={}, bookingId={}, attempt={}, nextAttemptAt={}, reason={}",
                task.getId(), task.getBookingId(), attempts, task.getNextAttemptAt(), e.getMessage());
    }

    /** Doubles with every attempt, up to the maximum. */
    private Duration backoff(int attempts) {
        Duration backoff = initialBackoff.multipliedBy(1L << Math.min(attempts - 1, 20));
        return backoff.compareTo(maxBackoff) > 0 ? maxBackoff : backoff;
    }

    @Transactional(readOnly = true)
    public SeatCleanupSummaryResponse getSummary() {
        return new SeatCleanupSummaryResponse(
                taskRepository.countByStatus(SeatCleanupStatus.PENDING),
                taskRepository.countByStatus(SeatCleanupStatus.FAILED),
                taskRepository.findFirstByStatusOrderByCreatedAtAsc(SeatCleanupStatus.PENDING)
                        .map(SeatCleanupTask::getCreatedAt)
                        .orElse(null));
    }

    @Transactional(readOnly = true)
    public List<SeatCleanupTaskResponse> getFailedTasks() {
        return taskRepository.findTop50ByStatusOrderByCreatedAtAsc(SeatCleanupStatus.FAILED).stream()
                .map(SeatCleanupTaskResponse::from)
                .toList();
    }

    @Transactional
    public SeatCleanupTaskResponse retryFailedTask(UUID taskId) {
        SeatCleanupTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("Seat cleanup task not found: " + taskId));
        if (task.getStatus() == SeatCleanupStatus.FAILED) {
            task.setStatus(SeatCleanupStatus.PENDING);
            task.setAttemptCount(0);
            task.setNextAttemptAt(OffsetDateTime.now(ZoneOffset.UTC));
        }
        return SeatCleanupTaskResponse.from(task);
    }

    private String truncate(String text) {
        return text.length() <= LAST_ERROR_MAX_LENGTH ? text : text.substring(0, LAST_ERROR_MAX_LENGTH);
    }

    private record CleanupTarget(Booking booking, Long concertId, List<BookingItem> items) {
    }
}
