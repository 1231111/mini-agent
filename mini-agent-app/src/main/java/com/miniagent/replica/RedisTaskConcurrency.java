package com.miniagent.replica;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 跨实例：用户并发任务名额 + 会话运行锁（持有者 token，可续期）。
 */
@Component
@ConditionalOnProperty(name = "agent.replica.mode", havingValue = "redis")
public class RedisTaskConcurrency {

    private static final Logger log = LoggerFactory.getLogger(RedisTaskConcurrency.class);
    public enum SessionLeaseState { PRESENT, ABSENT, UNKNOWN }

    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private ReplicaProperties properties;
    /** 本 JVM 持有的 session → lockToken */
    private final ConcurrentHashMap<String, String> heldSessionTokens = new ConcurrentHashMap<>();
    /** Updated only while holding the corresponding heldSessionTokens compute lock. */
    private final ConcurrentHashMap<String, Long> heldSessionAcquisitions = new ConcurrentHashMap<>();
    private final AtomicLong sessionAcquisitionSequence = new AtomicLong();
    /** 本 JVM 持有的 session → 用户配额租约。 */
    private final ConcurrentHashMap<String, HeldLease> heldSessionLeases =
            new ConcurrentHashMap<>();

    private record HeldLease(String fencingToken, long userId) {
    }

    private static final DefaultRedisScript<Long> OCCUPY_USER_QUOTA = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[2]) ~= ARGV[4] then
              return 0
            end
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
            if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[3]) then
              return 0
            end
            redis.call('ZADD', KEYS[1], ARGV[2], ARGV[4])
            redis.call('EXPIRE', KEYS[1], ARGV[5])
            redis.call('EXPIRE', KEYS[2], ARGV[5])
            return 1
            """, Long.class);

    private static final DefaultRedisScript<Long> RELEASE_USER_QUOTA = new DefaultRedisScript<>(
            """
            redis.call('ZREM', KEYS[1], ARGV[1])
            if redis.call('ZCARD', KEYS[1]) == 0 then
              redis.call('DEL', KEYS[1])
            end
            return 1
            """, Long.class);

    private static final DefaultRedisScript<Long> UNLOCK_IF_OWNER = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private static final DefaultRedisScript<Long> RENEW_IF_OWNER = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('EXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """, Long.class);

    private static final DefaultRedisScript<Long> RENEW_LEASES_IF_OWNER =
            new DefaultRedisScript<>(
                    """
                    if redis.call('GET', KEYS[1]) == ARGV[1] then
                      redis.call('EXPIRE', KEYS[1], ARGV[2])
                      redis.call('ZADD', KEYS[2], ARGV[3], ARGV[4])
                      redis.call('EXPIRE', KEYS[2], ARGV[2])
                      return 1
                    end
                    return 0
                    """, Long.class);

    public boolean tryOccupyUserQuota(
            long userId, String sessionId, String fencingToken, int maxPerUser) {
        if (sessionId == null || sessionId.isBlank()
                || fencingToken == null || fencingToken.isBlank()
                || !fencingToken.equals(heldSessionTokens.get(sessionId))) {
            return false;
        }
        long ttlSeconds = configuredRunLockTtlSeconds();
        long now = System.currentTimeMillis();
        Long ok = redis.execute(OCCUPY_USER_QUOTA,
                List.of(ReplicaLockKeys.userRunningKey(userId), ReplicaLockKeys.sessionRunKey(sessionId)),
                String.valueOf(now),
                String.valueOf(now + Duration.ofSeconds(ttlSeconds).toMillis()),
                String.valueOf(maxPerUser),
                fencingToken,
                String.valueOf(ttlSeconds));
        if (ok != null && ok == 1L) {
            AtomicBoolean installed = new AtomicBoolean();
            // A successful Redis reply may arrive after this JVM admitted a new
            // token. Never let that old reply replace the new quota renewer.
            heldSessionTokens.computeIfPresent(sessionId, (ignored, currentToken) -> {
                if (fencingToken.equals(currentToken)) {
                    heldSessionLeases.put(sessionId, new HeldLease(fencingToken, userId));
                    installed.set(true);
                }
                return currentToken;
            });
            return installed.get();
        }
        return false;
    }

    public void releaseUserQuota(
            long userId, String sessionId, String fencingToken) {
        if (sessionId == null || sessionId.isBlank()
                || fencingToken == null || fencingToken.isBlank()) {
            return;
        }
        heldSessionLeases.remove(sessionId, new HeldLease(fencingToken, userId));
        redis.execute(RELEASE_USER_QUOTA,
                List.of(ReplicaLockKeys.userRunningKey(userId)),
                fencingToken);
    }

    public boolean tryLockSession(String sessionId, String fencingToken) {
        if (sessionId == null || sessionId.isBlank()
                || fencingToken == null || fencingToken.isBlank()) {
            return false;
        }
        long acquisition = sessionAcquisitionSequence.incrementAndGet();
        Boolean ok = redis.opsForValue().setIfAbsent(
                ReplicaLockKeys.sessionRunKey(sessionId),
                fencingToken,
                Duration.ofSeconds(configuredRunLockTtlSeconds()));
        if (Boolean.TRUE.equals(ok)) {
            AtomicBoolean installed = new AtomicBoolean();
            heldSessionTokens.compute(sessionId, (ignored, currentToken) -> {
                Long currentAcquisition = heldSessionAcquisitions.get(sessionId);
                if (currentAcquisition == null || currentAcquisition < acquisition) {
                    heldSessionAcquisitions.put(sessionId, acquisition);
                    installed.set(true);
                    return fencingToken;
                }
                return currentToken;
            });
            if (!installed.get()) {
                // SET NX may succeed but its response can arrive after its TTL
                // and a replacement's response. Never overwrite or unlock that
                // newer owner. Also clean our own token if it is still durable.
                redis.execute(UNLOCK_IF_OWNER,
                        List.of(ReplicaLockKeys.sessionRunKey(sessionId)), fencingToken);
            }
            return installed.get();
        }
        return false;
    }

    /** 仅当本 JVM 仍持有该锁时续期；丢失则 false（应中止 Planner）。 */
    public boolean renewSessionLock(String sessionId, String fencingToken) {
        if (sessionId == null || fencingToken == null || fencingToken.isBlank()) {
            return false;
        }
        String token = heldSessionTokens.get(sessionId);
        if (!fencingToken.equals(token)) {
            return false;
        }
        long ttlSeconds = configuredRunLockTtlSeconds();
        HeldLease lease = heldSessionLeases.get(sessionId);
        if (lease != null && token.equals(lease.fencingToken())) {
            long expiresAt = System.currentTimeMillis()
                    + Duration.ofSeconds(ttlSeconds).toMillis();
            Long ok = redis.execute(RENEW_LEASES_IF_OWNER,
                    List.of(
                            ReplicaLockKeys.sessionRunKey(sessionId),
                            ReplicaLockKeys.userRunningKey(lease.userId())),
                    token,
                    String.valueOf(ttlSeconds),
                    String.valueOf(expiresAt),
                    fencingToken);
            return ok != null && ok == 1L;
        }
        Long ok = redis.execute(RENEW_IF_OWNER,
                List.of(ReplicaLockKeys.sessionRunKey(sessionId)),
                token,
                String.valueOf(ttlSeconds));
        return ok != null && ok == 1L;
    }

    public void unlockSession(String sessionId, String fencingToken) {
        if (sessionId == null || fencingToken == null || fencingToken.isBlank()) {
            return;
        }
        heldSessionTokens.computeIfPresent(sessionId, (ignored, currentToken) -> {
            if (!fencingToken.equals(currentToken)) return currentToken;
            heldSessionAcquisitions.remove(sessionId);
            return null;
        });
        redis.execute(UNLOCK_IF_OWNER,
                List.of(ReplicaLockKeys.sessionRunKey(sessionId)), fencingToken);
    }

    public boolean isSessionLocked(String sessionId) {
        return sessionId != null
                && !sessionId.isBlank()
                && Boolean.TRUE.equals(redis.hasKey(
                        ReplicaLockKeys.sessionRunKey(sessionId)));
    }

    /** Absence is authority to recover a run; a failed or null Redis reply never proves absence. */
    public SessionLeaseState inspectSessionLease(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return SessionLeaseState.UNKNOWN;
        try {
            Boolean present = redis.hasKey(ReplicaLockKeys.sessionRunKey(sessionId));
            if (present == null) {
                log.warn("Cannot determine task-run lease state session={}: Redis returned no result", sessionId);
                return SessionLeaseState.UNKNOWN;
            }
            return present ? SessionLeaseState.PRESENT : SessionLeaseState.ABSENT;
        } catch (RuntimeException unavailable) {
            log.warn("Cannot determine task-run lease state session={}", sessionId, unavailable);
            return SessionLeaseState.UNKNOWN;
        }
    }

    /**
     * Reads the durable fencing token for the currently owned session run.
     *
     * <p>This deliberately reads Redis rather than the JVM ownership map: a
     * cancel request may be handled by a different application replica.  An
     * empty result means there is no current run and callers must not create a
     * session-wide cancellation tombstone.</p>
     */
    public Optional<String> currentSessionToken(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String token = redis.opsForValue().get(ReplicaLockKeys.sessionRunKey(sessionId));
        return token == null || token.isBlank() ? Optional.empty() : Optional.of(token);
    }

    /** Configured lifetime of the current run-lock and quota lease. */
    public long runLockTtlMillis() {
        return Duration.ofSeconds(configuredRunLockTtlSeconds()).toMillis();
    }

    private long configuredRunLockTtlSeconds() {
        return Math.max(1L, properties.getRunLockTtlSeconds());
    }

    /** 测试可见：本机是否登记了该 session 锁 */
    public boolean holdsSessionLocally(String sessionId) {
        return heldSessionTokens.containsKey(sessionId);
    }

    Map<String, String> heldTokensView() {
        return Map.copyOf(heldSessionTokens);
    }
}
