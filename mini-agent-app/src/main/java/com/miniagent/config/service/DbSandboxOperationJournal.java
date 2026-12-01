package com.miniagent.config.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.managed.SandboxOperationJournal;
import com.miniagent.agent.sandbox.spi.*;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.DependsOn;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Durable provider operation journal. Every mutation and its append-only event
 * commit in REQUIRES_NEW; no timeout, lease expiry or restart grants resubmission.
 * This supplies persistence, not a provider, signing trust root or production gate.
 */
@Component
@DependsOnDatabaseInitialization
@DependsOn("postJpaSchemaMigrationBarrier")
public final class DbSandboxOperationJournal implements SandboxOperationJournal {
    static final int MAX_REQUEST_BYTES = 1_048_576;
    static final int MAX_RESPONSE_BYTES = 262_144;
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String COLUMNS = "execution_digest,idempotency_digest,request_digest,request_payload,request_payload_digest,"
            + "provider_id,descriptor_digest,acceptance_digest,provider_operation_id,execution_state,entry_version,cancellation_requested,"
            + "submission_json,observation_json,created_ms,updated_ms";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate committed;

    public DbSandboxOperationJournal(DataSource source, PlatformTransactionManager transactions) {
        jdbc = new JdbcTemplate(source);
        committed = new TransactionTemplate(transactions);
        committed.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        committed.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override public Reservation reserve(SandboxExecutionRequest request, ProviderBinding provider) {
        Objects.requireNonNull(request, "request"); Objects.requireNonNull(provider, "provider");
        String requestDigest = request.requestDigest();
        String payload = encode(request, MAX_REQUEST_BYTES);
        try {
            return committed.execute(tx -> {
                Optional<Entry> existing = findByIdempotency(request.identity());
                if (existing.isPresent()) return new Reservation(false, requireSame(existing.get(), request, provider));
                long now = System.currentTimeMillis();
                Entry entry = new Entry(0, State.RESERVED, request, provider, null, null, null, false,
                        Instant.ofEpochMilli(now), Instant.ofEpochMilli(now));
                jdbc.update("INSERT INTO agent_sandbox_execution (" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        executionDigest(request.identity()), idempotencyDigest(request.identity()), requestDigest,
                        payload, digest(payload), provider.providerId(), provider.descriptorSha256(), provider.acceptanceEvidenceSha256(),
                        null, entry.state().name(), entry.version(), false, null, null, now, now);
                appendEvent(entry, null, "RESERVED", null);
                return new Reservation(true, entry);
            });
        } catch (DuplicateKeyException lostReservation) {
            return committed.execute(tx -> {
                Entry winner = findByIdempotency(request.identity()).orElseThrow(() -> lostReservation);
                return new Reservation(false, requireSame(winner, request, provider));
            });
        }
    }

    @Override public Optional<Entry> find(SandboxExecutionIdentity identity) {
        Objects.requireNonNull(identity, "identity");
        return committed.execute(tx -> {
            List<Entry> rows = query("execution_digest=?", executionDigest(identity));
            if (rows.isEmpty()) return Optional.empty();
            Entry entry = rows.getFirst();
            if (!entry.request().identity().equals(identity)) throw new IllegalStateException("SANDBOX_JOURNAL_IDENTITY_MISMATCH");
            return Optional.of(entry);
        });
    }

    @Override public Entry markDispatchIntent(Entry expected) {
        return mutate(expected, "DISPATCH_INTENT", current -> {
            if (current.state() != State.RESERVED || current.cancellationRequested())
                throw new IllegalStateException("SANDBOX_DISPATCH_INTENT_ALREADY_USED");
            return next(current, State.DISPATCH_INTENT, current.submission(), current.observation(), false);
        }, null);
    }

    @Override public Entry recordSubmission(Entry expected, SandboxSubmission submission) {
        Objects.requireNonNull(submission, "submission");
        String evidence = encode(submission, MAX_RESPONSE_BYTES);
        return mutate(expected, "SUBMISSION", current -> {
            if (current.state() != State.DISPATCH_INTENT || current.submission() != null)
                throw new IllegalStateException("SANDBOX_SUBMISSION_ALREADY_RECORDED");
            State state = submission.disposition() == SandboxSubmission.Disposition.ACCEPTED ? State.SUBMITTED : State.UNKNOWN;
            return next(current, state, submission, current.observation(), current.cancellationRequested());
        }, evidence);
    }

    @Override public Entry recordObservation(Entry expected, SandboxProviderRegistry.VerifiedObservation verified) {
        Objects.requireNonNull(verified, "verified observation");
        SandboxOperationStatus status = Objects.requireNonNull(verified.status(), "verified status");
        String evidence = encode(status, MAX_RESPONSE_BYTES);
        return mutate(expected, "OBSERVATION", current -> {
            if (!current.request().requestDigest().equals(verified.request().requestDigest())
                    || !current.request().identity().equals(verified.request().identity())
                    || !current.provider().providerId().equals(verified.providerId())
                    || !current.provider().descriptorSha256().equals(verified.descriptorSha256())
                    || !current.provider().acceptanceEvidenceSha256().equals(verified.acceptanceEvidenceSha256()))
                throw new IllegalArgumentException("SANDBOX_OBSERVATION_TRUST_PIN_MISMATCH");
            if (current.state().definitive())
                throw new IllegalStateException("SANDBOX_OBSERVATION_STATE_CLOSED");
            // Provider transport timestamps are not signed and cannot veto a
            // later trusted receipt. Only compare authenticated receipt times.
            if (current.observation() != null && current.observation().receipt() != null && status.receipt() != null
                    && status.receipt().issuedAt().isBefore(current.observation().receipt().issuedAt()))
                throw new IllegalStateException("SANDBOX_STALE_OBSERVATION");
            if (current.observation() != null && current.observation().state() == SandboxExecutionState.RUNNING
                    && status.state() == SandboxExecutionState.QUEUED
                    || current.observation() != null && current.observation().state() == SandboxExecutionState.CLEANUP_UNKNOWN
                    && (status.state() == SandboxExecutionState.QUEUED || status.state() == SandboxExecutionState.RUNNING))
                throw new IllegalStateException("SANDBOX_STALE_OBSERVATION");
            if (current.providerOperationId() != null && status.operation() != null
                    && !current.providerOperationId().equals(status.operation().operationId()))
                throw new IllegalArgumentException("SANDBOX_OBSERVATION_OPERATION_MISMATCH");
            return next(current, State.valueOf(status.state().name()), current.submission(), status,
                    current.cancellationRequested());
        }, evidence);
    }

    @Override public Entry requestCancellation(Entry expected) {
        return mutate(expected, "CANCEL_INTENT", current -> {
            if (current.state().definitive()) throw new IllegalStateException("SANDBOX_OPERATION_ALREADY_CLOSED");
            if (current.cancellationRequested()) return current;
            return next(current, State.CANCEL_INTENT, current.submission(), current.observation(), true);
        }, null);
    }

    private Entry mutate(Entry expected, String event, Transition transition, String evidence) {
        Objects.requireNonNull(expected, "expected entry");
        return committed.execute(tx -> {
            List<Entry> rows = query("execution_digest=? FOR UPDATE", executionDigest(expected.request().identity()));
            if (rows.size() != 1) throw new IllegalStateException("SANDBOX_JOURNAL_ENTRY_MISSING");
            Entry current = requireSame(rows.getFirst(), expected.request(), expected.provider());
            if (current.version() != expected.version() || current.state() != expected.state()
                    || !current.createdAt().equals(expected.createdAt()))
                throw new IllegalStateException("SANDBOX_JOURNAL_STALE_VERSION");
            Entry next = transition.apply(current);
            if (next == current) return current;
            String submission = next.submission() == null ? null : encode(next.submission(), MAX_RESPONSE_BYTES);
            String observation = next.observation() == null ? null : encode(next.observation(), MAX_RESPONSE_BYTES);
            int updated = jdbc.update("UPDATE agent_sandbox_execution SET provider_operation_id=?,execution_state=?,entry_version=?,cancellation_requested=?,"
                            + "submission_json=?,observation_json=?,updated_ms=? WHERE execution_digest=? AND entry_version=? AND execution_state=?",
                    next.providerOperationId(), next.state().name(), next.version(), next.cancellationRequested(), submission, observation,
                    next.updatedAt().toEpochMilli(), executionDigest(current.request().identity()), current.version(), current.state().name());
            if (updated != 1) throw new IllegalStateException("SANDBOX_JOURNAL_STALE_VERSION");
            appendEvent(next, current.state(), event, evidence);
            return next;
        });
    }

    private void appendEvent(Entry entry, State before, String event, String evidence) {
        jdbc.update("INSERT INTO agent_sandbox_execution_event (execution_digest,event_sequence,event_type,from_state,to_state,"
                        + "evidence_json,evidence_digest,created_ms) VALUES (?,?,?,?,?,?,?,?)",
                executionDigest(entry.request().identity()), entry.version(), event, before == null ? null : before.name(),
                entry.state().name(), evidence, evidence == null ? null : digest(evidence), entry.updatedAt().toEpochMilli());
    }

    private Optional<Entry> findByIdempotency(SandboxExecutionIdentity identity) {
        List<Entry> rows = query("idempotency_digest=?", idempotencyDigest(identity));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    private List<Entry> query(String clause, String parameter) {
        return jdbc.query("SELECT " + COLUMNS + " FROM agent_sandbox_execution WHERE " + clause, (row, index) -> {
            String payload = row.getString("request_payload");
            if (!digest(payload).equals(row.getString("request_payload_digest")))
                throw new IllegalStateException("SANDBOX_REQUEST_PAYLOAD_DIGEST_MISMATCH");
            SandboxExecutionRequest request = decode(payload, SandboxExecutionRequest.class, MAX_REQUEST_BYTES);
            if (!request.requestDigest().equals(row.getString("request_digest"))
                    || !executionDigest(request.identity()).equals(row.getString("execution_digest"))
                    || !idempotencyDigest(request.identity()).equals(row.getString("idempotency_digest")))
                throw new IllegalStateException("SANDBOX_REQUEST_BINDING_MISMATCH");
            ProviderBinding provider = new ProviderBinding(row.getString("provider_id"), row.getString("descriptor_digest"), row.getString("acceptance_digest"));
            return new Entry(row.getLong("entry_version"), State.valueOf(row.getString("execution_state")), request, provider,
                    row.getString("provider_operation_id"),
                    decodeNullable(row.getString("submission_json"), SandboxSubmission.class),
                    decodeNullable(row.getString("observation_json"), SandboxOperationStatus.class), row.getBoolean("cancellation_requested"),
                    Instant.ofEpochMilli(row.getLong("created_ms")), Instant.ofEpochMilli(row.getLong("updated_ms")));
        }, parameter);
    }

    private static Entry requireSame(Entry entry, SandboxExecutionRequest request, ProviderBinding provider) {
        if (!entry.request().identity().equals(request.identity()) || !entry.request().requestDigest().equals(request.requestDigest())
                || !entry.provider().equals(provider)) throw new IllegalArgumentException("SANDBOX_IDEMPOTENCY_REQUEST_OR_TRUST_CONFLICT");
        return entry;
    }

    private static Entry next(Entry current, State state, SandboxSubmission submission, SandboxOperationStatus observation, boolean cancelled) {
        long now = Math.max(System.currentTimeMillis(), current.updatedAt().toEpochMilli());
        String operationId = current.providerOperationId();
        if (submission != null && submission.operation() != null) operationId = submission.operation().operationId();
        if (observation != null && observation.operation() != null) operationId = observation.operation().operationId();
        return new Entry(Math.addExact(current.version(), 1), state, current.request(), current.provider(), operationId, submission, observation,
                cancelled, current.createdAt(), Instant.ofEpochMilli(now));
    }

    private static String encode(Object value, int maximum) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(value);
            if (bytes.length > maximum) throw new IllegalArgumentException("SANDBOX_JOURNAL_PAYLOAD_TOO_LARGE");
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) { throw invalid; }
        catch (Exception invalid) { throw new IllegalArgumentException("SANDBOX_JOURNAL_PAYLOAD_INVALID", invalid); }
    }

    private static <T> T decode(String value, Class<T> type, int maximum) {
        if (value == null || value.getBytes(StandardCharsets.UTF_8).length > maximum)
            throw new IllegalStateException("SANDBOX_JOURNAL_STORED_PAYLOAD_INVALID");
        try { return JSON.readValue(value, type); }
        catch (Exception invalid) { throw new IllegalStateException("SANDBOX_JOURNAL_STORED_PAYLOAD_INVALID", invalid); }
    }

    private static <T> T decodeNullable(String value, Class<T> type) { return value == null ? null : decode(value, type, MAX_RESPONSE_BYTES); }
    private static String digest(String value) { return SandboxCanonicalizer.sha256(value.getBytes(StandardCharsets.UTF_8)); }
    public static String executionDigest(SandboxExecutionIdentity identity) {
        return digest(identity.tenantId() + "\n" + identity.ownerId() + "\n" + identity.sessionId() + "\n"
                + identity.executionId() + "\n" + identity.idempotencyKey());
    }
    private static String idempotencyDigest(SandboxExecutionIdentity identity) { return digest(identity.tenantId() + "\n" + identity.idempotencyKey()); }
    @FunctionalInterface private interface Transition { Entry apply(Entry current); }
}
