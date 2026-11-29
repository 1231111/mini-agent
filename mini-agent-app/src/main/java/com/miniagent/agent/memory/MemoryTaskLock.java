package com.miniagent.agent.memory;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Renewable cross-replica memory leases, with ownership checks before durable commits. */
@Component
public class MemoryTaskLock {
    private static final Logger log = LoggerFactory.getLogger(MemoryTaskLock.class);
    private static final String KEY_PREFIX = "miniagent:memory:lock:";
    private static final DefaultRedisScript<Long> UNLOCK_IF_OWNER = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end return 0", Long.class);
    private static final DefaultRedisScript<Long> RENEW_IF_OWNER = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('PEXPIRE', KEYS[1], ARGV[2]) end return 0", Long.class);

    @Autowired(required = false) private StringRedisTemplate redis;
    @Value("${agent.replica.mode:local}") private String replicaMode = "local";
    private final ConcurrentHashMap<String, Lease> held = new ConcurrentHashMap<>();
    private static final ThreadLocal<Map<String, Lease>> CURRENT = ThreadLocal.withInitial(HashMap::new);
    private final ScheduledExecutorService renewer = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "memory-lease-renewal"); thread.setDaemon(true); return thread;
    });

    public boolean tryLock(String name, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) throw new IllegalArgumentException("Positive lease TTL required");
        if ("redis".equalsIgnoreCase(replicaMode) && redis == null) {
            throw new IllegalStateException("MEMORY_DISTRIBUTED_LOCK_UNAVAILABLE: Redis is required");
        }
        Lease lease = new Lease(this, name, ttl);
        if (CURRENT.get().containsKey(name)) return false;
        if (held.putIfAbsent(name, lease) != null) return false;
        try {
            if (redis != null && !Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(KEY_PREFIX + name, lease.token, ttl))) {
                held.remove(name, lease); return false;
            }
            CURRENT.get().put(name, lease);
            if (redis != null) {
                long interval = Math.max(10, ttl.toMillis() / 3);
                lease.renewal = renewer.scheduleWithFixedDelay(() -> renew(lease), interval, interval, TimeUnit.MILLISECONDS);
            }
            return true;
        } catch (RuntimeException unavailable) {
            held.remove(name, lease);
            throw new IllegalStateException("MEMORY_DISTRIBUTED_LOCK_UNAVAILABLE", unavailable);
        }
    }

    private void renew(Lease lease) {
        if (lease.lost || held.get(lease.name) != lease) return;
        try {
            if (!lease.thread.isAlive() || (redis != null && !Long.valueOf(1).equals(redis.execute(
                    RENEW_IF_OWNER, List.of(KEY_PREFIX + lease.name), lease.token, String.valueOf(lease.ttl.toMillis()))))) {
                lease.lost = true;
                if (lease.renewal != null) lease.renewal.cancel(false);
                if (!lease.thread.isAlive()) held.remove(lease.name, lease);
            }
        } catch (RuntimeException failure) {
            // Uncertain ownership is lost ownership; never resurrect a lease after an outage.
            lease.lost = true;
            log.warn("Memory lease lost: name={}", lease.name, failure);
        }
    }

    public void assertHeld(String name) {
        Lease lease = CURRENT.get().get(name);
        if (lease == null || lease.owner != this) throw new IllegalStateException("MEMORY_LEASE_NOT_HELD: " + name);
        check(lease);
    }

    private void check(Lease lease) {
        if (redis != null) renew(lease);
        if (lease.lost || held.get(lease.name) != lease || !lease.thread.isAlive()) {
            throw new IllegalStateException("MEMORY_LEASE_LOST: " + lease.name);
        }
    }

    /** Enlist the exact token held now; closing/replacing a lease cannot bypass beforeCommit. */
    public static void guardCurrentTransaction() {
        List<Lease> leases = new ArrayList<>(CURRENT.get().values());
        for (Lease lease : leases) lease.owner.check(lease);
        if (!leases.isEmpty() && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) {
                    for (Lease lease : leases) lease.owner.check(lease);
                }
            });
        }
    }

    public void unlock(String name) {
        Lease lease = CURRENT.get().get(name);
        if (lease == null || lease.owner != this) return;
        CURRENT.get().remove(name);
        if (CURRENT.get().isEmpty()) CURRENT.remove();
        if (lease.renewal != null) lease.renewal.cancel(false);
        held.remove(name, lease);
        if (redis != null) {
            try { redis.execute(UNLOCK_IF_OWNER, List.of(KEY_PREFIX + name), lease.token); }
            catch (RuntimeException failure) { log.warn("Memory unlock failed; lease will expire: name={}", name, failure); }
        }
    }

    @PreDestroy void close() { renewer.shutdownNow(); }

    private static final class Lease {
        private final MemoryTaskLock owner;
        private final String name;
        private final String token = UUID.randomUUID().toString();
        private final Duration ttl;
        private final Thread thread = Thread.currentThread();
        private volatile boolean lost;
        private volatile ScheduledFuture<?> renewal;
        private Lease(MemoryTaskLock owner, String name, Duration ttl) { this.owner = owner; this.name = name; this.ttl = ttl; }
    }
}
