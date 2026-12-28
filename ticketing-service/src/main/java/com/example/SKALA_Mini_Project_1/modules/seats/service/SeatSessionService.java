package com.example.SKALA_Mini_Project_1.modules.seats.service;

import com.example.SKALA_Mini_Project_1.global.redis.RedisKeyGenerator;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Access session of the seat screen. The access key stores a new session id for every entry, so ending an older
 * session does not end the session the user has now.
 */
@Service
@RequiredArgsConstructor
public class SeatSessionService {

    private static final Duration SESSION_TTL = Duration.ofMinutes(5);

    private static final String OPEN_SCRIPT = """
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[4])
            redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[4])
            redis.call('SADD', KEYS[3], ARGV[3])
            return 1
            """;
    // Removing the session and decrementing active are one step: of several requests that end the same session,
    // only the one that removes it decrements. ActiveSeatCleanupScheduler (queue-service) corrects active for
    // sessions that expire or are replaced without being closed.
    private static final String CLOSE_SCRIPT = """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then
                return -1
            end
            redis.call('DEL', KEYS[1], KEYS[2])
            redis.call('SREM', KEYS[3], ARGV[2])
            local active = tonumber(redis.call('GET', KEYS[4]) or '0')
            if not active or active <= 0 then
                redis.call('SET', KEYS[4], '0')
                return 0
            end
            return redis.call('DECR', KEYS[4])
            """;

    private final RedisTemplate<String, String> redisTemplate;

    public void open(Long userId, Long concertId, Long scheduleId) {
        redisTemplate.execute(
                new DefaultRedisScript<>(OPEN_SCRIPT, Long.class),
                List.of(
                        RedisKeyGenerator.seatAccessKey(userId, concertId, scheduleId),
                        RedisKeyGenerator.seatAccessByScheduleKey(userId, scheduleId),
                        RedisKeyGenerator.seatAccessIndexKey(concertId, scheduleId)),
                UUID.randomUUID().toString(),
                String.valueOf(concertId),
                String.valueOf(userId),
                String.valueOf(SESSION_TTL.toMillis()));
    }

    /** Id of the user's current session, or null if there is none. */
    public String findCurrent(Long userId, Long concertId, Long scheduleId) {
        return redisTemplate.opsForValue().get(RedisKeyGenerator.seatAccessKey(userId, concertId, scheduleId));
    }

    /**
     * Ends this session if it is still the user's current one.
     *
     * @return the active count after the decrement, or null if the session had already ended or been replaced
     */
    public Long close(Long userId, Long concertId, Long scheduleId, String sessionId) {
        if (sessionId == null) {
            return null;
        }
        Long active = redisTemplate.execute(
                new DefaultRedisScript<>(CLOSE_SCRIPT, Long.class),
                List.of(
                        RedisKeyGenerator.seatAccessKey(userId, concertId, scheduleId),
                        RedisKeyGenerator.seatAccessByScheduleKey(userId, scheduleId),
                        RedisKeyGenerator.seatAccessIndexKey(concertId, scheduleId),
                        RedisKeyGenerator.seatActiveKey(concertId, scheduleId)),
                sessionId,
                String.valueOf(userId));
        return active == null || active < 0 ? null : active;
    }
}
