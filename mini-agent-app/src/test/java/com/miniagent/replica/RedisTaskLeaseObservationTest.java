package com.miniagent.replica;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RedisTaskLeaseObservationTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private RedisTaskConcurrency concurrency;

    @BeforeEach
    void setUp() {
        concurrency = new RedisTaskConcurrency();
        ReflectionTestUtils.setField(concurrency, "redis", redis);
    }

    @Test
    void onlyExplicitFalseIsEvidenceThatLeaseIsAbsent() {
        when(redis.hasKey(ReplicaLockKeys.sessionRunKey("session"))).thenReturn(true, false, null);

        assertThat(concurrency.inspectSessionLease("session")).isEqualTo(RedisTaskConcurrency.SessionLeaseState.PRESENT);
        assertThat(concurrency.inspectSessionLease("session")).isEqualTo(RedisTaskConcurrency.SessionLeaseState.ABSENT);
        assertThat(concurrency.inspectSessionLease("session")).isEqualTo(RedisTaskConcurrency.SessionLeaseState.UNKNOWN);
    }

    @Test
    void redisFailureIsUnknownAndNeverProofOfAbsence() {
        when(redis.hasKey(anyString())).thenThrow(new IllegalStateException("Redis unavailable"));

        assertThat(concurrency.inspectSessionLease("session")).isEqualTo(RedisTaskConcurrency.SessionLeaseState.UNKNOWN);
    }

    @Test
    void malformedSessionDoesNotGrantAuthorityToRecoverARun() {
        assertThat(concurrency.inspectSessionLease(null)).isEqualTo(RedisTaskConcurrency.SessionLeaseState.UNKNOWN);
        assertThat(concurrency.inspectSessionLease(" ")).isEqualTo(RedisTaskConcurrency.SessionLeaseState.UNKNOWN);
        verifyNoInteractions(redis);
    }
}
