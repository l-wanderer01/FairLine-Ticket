package com.example.SKALA_Mini_Project_1.global.redis;

import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class RedisLockRepository {
    /**
     * One hold of a seat. The seat key stores {@code userId:token}, and the token is new for every hold, so a
     * delayed release can tell the hold it belongs to from a later hold of the same user.
     * A value without a token was written before tokens were introduced (#27).
     */
    public record SeatHold(String userId, String token) {
        static SeatHold parse(String value) {
            if (value == null) {
                return null;
            }
            int separator = value.indexOf(':');
            return separator < 0
                    ? new SeatHold(value, null)
                    : new SeatHold(value.substring(0, separator), value.substring(separator + 1));
        }

        String value() {
            return token == null ? userId : userId + ":" + token;
        }
    }

    private static final String OWNER_FUNCTION = """
            local function owner(seatKey)
                local value = redis.call('GET', seatKey)
                return value and string.match(value, '^[^:]*')
            end
            """;
    private static final Duration HOLD_TTL = Duration.ofMinutes(5);
    private static final String LOCK_WITH_LIMIT_SCRIPT = OWNER_FUNCTION + """
            local seatKeyPrefix = ARGV[5]
            local holds = redis.call('SMEMBERS', KEYS[2])
            for _, heldSeatId in ipairs(holds) do
                local heldSeatKey = seatKeyPrefix .. heldSeatId
                if owner(heldSeatKey) ~= ARGV[1] then
                    redis.call('SREM', KEYS[2], heldSeatId)
                end
            end

            if owner(KEYS[1]) == ARGV[1] then
                return 2
            end

            local holdCount = tonumber(redis.call('SCARD', KEYS[2]) or '0')
            local maxHolds = tonumber(ARGV[2])
            if holdCount >= maxHolds then
                return -1
            end

            local ok = redis.call('SET', KEYS[1], ARGV[6], 'NX', 'PX', ARGV[3])
            if not ok then
                return 0
            end

            redis.call('SADD', KEYS[2], ARGV[4])
            return 1
            """;
    // Every check comes before the first write: Redis runs the script without interruption, but does not undo the
    // writes of a script that fails. Seats the user already owns are kept as they are, including their TTL.
    // KEYS: hold set, seat keys. ARGV: user ID, limit, TTL, seat key prefix, then seat ID and hold value per seat.
    // Returns {1}, {-1} if the limit would be exceeded, or {0, seat IDs held by other users}.
    private static final String LOCK_ALL_WITH_LIMIT_SCRIPT = OWNER_FUNCTION + """
            local userId, maxHolds, ttl, seatKeyPrefix = ARGV[1], tonumber(ARGV[2]), ARGV[3], ARGV[4]
            local newSeats = {}
            local conflicts = {0}
            for i = 2, #KEYS do
                local seat = {key = KEYS[i], id = ARGV[2 * i + 1], value = ARGV[2 * i + 2]}
                local seatOwner = owner(seat.key)
                if not seatOwner then
                    table.insert(newSeats, seat)
                elseif seatOwner ~= userId then
                    table.insert(conflicts, seat.id)
                end
            end
            if #conflicts > 1 then
                return conflicts
            end

            local staleSeatIds = {}
            local holds = redis.call('SMEMBERS', KEYS[1])
            for _, heldSeatId in ipairs(holds) do
                if owner(seatKeyPrefix .. heldSeatId) ~= userId then
                    table.insert(staleSeatIds, heldSeatId)
                end
            end
            if #holds - #staleSeatIds + #newSeats > maxHolds then
                return {-1}
            end

            for _, staleSeatId in ipairs(staleSeatIds) do
                redis.call('SREM', KEYS[1], staleSeatId)
            end
            for _, seat in ipairs(newSeats) do
                redis.call('SET', seat.key, seat.value, 'PX', ttl)
                redis.call('SADD', KEYS[1], seat.id)
            end
            return {1}
            """;
    private static final String EXTEND_HOLD_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """;
    // Compares the whole value (user and token). The hold set entry stays only if the same user has a newer hold
    // of the seat: a seat the user does not own must not be counted.
    private static final String RELEASE_HOLD_SCRIPT = OWNER_FUNCTION + """
            local released = 0
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                redis.call('DEL', KEYS[1])
                released = 1
            end
            if owner(KEYS[1]) ~= ARGV[2] then
                redis.call('SREM', KEYS[2], ARGV[3])
            end
            return released
            """;
    // Releases every seat of the hold set that the user still owns, in one script: a failure cannot leave a part of the
    // seats held. A seat another user holds by now is only removed from the set.
    // KEYS: hold set, seat keys. ARGV: user ID, then seat ID per seat key. Returns the number of released seats.
    private static final String RELEASE_ALL_SCRIPT = OWNER_FUNCTION + """
            local released = 0
            for i = 2, #KEYS do
                if owner(KEYS[i]) == ARGV[1] then
                    redis.call('DEL', KEYS[i])
                    released = released + 1
                end
                redis.call('SREM', KEYS[1], ARGV[i])
            end
            return released
            """;
    // The owner check and SREM must be one script: with separate commands, the same user can hold the
    // expired seat again in between, and SREM would then drop a valid hold from the limit count.
    private static final String REMOVE_HOLD_IF_NOT_OWNER_SCRIPT = OWNER_FUNCTION + """
            if owner(KEYS[1]) == ARGV[1] then
                return 0
            end
            return redis.call('SREM', KEYS[2], ARGV[2])
            """;
    private static final String DECR_ACTIVE_FLOOR_ZERO_SCRIPT = """
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            if not current or current <= 0 then
                redis.call('SET', KEYS[1], '0')
                return 0
            end
            return redis.call('DECR', KEYS[1])
            """;

    private final RedisTemplate<String, String> redisTemplate;

    public enum SeatLockWithLimitResult {
        LOCKED,
        LIMIT_EXCEEDED,
        /** Another user holds the seat. */
        ALREADY_LOCKED,
        /** The same user holds the seat already. The hold and its TTL are unchanged. */
        ALREADY_OWNED
    }

    /** {@code conflictSeatIds} is filled only for {@code ALREADY_LOCKED}. */
    public record BatchLockResult(SeatLockWithLimitResult result, List<Long> conflictSeatIds) {}

    public static SeatHold newHold(String userId) {
        return new SeatHold(userId, UUID.randomUUID().toString());
    }

    public SeatLockWithLimitResult lockSeatWithLimit(
            Long concertId,
            Long scheduleId,
            Long seatId,
            String userId,
            int maxHoldCount
    ) {
        return lockSeatWithLimit(concertId, scheduleId, seatId, newHold(userId), maxHoldCount);
    }

    public SeatLockWithLimitResult lockSeatWithLimit(
            Long concertId,
            Long scheduleId,
            Long seatId,
            SeatHold hold,
            int maxHoldCount
    ) {
        String seatKey = RedisKeyGenerator.seatLockKey(concertId, scheduleId, seatId);
        String holdSetKey = RedisKeyGenerator.seatUserHoldsKey(concertId, scheduleId, hold.userId());

        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(LOCK_WITH_LIMIT_SCRIPT);
        script.setResultType(Long.class);

        Long result = redisTemplate.execute(
                script,
                List.of(seatKey, holdSetKey),
                hold.userId(),
                String.valueOf(maxHoldCount),
                String.valueOf(HOLD_TTL.toMillis()),
                String.valueOf(seatId),
                seatLockKeyPrefix(concertId, scheduleId),
                hold.value()
        );

        if (result != null && result == 1L) {
            return SeatLockWithLimitResult.LOCKED;
        }
        if (result != null && result == -1L) {
            return SeatLockWithLimitResult.LIMIT_EXCEEDED;
        }
        if (result != null && result == 2L) {
            return SeatLockWithLimitResult.ALREADY_OWNED;
        }
        return SeatLockWithLimitResult.ALREADY_LOCKED;
    }

    /**
     * Holds all seats or none of them. Seats that the user holds already count as success, so the same request can be
     * repeated when its response is lost. Every new hold gets its own token: reusing one would let a delayed cleanup
     * of an earlier booking release the new hold.
     */
    public BatchLockResult lockSeatsWithLimit(
            Long concertId,
            Long scheduleId,
            Collection<Long> seatIds,
            String userId,
            int maxHoldCount
    ) {
        List<String> keys = new ArrayList<>();
        keys.add(RedisKeyGenerator.seatUserHoldsKey(concertId, scheduleId, userId));
        List<String> args = new ArrayList<>(List.of(
                userId,
                String.valueOf(maxHoldCount),
                String.valueOf(HOLD_TTL.toMillis()),
                seatLockKeyPrefix(concertId, scheduleId)));
        for (Long seatId : new LinkedHashSet<>(seatIds)) {
            keys.add(RedisKeyGenerator.seatLockKey(concertId, scheduleId, seatId));
            args.add(String.valueOf(seatId));
            args.add(newHold(userId).value());
        }

        DefaultRedisScript<List> script = new DefaultRedisScript<>(LOCK_ALL_WITH_LIMIT_SCRIPT, List.class);
        List<?> reply = redisTemplate.execute(script, keys, args.toArray());

        long status = (Long) reply.get(0);
        if (status == 1L) {
            return new BatchLockResult(SeatLockWithLimitResult.LOCKED, List.of());
        }
        if (status == -1L) {
            return new BatchLockResult(SeatLockWithLimitResult.LIMIT_EXCEEDED, List.of());
        }
        List<Long> conflictSeatIds = reply.stream().skip(1).map(id -> Long.valueOf(id.toString())).toList();
        return new BatchLockResult(SeatLockWithLimitResult.ALREADY_LOCKED, conflictSeatIds);
    }

    /** Releases the hold that the user has at this moment. A hold that replaces it in the meantime is kept. */
    public boolean unlockSeatIfOwner(Long concertId, Long scheduleId, Long seatId, String userId) {
        SeatHold hold = getSeatHold(concertId, scheduleId, seatId);
        if (hold == null || !hold.userId().equals(userId)) {
            removeSeatFromUserHolds(concertId, scheduleId, seatId, userId);
            return false;
        }
        return releaseSeatHold(concertId, scheduleId, seatId, hold);
    }

    /** Releases exactly this hold. A later hold of the seat, by the same or another user, is kept. */
    public boolean releaseSeatHold(Long concertId, Long scheduleId, Long seatId, SeatHold hold) {
        String key = RedisKeyGenerator.seatLockKey(concertId, scheduleId, seatId);
        String holdSetKey = RedisKeyGenerator.seatUserHoldsKey(concertId, scheduleId, hold.userId());
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(RELEASE_HOLD_SCRIPT);
        script.setResultType(Long.class);

        Long deleted = redisTemplate.execute(
                script, List.of(key, holdSetKey), hold.value(), hold.userId(), String.valueOf(seatId));
        return deleted != null && deleted > 0;
    }

    /** Sets the remaining time of exactly this hold. Does nothing if it has ended or has been replaced. */
    public boolean extendSeatHold(Long concertId, Long scheduleId, Long seatId, SeatHold hold, Duration ttl) {
        Long extended = redisTemplate.execute(
                new DefaultRedisScript<>(EXTEND_HOLD_SCRIPT, Long.class),
                List.of(RedisKeyGenerator.seatLockKey(concertId, scheduleId, seatId)),
                hold.value(),
                String.valueOf(ttl.toMillis()));
        return extended != null && extended > 0;
    }

    public record SeatLockInfo(String owner, Long ttlSeconds) {}

    /**
     * 좌석 목록에 대한 Redis 선점 정보를 2번의 왕복(MGET + pipeline TTL)으로 일괄 조회.
     * 기존 좌석별 개별 호출(N×2회) 대신 사용해 성능을 대폭 개선.
     */
    public Map<Long, SeatLockInfo> batchGetSeatLockInfo(Long concertId, Long scheduleId, List<Long> seatIds) {
        if (seatIds == null || seatIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<String> keys = seatIds.stream()
                .map(seatId -> RedisKeyGenerator.seatLockKey(concertId, scheduleId, seatId))
                .toList();

        // 1) MGET: 모든 키의 owner를 한 번에 조회
        List<String> owners = redisTemplate.opsForValue().multiGet(keys);

        // 2) owner가 있는 좌석만 추려서 TTL 조회 대상으로 분류
        List<Long> heldSeatIds = new ArrayList<>();
        List<String> heldKeys = new ArrayList<>();
        Map<Long, String> ownerMap = new HashMap<>();

        for (int i = 0; i < seatIds.size(); i++) {
            SeatHold hold = (owners != null) ? SeatHold.parse(owners.get(i)) : null;
            if (hold != null) {
                ownerMap.put(seatIds.get(i), hold.userId());
                heldSeatIds.add(seatIds.get(i));
                heldKeys.add(keys.get(i));
            }
        }

        if (heldSeatIds.isEmpty()) {
            return Collections.emptyMap();
        }

        // 3) Pipeline: 선점된 좌석의 TTL만 한 번에 조회
        List<Object> ttlResults = redisTemplate.executePipelined((RedisConnection connection) -> {
            for (String key : heldKeys) {
                connection.keyCommands().ttl(key.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });

        Map<Long, Long> ttlMap = new HashMap<>();
        for (int i = 0; i < heldSeatIds.size(); i++) {
            Long ttl = (Long) ttlResults.get(i);
            if (ttl != null && ttl > 0) {
                ttlMap.put(heldSeatIds.get(i), ttl);
            }
        }

        // 4) owner와 ttl이 모두 있는 경우만 결과에 포함 (기존 로직과 동일한 조건)
        Map<Long, SeatLockInfo> result = new HashMap<>(ownerMap.size());
        for (Map.Entry<Long, String> entry : ownerMap.entrySet()) {
            Long ttl = ttlMap.get(entry.getKey());
            if (ttl != null) {
                result.put(entry.getKey(), new SeatLockInfo(entry.getValue(), ttl));
            }
        }
        return result;
    }

    public String getSeatOwner(Long concertId, Long scheduleId, Long seatId) {
        SeatHold hold = getSeatHold(concertId, scheduleId, seatId);
        return hold == null ? null : hold.userId();
    }

    /** The current hold of the seat, or null if nobody holds it. */
    public SeatHold getSeatHold(Long concertId, Long scheduleId, Long seatId) {
        String key = RedisKeyGenerator.seatLockKey(concertId, scheduleId, seatId);
        return SeatHold.parse(redisTemplate.opsForValue().get(key));
    }

    public Long getSeatLockTtlSeconds(Long concertId, Long scheduleId, Long seatId) {
        String key = RedisKeyGenerator.seatLockKey(concertId, scheduleId, seatId);
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        if (ttl == null || ttl <= 0) {
            return null;
        }
        return ttl;
    }

    public int countUserHeldSeats(Long concertId, Long scheduleId, String userId) {
        String holdSetKey = RedisKeyGenerator.seatUserHoldsKey(concertId, scheduleId, userId);
        pruneStaleSeatReferences(concertId, scheduleId, userId, holdSetKey);
        Long holdCount = redisTemplate.opsForSet().size(holdSetKey);
        if (holdCount != null && holdCount > 0) {
            return holdCount.intValue();
        }
        if (holdCount != null && holdCount == 0L) {
            // 기존 스캔 기반 데이터가 남아있는 경우를 위한 호환성 복구
            Set<String> keys = scanKeys("seat:concert:" + concertId + ":schedule:" + scheduleId + ":*");
            if (keys == null || keys.isEmpty()) {
                return 0;
            }
            int recovered = 0;
            for (String key : keys) {
                SeatHold hold = SeatHold.parse(redisTemplate.opsForValue().get(key));
                if (hold == null || !Objects.equals(hold.userId(), userId)) {
                    continue;
                }
                Long seatId = parseSeatId(key);
                if (seatId != null) {
                    redisTemplate.opsForSet().add(holdSetKey, String.valueOf(seatId));
                }
                recovered++;
            }
            return recovered;
        }
        return 0;
    }

    public int releaseUserHeldSeats(Long concertId, Long scheduleId, String userId) {
        String holdSetKey = RedisKeyGenerator.seatUserHoldsKey(concertId, scheduleId, userId);
        Set<String> seatIds = redisTemplate.opsForSet().members(holdSetKey);

        if (seatIds != null && !seatIds.isEmpty()) {
            List<String> keys = new ArrayList<>(List.of(holdSetKey));
            List<String> args = new ArrayList<>(List.of(userId));
            for (String seatId : seatIds) {
                try {
                    keys.add(RedisKeyGenerator.seatLockKey(concertId, scheduleId, Long.parseLong(seatId)));
                    args.add(seatId);
                } catch (NumberFormatException e) {
                    redisTemplate.opsForSet().remove(holdSetKey, seatId);
                }
            }
            Long released = redisTemplate.execute(
                    new DefaultRedisScript<>(RELEASE_ALL_SCRIPT, Long.class), keys, args.toArray());
            return released == null ? 0 : released.intValue();
        }

        int released = 0;
        // 기존 스캔 기반 데이터가 남아있는 경우를 위한 호환성 해제
        Set<String> keys = scanKeys("seat:concert:" + concertId + ":schedule:" + scheduleId + ":*");
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        for (String key : keys) {
            Long seatId = parseSeatId(key);
            if (seatId == null) {
                continue;
            }
            SeatHold hold = getSeatHold(concertId, scheduleId, seatId);
            if (hold != null && hold.userId().equals(userId)
                    && releaseSeatHold(concertId, scheduleId, seatId, hold)) {
                released++;
            }
        }
        return released;
    }

    public long decrementSeatActiveFloorZero(Long concertId, Long scheduleId) {
        String activeKey = RedisKeyGenerator.seatActiveKey(concertId, scheduleId);
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(DECR_ACTIVE_FLOOR_ZERO_SCRIPT);
        script.setResultType(Long.class);
        Long result = redisTemplate.execute(script, List.of(activeKey));
        return result == null ? 0L : result;
    }

    /** Removes the seat from the user's hold set unless the user owns the seat at that moment. */
    public void removeSeatFromUserHolds(Long concertId, Long scheduleId, Long seatId, String userId) {
        String key = RedisKeyGenerator.seatLockKey(concertId, scheduleId, seatId);
        String holdSetKey = RedisKeyGenerator.seatUserHoldsKey(concertId, scheduleId, userId);
        removeHoldIfNotOwner(key, holdSetKey, userId, String.valueOf(seatId));
    }

    private void removeHoldIfNotOwner(String key, String holdSetKey, String userId, String seatIdRaw) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(REMOVE_HOLD_IF_NOT_OWNER_SCRIPT);
        script.setResultType(Long.class);
        redisTemplate.execute(script, List.of(key, holdSetKey), userId, seatIdRaw);
    }

    private void pruneStaleSeatReferences(Long concertId, Long scheduleId, String userId, String holdSetKey) {
        Set<String> seatIds = redisTemplate.opsForSet().members(holdSetKey);
        if (seatIds == null || seatIds.isEmpty()) {
            return;
        }
        for (String seatIdRaw : seatIds) {
            String key = seatLockKeyPrefix(concertId, scheduleId) + seatIdRaw;
            removeHoldIfNotOwner(key, holdSetKey, userId, seatIdRaw);
        }
    }

    private String seatLockKeyPrefix(Long concertId, Long scheduleId) {
        return "seat:concert:" + concertId + ":schedule:" + scheduleId + ":seatId:";
    }

    private Long parseSeatId(String seatKey) {
        String token = ":seatId:";
        int idx = seatKey.lastIndexOf(token);
        if (idx < 0) {
            return null;
        }
        String raw = seatKey.substring(idx + token.length());
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Set<String> scanKeys(String pattern) {
        return redisTemplate.execute((RedisConnection connection) -> {
            Set<String> keys = new HashSet<>();
            ScanOptions options = ScanOptions.scanOptions().match(pattern).count(1000).build();
            try (Cursor<byte[]> cursor = connection.scan(options)) {
                while (cursor.hasNext()) {
                    keys.add(new String(cursor.next(), StandardCharsets.UTF_8));
                }
            }
            return keys;
        });
    }
}
