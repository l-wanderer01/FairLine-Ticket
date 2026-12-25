package com.example.fairline.comparison;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/**
 * Closed-loop latency of {@code ReservationStore.hold} for Redis and PostgreSQL variants.
 *
 * <p>Each worker sends its next request only after the previous one returns. Latency is measured from the
 * start to the end of {@code hold}, so it includes the transaction and connection acquisition but not HTTP.
 */
class HoldLatencyBenchmarkTest {
    private static final int SECONDS = Integer.parseInt(env("HOLD_BENCH_SECONDS", "10"));
    private static final int REPEATS = Integer.parseInt(env("HOLD_BENCH_REPEATS", "3"));
    private static final int[] WORKERS = {1, 8, 32};
    /** Rows of other concerts present in every PostgreSQL phase. */
    private static final int BACKGROUND = Integer.parseInt(env("HOLD_BENCH_BACKGROUND", "50000"));
    /** Comma-separated variant names to run; empty runs all. */
    private static final List<String> VARIANTS =
            Arrays.stream(env("HOLD_BENCH_VARIANTS", "").split(",")).map(String::trim).filter(v -> !v.isEmpty()).toList();
    /** Seats already held by other users in the hot schedule, like a venue that is filling up. */
    private static final int PRELOAD = Integer.parseInt(env("HOLD_BENCH_PRELOAD", "50000"));
    private static final String OWNER_INDEX =
            "CREATE INDEX IF NOT EXISTS comparison_hold_owner ON comparison_hold (concert_id, schedule_id, user_id, expires_at)";

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static final List<LettuceConnectionFactory> connections = new ArrayList<>();
    private static final AtomicLong ids = new AtomicLong(System.currentTimeMillis());
    private static final List<String> rows = Collections.synchronizedList(new ArrayList<>());

    /** dropOwnerIndex: run the phase without the (concert, schedule, user, expires_at) index. */
    record Variant(String name, ReservationStore store, StringRedisTemplate redis, boolean dropOwnerIndex) {
        boolean postgres() { return redis == null; }
        long retries() { return store instanceof JdbcRetryingReservationStore retrying ? retrying.retries() : 0; }
    }

    record Result(String variant, String scenario, int workers, int run, long requests, long held,
                  long alreadyHeld, long limited, long errors, double seconds, double[] sortedMs, long tableRows, long retries) {
        double rps() { return requests / seconds; }
        double mean() { return Arrays.stream(sortedMs).average().orElse(0); }
        double pct(double f) { return sortedMs[Math.max(0, (int) Math.ceil(sortedMs.length * f) - 1)]; }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    @BeforeAll
    static void setup() {
        var config = new HikariConfig();
        config.setJdbcUrl(System.getenv("COMPARISON_DB_URL"));
        config.setUsername(System.getenv("COMPARISON_DB_USER"));
        config.setPassword(System.getenv("COMPARISON_DB_PASSWORD"));
        config.setMaximumPoolSize(32);
        config.setMinimumIdle(32);
        dataSource = new HikariDataSource(config);
        jdbc = new JdbcTemplate(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        rows.add("variant,scenario,workers,run,requests,held,already_held,limit_exceeded,errors,seconds,"
                + "requests_per_second,mean_ms,p50_ms,p95_ms,p99_ms,max_ms,pg_hold_rows,retries");
    }

    @AfterAll
    static void close() throws Exception {
        try {
            jdbc.execute(OWNER_INDEX);
            Path report = Path.of("build/reports/hold-latency/results.csv");
            Files.createDirectories(report.getParent());
            Files.write(report, rows);
        } finally {
            connections.forEach(LettuceConnectionFactory::destroy);
            if (dataSource != null) dataSource.close();
        }
    }

    @Test
    void measureHoldLatency() throws Exception {
        var variants = List.of(
                redis("redis", "COMPARISON_REDIS_PORT"),
                redis("redis-rdb", "COMPARISON_REDIS_RDB_PORT"),
                redis("redis-aof-everysec", "COMPARISON_REDIS_AOF_EVERYSEC_PORT"),
                redis("redis-aof-always", "COMPARISON_REDIS_AOF_ALWAYS_PORT"),
                new Variant("pg-schedule-lock", new JdbcReservationStore(dataSource), null, false),
                new Variant("pg-schedule-lock-no-index", new JdbcReservationStore(dataSource), null, true),
                new Variant("pg-user-lock", new JdbcUserLockReservationStore(dataSource), null, false),
                new Variant("pg-optimistic", new JdbcOptimisticReservationStore(dataSource), null, false),
                new Variant("pg-serializable", new JdbcSerializableReservationStore(dataSource), null, false))
                .stream().filter(v -> VARIANTS.isEmpty() || VARIANTS.contains(v.name)).toList();
        for (var variant : variants) warmUp(variant);

        var results = new ArrayList<Result>();
        for (int run = 1; run <= REPEATS; run++) {
            var order = new ArrayList<>(variants);
            if (run % 2 == 0) Collections.reverse(order);   // Alternate order to spread drift across variants.
            for (var variant : order) {
                for (int workers : WORKERS) results.add(phase(variant, "independent_seats", workers, run, 0));
                results.add(phase(variant, "independent_seats_preloaded", 32, run, PRELOAD));
                results.add(phase(variant, "same_seat", 32, run, 0));
            }
        }

        for (var r : results) {
            assertThat(r.errors).as("errors in %s %s %d", r.variant, r.scenario, r.workers).isZero();
            assertThat(r.limited).as("limit hits in %s %s", r.variant, r.scenario).isZero();
            if (r.scenario.startsWith("independent_seats")) {
                assertThat(r.held).isEqualTo(r.requests);
                long preloaded = r.scenario.endsWith("preloaded") ? PRELOAD : 0;
                if (r.tableRows >= 0) assertThat(r.tableRows).isEqualTo(r.held + preloaded);
            } else {
                assertThat(r.held).isEqualTo(1);
            }
        }
        printMedians(results);
    }

    private static Variant redis(String name, String portVariable) {
        var connection = new LettuceConnectionFactory("localhost", Integer.parseInt(System.getenv(portVariable)));
        connection.afterPropertiesSet();
        connections.add(connection);
        var template = new StringRedisTemplate(connection);
        return new Variant(name, new RedisReservationStore(template), template, false);
    }

    private static void warmUp(Variant variant) throws Exception {
        long concert = ids.incrementAndGet();
        for (int i = 0; i < 2000; i++) variant.store.hold(concert, 1, i, "warm-" + (i / 4));
    }

    private static Result phase(Variant variant, String scenario, int workers, int run, int preload) throws Exception {
        long concert = ids.incrementAndGet();
        if (variant.postgres()) {
            jdbc.execute("TRUNCATE comparison_hold, comparison_user_version");
            jdbc.execute(variant.dropOwnerIndex ? "DROP INDEX IF EXISTS comparison_hold_owner" : OWNER_INDEX);
            // Other concerts' rows keep planner statistics realistic. Analyzing an empty table makes PostgreSQL
            // choose sequential scans that then read every new row of the hot schedule.
            jdbc.update("""
                    INSERT INTO comparison_hold(concert_id,schedule_id,seat_id,user_id,expires_at)
                    SELECT 0, 1+g%10, g, 'bg-'||(g/4), clock_timestamp()+INTERVAL '5 minutes'
                    FROM generate_series(0, ?-1) g
                    """, BACKGROUND);
            // Preloaded seat ids start at 10,000,000 so they never collide with benchmark seats.
            jdbc.update("""
                    INSERT INTO comparison_hold(concert_id,schedule_id,seat_id,user_id,expires_at)
                    SELECT ?, 1, 10000000+g, 'pre-'||(g/4), clock_timestamp()+INTERVAL '5 minutes'
                    FROM generate_series(0, ?-1) g
                    """, concert, preload);
            jdbc.update("""
                    INSERT INTO comparison_user_version(concert_id,schedule_id,user_id)
                    SELECT DISTINCT concert_id, schedule_id, user_id FROM comparison_hold
                    """);
            jdbc.execute("VACUUM ANALYZE comparison_hold, comparison_user_version");
        } else {
            // Keys of earlier phases would otherwise expire, and be rewritten by persistence, during this one.
            variant.redis.execute((org.springframework.data.redis.core.RedisCallback<Void>) c -> {
                c.serverCommands().flushDb();
                return null;
            });
        }
        if (!variant.postgres() && preload > 0) {
            variant.redis.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
                for (int g = 0; g < preload; g++) {
                    c.stringCommands().set(
                            com.example.SKALA_Mini_Project_1.global.redis.RedisKeyGenerator
                                    .seatLockKey(concert, 1L, 10_000_000L + g).getBytes(),
                            ("pre-" + g / 4).getBytes(),
                            org.springframework.data.redis.core.types.Expiration.milliseconds(300_000),
                            org.springframework.data.redis.connection.RedisStringCommands.SetOption.ifAbsent());
                }
                return null;
            });
        }
        // The save points need 60 seconds, longer than a phase. Start one snapshot so that its cost is measured.
        if (variant.name.equals("redis-rdb")) {
            variant.redis.execute((org.springframework.data.redis.core.RedisCallback<Void>) c -> {
                c.serverCommands().bgSave();
                return null;
            });
        }
        long retriesBefore = variant.retries();
        var seatCounter = new AtomicLong();
        var ready = new CountDownLatch(workers);
        var start = new CountDownLatch(1);
        long deadline;
        var futures = new ArrayList<Future<long[]>>();
        var latencies = Collections.synchronizedList(new ArrayList<long[]>());
        try (var executor = Executors.newFixedThreadPool(workers)) {
            long[] endAt = new long[1];
            for (int w = 0; w < workers; w++) {
                int worker = w;
                futures.add(executor.submit(() -> {
                    // counts: requests, held, alreadyHeld, limited, errors
                    long[] counts = new long[5];
                    long[] nanos = new long[1 << 16];
                    int n = 0;
                    ready.countDown();
                    start.await();
                    while (System.nanoTime() < endAt[0]) {
                        long seat = scenario.equals("same_seat") ? 1 : seatCounter.getAndIncrement();
                        // Each user holds at most four seats, so the limit query sees 0-3 live rows.
                        String user = "w" + worker + "-u" + (scenario.equals("same_seat") ? counts[0] : counts[0] / 4);
                        long before = System.nanoTime();
                        try {
                            switch (variant.store.hold(concert, 1, seat, user)) {
                                case HELD -> counts[1]++;
                                case ALREADY_HELD -> counts[2]++;
                                case LIMIT_EXCEEDED -> counts[3]++;
                            }
                        } catch (RuntimeException e) {
                            counts[4]++;
                        }
                        if (n == nanos.length) nanos = Arrays.copyOf(nanos, n * 2);
                        nanos[n++] = System.nanoTime() - before;
                        counts[0]++;
                    }
                    latencies.add(Arrays.copyOf(nanos, n));
                    return counts;
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            long began = System.nanoTime();
            endAt[0] = began + TimeUnit.SECONDS.toNanos(SECONDS);
            start.countDown();
            long[] total = new long[5];
            for (var future : futures) {
                long[] c = future.get(SECONDS + 60L, TimeUnit.SECONDS);
                for (int i = 0; i < 5; i++) total[i] += c[i];
            }
            deadline = System.nanoTime() - began;
            double[] sorted = latencies.stream().flatMapToLong(Arrays::stream).mapToDouble(v -> v / 1e6).sorted().toArray();
            long tableRows = variant.postgres()
                    ? jdbc.queryForObject("SELECT COUNT(*) FROM comparison_hold WHERE concert_id=?", Long.class, concert)
                    : -1;
            var r = new Result(variant.name, scenario, workers, run, total[0], total[1], total[2], total[3], total[4],
                    deadline / 1e9, sorted, tableRows, variant.retries() - retriesBefore);
            String row = String.format(Locale.ROOT, "%s,%s,%d,%d,%d,%d,%d,%d,%d,%.3f,%.1f,%.3f,%.3f,%.3f,%.3f,%.3f,%d,%d",
                    r.variant, r.scenario, r.workers, r.run, r.requests, r.held, r.alreadyHeld, r.limited, r.errors,
                    r.seconds, r.rps(), r.mean(), r.pct(.50), r.pct(.95), r.pct(.99), sorted[sorted.length - 1], r.tableRows, r.retries);
            rows.add(row);
            System.out.println(row);
            return r;
        }
    }

    private static void printMedians(List<Result> results) {
        Map<String, List<Result>> groups = new LinkedHashMap<>();
        for (var r : results) groups.computeIfAbsent(r.variant + "|" + r.scenario + "|" + r.workers, k -> new ArrayList<>()).add(r);
        System.out.println("MEDIAN variant,scenario,workers,requests_per_second,mean_ms,p50_ms,p95_ms,p99_ms");
        for (var entry : groups.entrySet()) {
            var g = entry.getValue();
            System.out.printf(Locale.ROOT, "MEDIAN %s,%s,%d,%.1f,%.3f,%.3f,%.3f,%.3f%n",
                    g.get(0).variant, g.get(0).scenario, g.get(0).workers,
                    median(g.stream().mapToDouble(Result::rps).toArray()),
                    median(g.stream().mapToDouble(Result::mean).toArray()),
                    median(g.stream().mapToDouble(r -> r.pct(.50)).toArray()),
                    median(g.stream().mapToDouble(r -> r.pct(.95)).toArray()),
                    median(g.stream().mapToDouble(r -> r.pct(.99)).toArray()));
        }
    }

    private static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int m = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[m] : (sorted[m - 1] + sorted[m]) / 2;
    }
}
