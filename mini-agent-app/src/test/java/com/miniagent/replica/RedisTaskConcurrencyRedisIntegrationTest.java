package com.miniagent.replica;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in integration test for shared task locks and renewable leases on real Redis. */
class RedisTaskConcurrencyRedisIntegrationTest {
    private static final String OPT_IN = "MINIAGENT_REDIS_TEST";
    private static final String HOST = "SCHEMA_REDIS_TEST_HOST";
    private static final String PORT = "SCHEMA_REDIS_TEST_PORT";
    private static final String PASSWORD = "SCHEMA_REDIS_TEST_PASSWORD";
    private static final long TEST_LEASE_TTL_SECONDS = 4;
    private static final long BEFORE_RENEWAL_DELAY_MILLIS = 1_000;
    private static final long EXPIRY_TOLERANCE_MILLIS = 250;

    private LettuceConnectionFactory firstFactory;
    private LettuceConnectionFactory secondFactory;
    private StringRedisTemplate firstRedis;
    private StringRedisTemplate secondRedis;
    private RedisTaskConcurrency first;
    private RedisTaskConcurrency second;
    private String sessionId;
    private String competingSessionId;
    private String firstToken;
    private String secondToken;
    private String replacementToken;
    private long userId;

    @Test
    void twoInstancesShareLocksAndQuotaRenewalThenObserveNaturalExpiryAndFencing() throws Exception {
        sessionId = "redis-it-session-" + UUID.randomUUID();
        competingSessionId = "redis-it-competitor-" + UUID.randomUUID();
        firstToken = UUID.randomUUID().toString();
        secondToken = UUID.randomUUID().toString();
        replacementToken = UUID.randomUUID().toString();
        userId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);

        String sessionKey = ReplicaLockKeys.sessionRunKey(sessionId);
        String userQuotaKey = ReplicaLockKeys.userRunningKey(userId);
        Throwable primaryFailure = null;
        try {
            connectIfOptedIn();
            assertThat(first.tryLockSession(sessionId, firstToken)).isTrue();
            assertThat(second.tryLockSession(sessionId, secondToken)).isFalse();
            assertThat(secondRedis.opsForValue().get(sessionKey)).isEqualTo(firstToken);
            assertThat(first.inspectSessionLease(sessionId)).isEqualTo(RedisTaskConcurrency.SessionLeaseState.PRESENT);
            assertThat(second.inspectSessionLease(sessionId)).isEqualTo(RedisTaskConcurrency.SessionLeaseState.PRESENT);

            // A different session may hold a lock while competing for the same
            // user's one active-run slot. Redis Lua performs this check atomically.
            assertThat(second.tryLockSession(competingSessionId, secondToken)).isTrue();
            assertThat(first.tryOccupyUserQuota(userId, sessionId, firstToken, 1)).isTrue();
            assertThat(second.tryOccupyUserQuota(userId, competingSessionId, secondToken, 1)).isFalse();
            assertThat(secondRedis.opsForZSet().zCard(userQuotaKey)).isEqualTo(1L);

            long sessionTtlBeforeRenewal = requiredTtlMillis(secondRedis, sessionKey);
            long originalExpiry = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(sessionTtlBeforeRenewal);
            requiredTtlMillis(secondRedis, userQuotaKey);
            Thread.sleep(BEFORE_RENEWAL_DELAY_MILLIS);
            long sessionTtlImmediatelyBeforeRenewal = requiredTtlMillis(secondRedis, sessionKey);
            long quotaTtlImmediatelyBeforeRenewal = requiredTtlMillis(secondRedis, userQuotaKey);

            assertThat(first.renewSessionLock(sessionId, firstToken)).isTrue();
            assertThat(second.renewSessionLock(competingSessionId, secondToken)).isTrue();
            long sessionTtlAfterRenewal = requiredTtlMillis(secondRedis, sessionKey);
            long quotaTtlAfterRenewal = requiredTtlMillis(secondRedis, userQuotaKey);
            assertThat(sessionTtlAfterRenewal).isGreaterThan(
                    sessionTtlImmediatelyBeforeRenewal + BEFORE_RENEWAL_DELAY_MILLIS / 2);
            assertThat(quotaTtlAfterRenewal).isGreaterThan(
                    quotaTtlImmediatelyBeforeRenewal + BEFORE_RENEWAL_DELAY_MILLIS / 2);

            Double renewedQuotaDeadline = secondRedis.opsForZSet().score(userQuotaKey, firstToken);
            assertThat(renewedQuotaDeadline).isNotNull()
                    .isGreaterThan(System.currentTimeMillis()
                            + TimeUnit.SECONDS.toMillis(TEST_LEASE_TTL_SECONDS) - 500);

            long renewedExpiry = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(sessionTtlAfterRenewal);

            // Cross the first TTL boundary. The renewed key must still exclude a
            // second owner, and the renewed sorted-set lease must still consume quota.
            sleepUntil(originalExpiry + TimeUnit.MILLISECONDS.toNanos(EXPIRY_TOLERANCE_MILLIS));
            assertThat(first.inspectSessionLease(sessionId)).isEqualTo(RedisTaskConcurrency.SessionLeaseState.PRESENT);
            assertThat(second.tryLockSession(sessionId, secondToken)).isFalse();
            assertThat(second.tryOccupyUserQuota(userId, competingSessionId, secondToken, 1)).isFalse();
            assertThat(secondRedis.opsForZSet().zCard(userQuotaKey)).isEqualTo(1L);
            assertThat(second.renewSessionLock(competingSessionId, secondToken)).isTrue();

            // No further renewal is issued. Redis must eventually expire both the
            // lock and the quota key; explicit false is observed before reassignment.
            sleepUntil(renewedExpiry + TimeUnit.MILLISECONDS.toNanos(EXPIRY_TOLERANCE_MILLIS));
            assertThat(second.inspectSessionLease(sessionId)).isEqualTo(RedisTaskConcurrency.SessionLeaseState.ABSENT);
            assertThat(second.tryOccupyUserQuota(userId, competingSessionId, secondToken, 1)).isTrue();

            // Transfer the same session to a new token after natural expiry. The
            // former owner must neither renew nor unlock this replacement.
            second.releaseUserQuota(userId, competingSessionId, secondToken);
            second.unlockSession(competingSessionId, secondToken);
            assertThat(second.tryLockSession(sessionId, replacementToken)).isTrue();

            // A stale owner cannot renew or unlock the replacement's lease.
            assertThat(first.renewSessionLock(sessionId, firstToken)).isFalse();
            first.unlockSession(sessionId, firstToken);
            assertThat(secondRedis.opsForValue().get(sessionKey)).isEqualTo(replacementToken);
            assertThat(second.inspectSessionLease(sessionId)).isEqualTo(RedisTaskConcurrency.SessionLeaseState.PRESENT);
            assertThat(second.tryOccupyUserQuota(userId, sessionId, replacementToken, 1)).isTrue();

            Double replacementQuotaDeadline = secondRedis.opsForZSet().score(userQuotaKey, replacementToken);
            assertThat(replacementQuotaDeadline).isNotNull();
            first.releaseUserQuota(userId, sessionId, firstToken);
            assertThat(first.tryOccupyUserQuota(userId, sessionId, firstToken, 1)).isFalse();
            assertThat(secondRedis.opsForZSet().score(userQuotaKey, replacementToken))
                    .isEqualTo(replacementQuotaDeadline);
            assertThat(secondRedis.opsForZSet().zCard(userQuotaKey)).isEqualTo(1L);

            assertUnavailableRedisIsUnknown();
        } catch (Throwable failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            cleanup(primaryFailure);
        }
    }

    private void connectIfOptedIn() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv(OPT_IN)),
                "Redis integration requires explicit MINIAGENT_REDIS_TEST=true opt-in");
        String host = System.getenv(HOST);
        String rawPort = System.getenv(PORT);
        if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
            throw new IllegalArgumentException(HOST + " must explicitly name a loopback host when " + OPT_IN + "=true");
        }
        if (rawPort == null || !rawPort.matches("[0-9]{1,5}")) {
            throw new IllegalArgumentException(PORT + " must explicitly name a numeric port when " + OPT_IN + "=true");
        }
        int port = Integer.parseInt(rawPort);
        if (port < 1 || port > 65_535) throw new IllegalArgumentException("Redis test port is out of range");

        firstFactory = newFactory(host, port, System.getenv(PASSWORD));
        secondFactory = newFactory(host, port, System.getenv(PASSWORD));
        firstRedis = new StringRedisTemplate(firstFactory);
        secondRedis = new StringRedisTemplate(secondFactory);
        firstRedis.afterPropertiesSet();
        secondRedis.afterPropertiesSet();
        try (RedisConnection connection = firstRedis.getConnectionFactory().getConnection()) {
            assertThat(connection.ping()).isEqualTo("PONG");
        }
        try (RedisConnection connection = secondRedis.getConnectionFactory().getConnection()) {
            assertThat(connection.ping()).isEqualTo("PONG");
        }

        ReplicaProperties firstProperties = properties();
        ReplicaProperties secondProperties = properties();
        first = concurrency(firstRedis, firstProperties);
        second = concurrency(secondRedis, secondProperties);
    }

    private static LettuceConnectionFactory newFactory(String host, int port, String password) {
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(host, port);
        if (password != null && !password.isBlank()) configuration.setPassword(RedisPassword.of(password));
        LettuceConnectionFactory factory = new LettuceConnectionFactory(configuration, boundedClient(Duration.ofSeconds(2)));
        try {
            factory.afterPropertiesSet();
            return factory;
        } catch (RuntimeException failure) {
            factory.destroy();
            throw failure;
        }
    }

    private static void assertUnavailableRedisIsUnknown() throws IOException {
        try (ServerSocket reservation = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            // Hold the loopback TCP port without an acceptor. The TCP handshake may
            // complete, but no Redis protocol response can arrive; this avoids a
            // close-then-connect port reuse race and never targets another service.
            RedisStandaloneConfiguration unavailableConfiguration =
                    new RedisStandaloneConfiguration("127.0.0.1", reservation.getLocalPort());
            LettuceClientConfiguration client = boundedClient(Duration.ofMillis(500));
            LettuceConnectionFactory unavailableFactory =
                    new LettuceConnectionFactory(unavailableConfiguration, client);
            try {
                unavailableFactory.afterPropertiesSet();
                StringRedisTemplate unavailableRedis = new StringRedisTemplate(unavailableFactory);
                unavailableRedis.afterPropertiesSet();
                RedisTaskConcurrency unavailable = concurrency(unavailableRedis, properties());
                assertThat(unavailable.inspectSessionLease("redis-it-unavailable-" + UUID.randomUUID()))
                        .isEqualTo(RedisTaskConcurrency.SessionLeaseState.UNKNOWN);
            } finally {
                unavailableFactory.destroy();
            }
        }
    }

    private static LettuceClientConfiguration boundedClient(Duration commandTimeout) {
        return LettuceClientConfiguration.builder()
                .commandTimeout(commandTimeout)
                .shutdownTimeout(Duration.ofSeconds(1))
                .clientOptions(ClientOptions.builder().socketOptions(SocketOptions.builder()
                        .connectTimeout(Duration.ofSeconds(2)).build()).build())
                .build();
    }

    private static ReplicaProperties properties() {
        ReplicaProperties properties = new ReplicaProperties();
        properties.setMode("redis");
        properties.setRunLockTtlSeconds(TEST_LEASE_TTL_SECONDS);
        return properties;
    }

    private static RedisTaskConcurrency concurrency(StringRedisTemplate redis, ReplicaProperties properties) {
        RedisTaskConcurrency concurrency = new RedisTaskConcurrency();
        ReflectionTestUtils.setField(concurrency, "redis", redis);
        ReflectionTestUtils.setField(concurrency, "properties", properties);
        return concurrency;
    }

    private static long requiredTtlMillis(StringRedisTemplate redis, String key) {
        Long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(ttl).as("Redis key %s has a live TTL", key).isNotNull().isPositive();
        return ttl;
    }

    private static void sleepUntil(long deadlineNanos) throws InterruptedException {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining > 0) TimeUnit.NANOSECONDS.sleep(remaining);
    }

    private static void cleanupOwnLease(RedisTaskConcurrency owner, String session,
                                       long user, String token) {
        if (owner == null || session == null || token == null) return;
        owner.releaseUserQuota(user, session, token);
        owner.unlockSession(session, token);
    }

    private void cleanup(Throwable primaryFailure) {
        RuntimeException cleanupFailure = null;
        for (Runnable cleanup : new Runnable[]{
                () -> cleanupOwnLease(first, sessionId, userId, firstToken),
                () -> cleanupOwnLease(second, sessionId, userId, secondToken),
                () -> cleanupOwnLease(second, sessionId, userId, replacementToken),
                () -> cleanupOwnLease(second, competingSessionId, userId, secondToken),
                () -> { if (firstFactory != null) firstFactory.destroy(); },
                () -> { if (secondFactory != null) secondFactory.destroy(); }
        }) {
            try {
                cleanup.run();
            } catch (RuntimeException failure) {
                if (cleanupFailure == null) cleanupFailure = failure;
                else cleanupFailure.addSuppressed(failure);
            }
        }
        if (cleanupFailure != null) {
            if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
            else throw cleanupFailure;
        }
    }
}
