package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.modules.bookings.dto.CreateBookingRequest;
import com.example.SKALA_Mini_Project_1.modules.bookings.service.BookingService;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingCancelRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.dto.InternalBookingConfirmRequest;
import com.example.SKALA_Mini_Project_1.modules.finalization.service.TicketingFinalizationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisStringCommands.SetOption;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.types.Expiration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cost of the seat row lock taken by {@code BookingService.createBooking} (PR #30) and its interaction with
 * confirmation and cancellation. Not a regression gate: run it with {@code :ticketing-service:seatRowLockBenchmark}.
 *
 * <p>"Lock off" runs the same service with only the {@code SELECT ... FOR UPDATE} call skipped, which is the code
 * before PR #30. Calls go to the service beans, so HTTP and authentication are not included.
 */
@Tag("seat-benchmark")
@Import(SeatRowLockBenchmarkTest.ProbeConfiguration.class)
class SeatRowLockBenchmarkTest extends SeatIntegrationSupport {
    private static final int SECONDS = Integer.parseInt(env("SEAT_LOCK_BENCH_SECONDS", "10"));
    private static final int REPEATS = Integer.parseInt(env("SEAT_LOCK_BENCH_REPEATS", "3"));
    private static final int ROUNDS = Integer.parseInt(env("SEAT_LOCK_BENCH_ROUNDS", "100"));
    /** Fewer rounds than above: PostgreSQL looks for a deadlock only after a one-second wait. */
    private static final int FINALIZE_ROUNDS = Integer.parseInt(env("SEAT_LOCK_BENCH_FINALIZE_ROUNDS", "50"));
    /** Below the service's connection pool size (30), so the results do not include waiting for a connection. */
    private static final int WORKERS = 24;
    private static final int USERS = 20_000;
    private static final long FIRST_USER = 100_001;

    @Autowired BookingService bookings;
    @Autowired TicketingFinalizationService finalizations;
    @Autowired ObjectMapper mapper;
    @Autowired SeatLockProbe probe;

    private long nextSeat = 1_000_000;

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** kind: create, confirm or cancel. outcome: created, rejected, deadlock, error, or a finalization outcome. */
    record Call(String kind, String outcome, long nanos) {}

    @Test
    void seatRowLockCostUnderDuplicateBookings() throws Exception {
        var rows = new ArrayList<String>();
        rows.add("scenario,seat_lock,workers,run,requests,created,rejected,errors,seconds,requests_per_second,"
                + "mean_ms,p50_ms,p95_ms,p99_ms,max_ms,lock_call_mean_ms,lock_call_p95_ms,seats_with_duplicate_bookings");
        seedUsers();
        probe.enabled = true;
        sustained("warmup", true, 1, 0, 2_000);
        for (int run = 1; run <= REPEATS; run++) {
            for (boolean lock : run % 2 == 1 ? new boolean[] {false, true} : new boolean[] {true, false}) {
                for (int workers : new int[] {2, 8, WORKERS}) rows.add(burst(lock, workers, run));
                rows.add(sustained("same_seat_sustained", lock, WORKERS, run, 1));
                rows.add(sustained("independent_seats", lock, WORKERS, run, USERS));
            }
        }
        write("booking-lock.csv", rows);
        assertThat(rows.stream().skip(1).map(r -> r.split(",")).filter(r -> r[1].equals("on")))
                .as("no seat has two active bookings while the seat lock is on")
                .allSatisfy(r -> assertThat(r[17]).isEqualTo("0"));
    }

    @Test
    void seatRowLockContentionBetweenBookingAndFinalization() throws Exception {
        var rows = new ArrayList<String>();
        rows.add("scenario,seats,booked_order,competing_creates,run,rounds,finalized,finalize_deadlocks,create_created,create_rejected,"
                + "create_deadlocks,errors,finalize_mean_ms,finalize_p50_ms,finalize_p95_ms,finalize_max_ms,"
                + "create_mean_ms,create_p95_ms,create_max_ms,postgres_deadlocks");
        seedUsers();
        seedCanceledBookings();
        probe.enabled = true;
        sustained("warmup", true, 1, 0, 2_000);
        for (int run = 1; run <= REPEATS; run++) {
            for (String kind : List.of("confirm", "cancel")) {
                rows.add(finalizeAgainstCreates(kind, 1, false, 0, run));
                rows.add(finalizeAgainstCreates(kind, 1, false, 7, run));
                rows.add(finalizeAgainstCreates(kind, 4, false, 0, run));
                rows.add(finalizeAgainstCreates(kind, 4, false, 1, run));
                rows.add(finalizeAgainstCreates(kind, 4, false, 7, run));
                rows.add(finalizeAgainstCreates(kind, 4, true, 7, run));
            }
        }
        write("booking-finalization.csv", rows);
    }

    /** Every round sends one booking request per worker for a seat nobody has booked yet, all at the same moment. */
    private String burst(boolean lock, int workers, int run) throws Exception {
        long first = seedSeats(ROUNDS, 1);
        probe.reset(lock);
        var calls = new ConcurrentLinkedQueue<Call>();
        long began = System.nanoTime();
        together(workers, ROUNDS, (worker, round) -> calls.add(create(FIRST_USER + round, List.of(first + round))));
        return createRow("duplicate_burst", lock, workers, run, calls, System.nanoTime() - began, first, ROUNDS);
    }

    /** Closed loop: a worker sends its next request when the previous one returns. */
    private String sustained(String scenario, boolean lock, int workers, int run, int seatCount) throws Exception {
        long first = seedSeats(seatCount, 1);
        probe.reset(lock);
        var calls = new ConcurrentLinkedQueue<Call>();
        var next = new AtomicInteger();
        long began = System.nanoTime();
        long deadline = began + TimeUnit.SECONDS.toNanos(SECONDS);
        together(workers, 1, (worker, round) -> {
            while (System.nanoTime() < deadline) {
                int seat = seatCount == 1 ? 0 : next.getAndIncrement();
                if (seat >= seatCount) return;
                calls.add(create(FIRST_USER + seat, List.of(first + seat)));
            }
        });
        return createRow(scenario, lock, workers, run, calls, System.nanoTime() - began, first, seatCount);
    }

    private String createRow(String scenario, boolean lock, int workers, int run, ConcurrentLinkedQueue<Call> calls,
                             long elapsed, long firstSeat, int seatCount) {
        double[] all = millis(calls.stream().mapToLong(Call::nanos));
        double[] lockCalls = millis(probe.nanos.stream().mapToLong(Long::longValue));
        long duplicates = jdbc.queryForObject("""
                select count(*) from (select bi.seat_id from ticketing.booking_items bi
                join ticketing.bookings b on b.id=bi.booking_id
                where bi.seat_id between ? and ? and b.status in ('HOLDING','CONFIRMED')
                group by bi.seat_id having count(*)>1) duplicated
                """, Long.class, firstSeat, firstSeat + seatCount - 1);
        String row = String.format(Locale.ROOT, "%s,%s,%d,%d,%d,%d,%d,%d,%.3f,%.1f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%d",
                scenario, lock ? "on" : "off", workers, run, calls.size(), count(calls, "create", "created"),
                count(calls, "create", "rejected"),
                count(calls, "create", "error") + count(calls, "create", "deadlock"), elapsed / 1e9,
                calls.size() * 1e9 / elapsed, mean(all), percentile(all, .5), percentile(all, .95), percentile(all, .99),
                percentile(all, 1), mean(lockCalls), percentile(lockCalls, .95), duplicates);
        System.out.println(row);
        return row;
    }

    /**
     * Every round books fresh seats, then confirms or cancels that booking while other requests try to book the
     * same seats. The competing requests list the seats in ascending order; the booking lists them in either order.
     */
    private String finalizeAgainstCreates(String kind, int seatCount, boolean descending, int creates, int run) throws Exception {
        long first = seedSeats(FINALIZE_ROUNDS * seatCount, seatCount);
        var bookingIds = new ArrayList<UUID>();
        for (int round = 0; round < FINALIZE_ROUNDS; round++) {
            var booked = new ArrayList<>(seatsOf(first, round, seatCount));
            if (descending) java.util.Collections.reverse(booked);
            bookingIds.add(bookings.createBooking(FIRST_USER + round * seatCount, request(booked)).getBookingId());
        }
        jdbc.execute("ANALYZE ticketing.booking_items");
        long deadlocksBefore = postgresDeadlocks();
        var calls = new ConcurrentLinkedQueue<Call>();
        together(creates + 1, FINALIZE_ROUNDS, (worker, round) -> calls.add(worker == 0
                ? finalizeBooking(kind, bookingIds.get(round))
                : create(FIRST_USER + round * seatCount, seatsOf(first, round, seatCount))));
        double[] finalizes = millis(calls.stream().filter(c -> c.kind.equals(kind)).mapToLong(Call::nanos));
        double[] others = millis(calls.stream().filter(c -> c.kind.equals("create")).mapToLong(Call::nanos));
        long finalized = count(calls, kind, kind.equals("confirm") ? "CONFIRMED" : "CANCELED_BY_PAYMENT");
        long finalizeDeadlocks = count(calls, kind, "deadlock");
        long created = count(calls, "create", "created");
        long rejected = count(calls, "create", "rejected");
        long createDeadlocks = count(calls, "create", "deadlock");
        String row = String.format(Locale.ROOT, "%s,%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%d",
                kind, seatCount, descending ? "descending" : "ascending", creates, run, FINALIZE_ROUNDS, finalized, finalizeDeadlocks,
                created, rejected, createDeadlocks,
                calls.size() - finalized - finalizeDeadlocks - created - rejected - createDeadlocks,
                mean(finalizes), percentile(finalizes, .5), percentile(finalizes, .95), percentile(finalizes, 1),
                mean(others), percentile(others, .95), percentile(others, 1), postgresDeadlocks() - deadlocksBefore);
        System.out.println(row);
        return row;
    }

    private Call create(long user, List<Long> seatIds) {
        CreateBookingRequest request = request(seatIds);
        long before = System.nanoTime();
        String outcome;
        try {
            bookings.createBooking(user, request);
            outcome = "created";
        } catch (IllegalStateException conflict) {
            outcome = "rejected";
        } catch (RuntimeException e) {
            outcome = failure(e);
        }
        return new Call("create", outcome, System.nanoTime() - before);
    }

    private Call finalizeBooking(String kind, UUID bookingId) {
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        long before = System.nanoTime();
        String outcome;
        try {
            outcome = (kind.equals("confirm")
                    ? finalizations.confirmBooking(new InternalBookingConfirmRequest(
                            UUID.randomUUID(), "bench-order", "bench-key", 10000L, now, bookingId))
                    : finalizations.cancelBooking(new InternalBookingCancelRequest(
                            UUID.randomUUID(), "bench-order", "BENCH", now, bookingId))).outcome();
        } catch (RuntimeException e) {
            outcome = failure(e);
        }
        return new Call(kind, outcome, System.nanoTime() - before);
    }

    private static String failure(RuntimeException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && "40P01".equals(sql.getSQLState())) return "deadlock";
        }
        e.printStackTrace();
        return "error";
    }

    private CreateBookingRequest request(List<Long> seatIds) {
        return mapper.convertValue(Map.of("concertId", 201, "seatIds", seatIds), CreateBookingRequest.class);
    }

    private static List<Long> seatsOf(long first, int round, int seatCount) {
        return LongStream.range(0, seatCount).map(i -> first + (long) round * seatCount + i).boxed().toList();
    }

    private void seedUsers() {
        jdbc.update("""
                insert into auth.users(id,email,password,name,fan_score,created_at)
                select ?+n, 'bench-'||n||'@seat-test.invalid', 'disabled-test-login', 'bench', 0, now()
                from generate_series(0,?-1) n
                """, FIRST_USER, USERS);
    }

    /**
     * Past bookings give booking_items a realistic size. With only a few rows the planner visits the seats of a
     * booking in id order; with more it goes through a hash table, so the order in which a confirmation locks
     * the seats depends on the hash values.
     */
    private void seedCanceledBookings() {
        long first = seedSeats(20_000, 1);
        jdbc.update("""
                with canceled as (insert into ticketing.bookings(id,user_id,schedule_id,status)
                select gen_random_uuid(), 102, 301, 'CANCELED' from generate_series(1,5000) returning id)
                insert into ticketing.booking_items(booking_id,seat_id)
                select id, ?+n from canceled cross join generate_series(0,3) n
                """, first);
        jdbc.execute("ANALYZE ticketing.bookings, ticketing.booking_items");
    }

    /**
     * Adds available seats, each held in Redis. The TTL is longer than the service's five minutes because rounds
     * that wait for deadlock detection can take longer than that in total. A request of several seats is made by the
     * user of its first seat, so the seats of one request are held by one user.
     */
    private long seedSeats(int count, int seatsPerUser) {
        long first = nextSeat;
        nextSeat += count;
        jdbc.update("""
                insert into concert.seats(id,section,row_number,seat_number,schedule_id,status,version,grade,price)
                select ?+n, 'BENCH', 1, ?+n, 301, 'AVAILABLE', 0, 'TEST', 10000 from generate_series(0,?-1) n
                """, first, first, count);
        jdbc.execute("VACUUM ANALYZE concert.seats");
        redis.executePipelined((RedisCallback<Object>) connection -> {
            for (int i = 0; i < count; i++) {
                long user = FIRST_USER + i / seatsPerUser * seatsPerUser;
                connection.stringCommands().set(key(first + i).getBytes(StandardCharsets.UTF_8),
                        String.valueOf(user).getBytes(StandardCharsets.UTF_8),
                        Expiration.from(Duration.ofMinutes(30)), SetOption.upsert());
                // Without this set, releasing the user's seats after commit scans every key in Redis.
                connection.setCommands().sAdd(holds(user).getBytes(StandardCharsets.UTF_8),
                        String.valueOf(first + i).getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
        return first;
    }

    private long postgresDeadlocks() throws InterruptedException {
        // Backends report statistics when idle, at most once per second.
        Thread.sleep(1500);
        return jdbc.queryForObject("select deadlocks from pg_stat_database where datname=current_database()", Long.class);
    }

    interface Work { void run(int worker, int round) throws Exception; }

    private static void together(int workers, int rounds, Work work) throws Exception {
        var start = new CyclicBarrier(workers);
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            var futures = new ArrayList<Future<?>>();
            for (int w = 0; w < workers; w++) {
                int worker = w;
                futures.add(pool.submit(() -> {
                    for (int round = 0; round < rounds; round++) {
                        start.await(60, TimeUnit.SECONDS);
                        work.run(worker, round);
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) future.get(10, TimeUnit.MINUTES);
        }
    }

    private static long count(ConcurrentLinkedQueue<Call> calls, String kind, String outcome) {
        return calls.stream().filter(c -> c.kind.equals(kind) && c.outcome.equals(outcome)).count();
    }

    private static double[] millis(LongStream nanos) {
        return nanos.mapToDouble(n -> n / 1e6).sorted().toArray();
    }

    private static double mean(double[] sorted) {
        return Arrays.stream(sorted).average().orElse(0);
    }

    private static double percentile(double[] sorted, double fraction) {
        return sorted.length == 0 ? 0 : sorted[Math.max(0, (int) Math.ceil(sorted.length * fraction) - 1)];
    }

    private static void write(String file, List<String> rows) throws Exception {
        Path report = Path.of("build/reports/seat-row-lock", file);
        Files.createDirectories(report.getParent());
        Files.write(report, rows);
    }

    @TestConfiguration
    @EnableAspectJAutoProxy
    static class ProbeConfiguration {
        @Bean SeatLockProbe seatLockProbe() { return new SeatLockProbe(); }
    }

    /** Skips or times the seat row lock query. The time includes the round trip and the wait for the lock. */
    @Aspect
    static class SeatLockProbe {
        volatile boolean enabled = true;
        final ConcurrentLinkedQueue<Long> nanos = new ConcurrentLinkedQueue<>();

        void reset(boolean lock) {
            enabled = lock;
            nanos.clear();
        }

        @Around("execution(* com.example.SKALA_Mini_Project_1.modules.seats.repository.SeatRepository.lockSeatsForBooking(..))")
        Object aroundSeatLock(ProceedingJoinPoint join) throws Throwable {
            if (!enabled) return List.of();
            long before = System.nanoTime();
            try {
                return join.proceed();
            } finally {
                nanos.add(System.nanoTime() - before);
            }
        }
    }
}
