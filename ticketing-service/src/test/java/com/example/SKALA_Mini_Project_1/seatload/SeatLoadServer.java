package com.example.SKALA_Mini_Project_1.seatload;

import com.example.SKALA_Mini_Project_1.TicketingServiceApplication;
import com.example.SKALA_Mini_Project_1.global.redis.RedisLockRepository;
import com.example.fairline.comparison.JdbcReservationStore;
import com.example.fairline.comparison.JdbcUserLockReservationStore;
import com.example.fairline.comparison.ReservationStore;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * Starts the ticketing service for the HTTP load test. {@code --seat.hold.store} selects where
 * {@code POST /api/seats/hold} keeps its holds: {@code redis} (the unmodified service, default),
 * {@code pg-user-lock} or {@code pg-schedule-lock}. Everything else, including JWT authentication and the
 * seat queries, is the same code in all three.
 */
public final class SeatLoadServer {
    private SeatLoadServer() {}

    public static void main(String[] args) {
        new SpringApplicationBuilder(TicketingServiceApplication.class, HoldStoreConfiguration.class).run(args);
    }

    @Configuration
    @ConditionalOnExpression("'${seat.hold.store:redis}' != 'redis'")
    static class HoldStoreConfiguration {
        /**
         * The holds get their own connections. A request keeps the connection of its JPA session until the response
         * is written (open-in-view), so taking a second one from the same pool could block all requests.
         */
        @Bean
        @Primary
        RedisLockRepository jdbcSeatHolds(
                RedisTemplate<String, String> redis,
                @Value("${seat.hold.store}") String store,
                @Value("${spring.datasource.url}") String url,
                @Value("${spring.datasource.username}") String username,
                @Value("${spring.datasource.password}") String password,
                @Value("${spring.datasource.hikari.maximum-pool-size}") int poolSize
        ) {
            var dataSource = new HikariDataSource();
            dataSource.setJdbcUrl(url);
            dataSource.setUsername(username);
            dataSource.setPassword(password);
            dataSource.setMaximumPoolSize(poolSize);
            return new JdbcSeatHolds(redis, switch (store) {
                case "pg-user-lock" -> new JdbcUserLockReservationStore(dataSource);
                case "pg-schedule-lock" -> new JdbcReservationStore(dataSource);
                default -> throw new IllegalArgumentException("Unknown seat.hold.store: " + store);
            });
        }
    }

    /** Replaces the three operations used by {@code POST /api/seats/hold}. Other endpoints would still use Redis. */
    static class JdbcSeatHolds extends RedisLockRepository {
        private final ReservationStore store;

        JdbcSeatHolds(RedisTemplate<String, String> redis, ReservationStore store) {
            super(redis);
            this.store = store;
        }

        @Override
        public SeatLockWithLimitResult lockSeatWithLimit(Long concertId, Long scheduleId, Long seatId, SeatHold hold, int maxHoldCount) {
            return switch (store.hold(concertId, scheduleId, seatId, hold.userId())) {
                case HELD -> SeatLockWithLimitResult.LOCKED;
                case LIMIT_EXCEEDED -> SeatLockWithLimitResult.LIMIT_EXCEEDED;
                case ALREADY_HELD -> SeatLockWithLimitResult.ALREADY_LOCKED;
            };
        }

        @Override
        public SeatHold getSeatHold(Long concertId, Long scheduleId, Long seatId) {
            String owner = store.owner(concertId, scheduleId, seatId);
            return owner == null ? null : new SeatHold(owner, null);
        }

        @Override
        public boolean releaseSeatHold(Long concertId, Long scheduleId, Long seatId, SeatHold hold) {
            return store.release(concertId, scheduleId, seatId, hold.userId());
        }
    }
}
