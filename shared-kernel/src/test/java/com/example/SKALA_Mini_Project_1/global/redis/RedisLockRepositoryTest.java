package com.example.SKALA_Mini_Project_1.global.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class RedisLockRepositoryTest {

    private RedisTemplate<String, String> redisTemplate;
    private SetOperations<String, String> setOperations;
    private ValueOperations<String, String> valueOperations;
    private RedisLockRepository repository;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(RedisTemplate.class);
        setOperations = mock(SetOperations.class);
        valueOperations = mock(ValueOperations.class);

        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        repository = new RedisLockRepository(redisTemplate);
    }

    @Test
    void countUserHeldSeatsPrunesStaleEntriesBeforeCounting() {
        String holdSetKey = "seat:user:holds:concert:1001:schedule:1001:user:4";
        when(setOperations.members(holdSetKey)).thenReturn(Set.of("1357", "1507"));
        when(setOperations.size(holdSetKey)).thenReturn(1L);

        int count = repository.countUserHeldSeats(1001L, 1001L, "4");

        assertThat(count).isEqualTo(1);
        verifyOwnerCheckedInScript("1357", holdSetKey);
        verifyOwnerCheckedInScript("1507", holdSetKey);
    }

    @Test
    void releaseUserHeldSeatsRemovesStaleEntriesEvenWhenSeatLocksExpired() {
        String holdSetKey = "seat:user:holds:concert:1001:schedule:1001:user:4";
        when(setOperations.members(holdSetKey)).thenReturn(Set.of("1357", "1507"));

        int released = repository.releaseUserHeldSeats(1001L, 1001L, "4");

        assertThat(released).isZero();
        verifyOwnerCheckedInScript("1357", holdSetKey);
        verifyOwnerCheckedInScript("1507", holdSetKey);
    }

    /** The owner check and the hold set removal must reach Redis as one script, not as separate commands (#50). */
    private void verifyOwnerCheckedInScript(String seatId, String holdSetKey) {
        verify(redisTemplate).execute(
                ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("seat:concert:1001:schedule:1001:seatId:" + seatId, holdSetKey)),
                eq("4"),
                eq(seatId));
        verify(setOperations, never()).remove(holdSetKey, seatId);
    }
}
