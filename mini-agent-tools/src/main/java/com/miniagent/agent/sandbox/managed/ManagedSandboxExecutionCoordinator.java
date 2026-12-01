package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.SandboxCanonicalizer;
import com.miniagent.agent.sandbox.spi.SandboxCapability;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.spi.SandboxExecutionReceipt;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxExecutionState;
import com.miniagent.agent.sandbox.spi.SandboxOperationHandle;
import com.miniagent.agent.sandbox.spi.SandboxOperationStatus;
import com.miniagent.agent.sandbox.spi.SandboxPlatform;
import com.miniagent.agent.sandbox.spi.SandboxProviderRegistry;
import com.miniagent.agent.sandbox.spi.SandboxProviderUnavailableException;
import com.miniagent.agent.sandbox.spi.SandboxSubmission;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/**
 * Durable, at-most-once dispatch orchestration for an explicitly selected local
 * micro-VM provider. This is not the legacy sandbox execution path and is not
 * automatically registered as a Spring component.
 *
 * <p>A reservation is never replayed, even if its owner crashed before dispatch.
 * Unknown storage, transport, cleanup or output outcomes retain quarantine. A
 * durable provider terminal fact alone is not business completion: only this
 * class can issue a CompletedExecution after independently reading its outputs.</p>
 *
 * <p>Polling has a strict count bound and a cooperative elapsed-time budget, with
 * no sleeps or unbounded retry loops. Providers, journals and output channels
 * must impose their own I/O deadlines; a synchronous SPI call cannot be forcibly
 * interrupted by this coordinator. This class alone is not a hard deadline or
 * production-isolation certification.</p>
 */
public final class ManagedSandboxExecutionCoordinator {
    private static final Duration DEFAULT_WAIT_BUDGET = Duration.ofSeconds(10);
    private static final int MAX_OUTPUT_PREVIEW_BYTES = 32 * 1024;
    private static final BooleanSupplier NEVER_CANCEL = () -> false;
    private static final Set<SandboxCapability> MANDATORY_CAPABILITIES = Set.of(
            SandboxCapability.DISPOSABLE_MICRO_VM, SandboxCapability.IMMUTABLE_INPUT_SNAPSHOT,
            SandboxCapability.BOUNDED_SCRATCH_STORAGE, SandboxCapability.NETWORK_ISOLATION,
            SandboxCapability.ENFORCED_CPU_LIMIT,
            SandboxCapability.ENFORCED_MEMORY_LIMIT, SandboxCapability.ENFORCED_PROCESS_LIMIT,
            SandboxCapability.ENFORCED_STORAGE_LIMIT, SandboxCapability.ENFORCED_TIMEOUT,
            SandboxCapability.ENFORCED_OUTPUT_LIMIT, SandboxCapability.DURABLE_OPERATION_STATUS,
            SandboxCapability.CANCELLATION_AND_CLEANUP, SandboxCapability.SIGNED_RECEIPTS);
    private final SandboxProviderRegistry registry;
    private final SandboxOperationJournal journal;
    private final SandboxInputVerifier inputVerifier;
    private final SandboxOutputVerifier outputVerifier;
    private final SandboxOperationJournal.ProviderBinding binding;
    private final int maximumObservations;

    public ManagedSandboxExecutionCoordinator(SandboxProviderRegistry registry,
                                               SandboxOperationJournal journal,
                                               SandboxInputVerifier inputVerifier,
                                               SandboxOutputVerifier outputVerifier,
                                               int maximumObservations) {
        this.registry = Objects.requireNonNull(registry, "an explicitly selected sandbox registry is required");
        this.journal = Objects.requireNonNull(journal, "a durable sandbox journal is required");
        this.inputVerifier = Objects.requireNonNull(inputVerifier, "an immutable sandbox input CAS verifier is required");
        this.outputVerifier = Objects.requireNonNull(outputVerifier, "an independent sandbox output channel is required");
        if (maximumObservations < 1 || maximumObservations > 32)
            throw new IllegalArgumentException("sandbox observation count must be between 1 and 32");
        this.maximumObservations = maximumObservations;
        SandboxPlatform host = SandboxPlatform.detectCurrent();
        if (!registry.descriptor().clientPlatforms().contains(host)
                || registry.descriptor().runnerPlatform() != host
                || registry.acceptanceEvidence().clientPlatform() != host
                || registry.acceptanceEvidence().runnerPlatform() != host
                || !SandboxExecutionProfiles.supports(registry.descriptor()))
            throw new SandboxProviderUnavailableException("managed execution requires an accepted local WASM or VM isolation profile on the current platform");
        binding = new SandboxOperationJournal.ProviderBinding(registry.descriptor().providerId(),
                SandboxCanonicalizer.descriptorDigest(registry.descriptor()),
                registry.acceptanceEvidence().signedEvidenceDigest());
    }

    public Result execute(SandboxExecutionRequest request) {
        return execute(request, NEVER_CANCEL, DEFAULT_WAIT_BUDGET);
    }

    public Result execute(SandboxExecutionRequest request, Duration waitBudget) {
        return execute(request, NEVER_CANCEL, waitBudget);
    }

    public Result execute(SandboxExecutionRequest request, BooleanSupplier cancellationRequested) {
        return execute(request, cancellationRequested, DEFAULT_WAIT_BUDGET);
    }

    public Result execute(SandboxExecutionRequest request, BooleanSupplier cancellationRequested, Duration waitBudget) {
        Objects.requireNonNull(request, "sandbox request is required");
        requireCurrentScope(request.identity());
        Objects.requireNonNull(cancellationRequested, "cancellation signal is required");
        Budget budget = new Budget(waitBudget);
        if (!request.policy().requiredCapabilities().containsAll(SandboxExecutionProfiles.mandatory(request.requestedLimits())))
            throw new SandboxProviderUnavailableException("managed execution policy lacks mandatory local isolation and lifecycle guarantees");
        registry.requireCompatible(request);
        try {
            Optional<SandboxOperationJournal.Entry> existing = journal.find(request.identity());
            if (existing.isPresent())
                return observe(requireEntry(existing.get(), request), cancellationRequested, budget, true);
        } catch (RuntimeException storageUnknown) {
            return unknown("OBSERVATION_OR_STORAGE_UNKNOWN");
        }
        try {
            inputVerifier.verify(request);
        } catch (IOException | RuntimeException inputUnknown) {
            return unknown("INPUT_VERIFICATION_FAILED");
        }
        if (budget.expired()) return unknown("CONTROL_BUDGET_EXHAUSTED_BEFORE_DISPATCH");
        SandboxOperationJournal.Entry entry;
        try {
            requireCurrentScope(request.identity());
            SandboxOperationJournal.Reservation reservation = journal.reserve(request, binding);
            entry = requireEntry(reservation.entry(), request);
            if (!reservation.newlyReserved())
                return observe(entry, cancellationRequested, budget, true);
            if (budget.expired()) return unknown("CONTROL_BUDGET_EXHAUSTED");
            if (cancellationRequested.getAsBoolean())
                return observe(entry, cancellationRequested, budget, true);
            requireCurrentScope(entry.request().identity());
            SandboxOperationJournal.Entry prior = entry;
            entry = requireAdvance(prior, journal.markDispatchIntent(prior));
            if (entry.state() != SandboxOperationJournal.State.DISPATCH_INTENT)
                return unknown("DISPATCH_INTENT_UNCONFIRMED");
            if (budget.expired()) return unknown("CONTROL_BUDGET_EXHAUSTED");
            if (cancellationRequested.getAsBoolean())
                return observe(entry, cancellationRequested, budget, true);
            requireCurrentScope(entry.request().identity());
            // This is the only submit call. No error path or existing reservation reaches it.
            SandboxSubmission submission = registry.submit(entry.request());
            requireCurrentScope(entry.request().identity());
            prior = entry;
            entry = requireAdvance(prior, journal.recordSubmission(prior, submission));
            SandboxOperationJournal.State submissionState = submission.disposition() == SandboxSubmission.Disposition.ACCEPTED
                    ? SandboxOperationJournal.State.SUBMITTED : SandboxOperationJournal.State.UNKNOWN;
            if (entry.state() != submissionState) return unknown("SUBMISSION_COMMIT_UNCONFIRMED");
        } catch (RuntimeException uncertain) {
            return unknown("DISPATCH_OR_STORAGE_UNKNOWN");
        }
        return observe(entry, cancellationRequested, budget, false);
    }

    /** Reconciles only the original durable request; never dispatches a replacement. */
    public Result resume(SandboxExecutionIdentity identity) {
        return resume(identity, NEVER_CANCEL, DEFAULT_WAIT_BUDGET);
    }

    public Result resume(SandboxExecutionIdentity identity, BooleanSupplier cancellationRequested, Duration waitBudget) {
        requireCurrentScope(identity);
        Objects.requireNonNull(cancellationRequested, "cancellation signal is required");
        Budget budget = new Budget(waitBudget);
        try {
            Optional<SandboxOperationJournal.Entry> existing = journal.find(identity);
            if (existing.isEmpty()) return unknown("DURABLE_OPERATION_NOT_FOUND");
            SandboxOperationJournal.Entry entry = existing.get();
            if (!entry.request().identity().equals(identity)) return unknown("DURABLE_IDENTITY_MISMATCH");
            entry = requireEntry(entry, entry.request());
            return observe(entry, cancellationRequested, budget, true);
        } catch (RuntimeException uncertain) {
            return unknown("OBSERVATION_OR_STORAGE_UNKNOWN");
        }
    }

    /** Cancellation intent is durable before any cancel call; intent is never a cancellation result. */
    public Result cancel(SandboxExecutionIdentity identity) {
        return resume(identity, () -> true, DEFAULT_WAIT_BUDGET);
    }

    private Result observe(SandboxOperationJournal.Entry entry, BooleanSupplier cancellationRequested,
                           Budget budget, boolean recoverOriginal) {
        try {
            for (int index = 0; index < maximumObservations; index++) {
                if (budget.expired()) return unknown("CONTROL_BUDGET_EXHAUSTED");
                requireCurrentScope(entry.request().identity());
                boolean wasDefinitive = entry.definitive();
                boolean cancel = !wasDefinitive && (entry.cancellationRequested() || cancellationRequested.getAsBoolean());
                requireCurrentScope(entry.request().identity());
                if (cancel && !entry.cancellationRequested()) {
                    SandboxOperationJournal.Entry prior = entry;
                    entry = requireAdvance(prior, journal.requestCancellation(prior));
                    if (!entry.cancellationRequested() || entry.state() != SandboxOperationJournal.State.CANCEL_INTENT)
                        return unknown("CANCELLATION_INTENT_UNCONFIRMED");
                }
                if (budget.expired()) return unknown("CONTROL_BUDGET_EXHAUSTED");
                SandboxOperationHandle operation = operation(entry);
                SandboxProviderRegistry.VerifiedObservation observed;
                boolean recoveryObservation = false;
                if (wasDefinitive) {
                    if (operation == null) return unknown("DURABLE_OPERATION_HANDLE_MISSING");
                    observed = registry.observeVerified(entry.request());
                } else if (recoverOriginal || operation == null) {
                    observed = registry.observeVerified(entry.request());
                    recoveryObservation = true;
                    recoverOriginal = false;
                } else if (cancel) {
                    observed = registry.cancelVerified(operation, entry.request());
                } else {
                    observed = registry.statusVerified(operation, entry.request());
                }
                requireVerifiedBinding(entry, observed);
                requireCurrentScope(entry.request().identity());
                SandboxOperationStatus status = observed.status();
                if (wasDefinitive) {
                    if (!sameVerifiedFact(status, entry.observation()) || entry.state() != journalState(status.state()))
                        return unknown("DURABLE_OBSERVATION_MISMATCH");
                } else {
                    SandboxOperationJournal.Entry prior = entry;
                    entry = requireAdvance(prior, journal.recordObservation(prior, observed));
                    if (!Objects.equals(status, entry.observation()) || entry.state() != journalState(status.state()))
                        return unknown("DURABLE_OBSERVATION_MISMATCH");
                }
                if (budget.expired()) return unknown("CONTROL_BUDGET_EXHAUSTED");
                // Recovery must observe the original request before cleanup. A lost
                // status response must not suppress cancellation of a known operation.
                if (cancel && recoveryObservation && !entry.definitive() && operation(entry) != null) {
                    observed = registry.cancelVerified(operation(entry), entry.request());
                    requireVerifiedBinding(entry, observed);
                    requireCurrentScope(entry.request().identity());
                    SandboxOperationJournal.Entry prior = entry;
                    entry = requireAdvance(prior, journal.recordObservation(prior, observed));
                    status = observed.status();
                    if (!Objects.equals(status, entry.observation()) || entry.state() != journalState(status.state()))
                        return unknown("DURABLE_OBSERVATION_MISMATCH");
                    if (budget.expired()) return unknown("CONTROL_BUDGET_EXHAUSTED");
                }
                if (status.state().outcomeRequiresReconciliation()) return unknown("PROVIDER_OUTCOME_UNKNOWN");
                if (status.state().terminal()) {
                    if (!entry.definitive()) return unknown("DEFINITIVE_COMMIT_UNCONFIRMED");
                    if (status.state() == SandboxExecutionState.FAILED) {
                        SandboxExecutionReceipt receipt = status.receipt();
                        if (receipt == null || receipt.state() != SandboxExecutionState.FAILED
                                || receipt.exitCode() == null || receipt.exitCode() == 0
                                || receipt.cleanupState() != com.miniagent.agent.sandbox.spi.SandboxCleanupState.CONFIRMED
                                || receipt.outputSha256() == null)
                            return unknown("FAILED_RECEIPT_INCOMPLETE");
                        VerifiedOutput output = verifyOutput(entry.request(), receipt, budget);
                        if (budget.expired()) return unknown("CONTROL_BUDGET_EXHAUSTED");
                        requireCurrentScope(entry.request().identity());
                        return new Result(status.state(), "VERIFIED_TERMINAL_FAILURE", false, null,
                                new VerifiedFailure(entry.request(), binding, receipt, entry.version(), output));
                    }
                    if (status.state() != SandboxExecutionState.SUCCEEDED)
                        return new Result(status.state(), "VERIFIED_TERMINAL", false, null, null);
                    VerifiedOutput output = verifyOutput(entry.request(), status.receipt(), budget);
                    if (budget.expired()) return unknown("CONTROL_BUDGET_EXHAUSTED");
                    requireCurrentScope(entry.request().identity());
                    return new Result(SandboxExecutionState.SUCCEEDED, "VERIFIED_COMPLETION", false,
                            new CompletedExecution(entry.request(), binding, status.receipt(), entry.version(), output), null);
                }
                if (index + 1 == maximumObservations)
                    return new Result(status.state(), "OBSERVATION_LIMIT_REACHED", true, null);
            }
            return unknown("OBSERVATION_LIMIT_REACHED");
        } catch (IOException outputUnknown) {
            return unknown("OUTPUT_VERIFICATION_FAILED");
        } catch (RuntimeException uncertain) {
            return unknown("OBSERVATION_OR_STORAGE_UNKNOWN");
        }
    }

    private VerifiedOutput verifyOutput(SandboxExecutionRequest request, SandboxExecutionReceipt receipt,
                                        Budget budget) throws IOException {
        if (receipt == null || receipt.outputSha256() == null) throw new IOException("output receipt is absent");
        try (SandboxOutputVerifier.OutputSnapshot snapshot = outputVerifier.open(request, receipt)) {
            if (snapshot == null) throw new IOException("output snapshot is absent");
            Set<String> ids = Set.copyOf(Objects.requireNonNull(snapshot.artifactIds(), "artifact ids"));
            if (ids.size() > 1024 || !ids.equals(receipt.artifactSha256ById().keySet()))
                throw new IOException("artifact manifest differs");
            Digest output;
            try (InputStream stream = snapshot.openOutput()) {
                output = digest(stream, request.requestedLimits().outputBytes(), budget, MAX_OUTPUT_PREVIEW_BYTES);
            }
            if (!output.sha256().equals(receipt.outputSha256())) throw new IOException("output bytes differ");
            long remaining = request.requestedLimits().scratchBytes();
            Map<String, String> artifacts = new TreeMap<>();
            for (String id : ids.stream().sorted().toList()) {
                Digest artifact;
                try (InputStream stream = snapshot.openArtifact(id)) {
                    artifact = digest(stream, remaining, budget);
                }
                remaining -= artifact.byteCount();
                if (!artifact.sha256().equals(receipt.artifactSha256ById().get(id)))
                    throw new IOException("artifact bytes differ");
                artifacts.put(id, artifact.sha256());
            }
            return new VerifiedOutput(output.sha256(), output.byteCount(), Map.copyOf(artifacts),
                    new String(output.preview(), java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static Digest digest(InputStream stream, long maximumBytes, Budget budget) throws IOException {
        return digest(stream, maximumBytes, budget, 0);
    }

    private static Digest digest(InputStream stream, long maximumBytes, Budget budget, int previewLimit) throws IOException {
        if (stream == null) throw new IOException("output stream is absent");
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        byte[] buffer = new byte[8192];
        ByteArrayOutputStream preview = new ByteArrayOutputStream(Math.max(0, Math.min(previewLimit, 8192)));
        long bytes = 0;
        int count;
        while (true) {
            if (budget.expired() || Thread.currentThread().isInterrupted())
                throw new IOException("output verification budget exhausted");
            // The extra byte detects over-limit content without reading an unbounded stream.
            long remaining = maximumBytes - bytes;
            int requested = remaining >= buffer.length ? buffer.length : (int) remaining + 1;
            count = stream.read(buffer, 0, requested);
            if (count < 0) break;
            if (count == 0) throw new IOException("output stream made no progress");
            if (count > maximumBytes - bytes) throw new IOException("output byte limit exceeded");
            bytes += count;
            digest.update(buffer, 0, count);
            if (preview.size() < previewLimit)
                preview.write(buffer, 0, Math.min(count, previewLimit - preview.size()));
        }
        return new Digest(HexFormat.of().formatHex(digest.digest()), bytes, preview.toByteArray());
    }

    private SandboxOperationJournal.Entry requireEntry(SandboxOperationJournal.Entry entry, SandboxExecutionRequest request) {
        if (entry == null || !entry.request().identity().equals(request.identity())
                || !entry.request().requestDigest().equals(request.requestDigest()) || !entry.provider().equals(binding))
            throw new IllegalStateException("durable sandbox request or trust pin differs");
        return entry;
    }

    private SandboxOperationJournal.Entry requireAdvance(SandboxOperationJournal.Entry expected,
                                                         SandboxOperationJournal.Entry actual) {
        requireEntry(actual, expected.request());
        if (actual.version() != expected.version() + 1)
            throw new IllegalStateException("durable sandbox compare-and-set is unconfirmed");
        return actual;
    }

    private static SandboxOperationHandle operation(SandboxOperationJournal.Entry entry) {
        if (entry.observation() != null && entry.observation().operation() != null) return entry.observation().operation();
        if (entry.submission() != null && entry.submission().operation() != null) return entry.submission().operation();
        return entry.providerOperationId() == null ? null : new SandboxOperationHandle(entry.provider().providerId(),
                entry.providerOperationId(), entry.request().identity(), entry.request().requestDigest(), entry.createdAt());
    }

    private static boolean sameVerifiedFact(SandboxOperationStatus observed, SandboxOperationStatus durable) {
        return observed != null && durable != null && observed.state() == durable.state()
                && observed.identity().equals(durable.identity())
                && sameOperation(observed.operation(), durable.operation())
                && Objects.equals(observed.receipt(), durable.receipt());
    }

    private static boolean sameOperation(SandboxOperationHandle first, SandboxOperationHandle second) {
        return first != null && second != null && first.providerId().equals(second.providerId())
                && first.operationId().equals(second.operationId()) && first.identity().equals(second.identity())
                && first.requestDigest().equals(second.requestDigest());
    }

    private static SandboxOperationJournal.State journalState(SandboxExecutionState state) {
        return switch (state) {
            case QUEUED -> SandboxOperationJournal.State.QUEUED;
            case RUNNING -> SandboxOperationJournal.State.RUNNING;
            case SUCCEEDED -> SandboxOperationJournal.State.SUCCEEDED;
            case FAILED -> SandboxOperationJournal.State.FAILED;
            case CANCELLED -> SandboxOperationJournal.State.CANCELLED;
            case EXPIRED -> SandboxOperationJournal.State.EXPIRED;
            case UNKNOWN -> SandboxOperationJournal.State.UNKNOWN;
            case CLEANUP_UNKNOWN -> SandboxOperationJournal.State.CLEANUP_UNKNOWN;
        };
    }

    private void requireVerifiedBinding(SandboxOperationJournal.Entry entry, SandboxProviderRegistry.VerifiedObservation observed) {
        if (observed == null || !observed.request().equals(entry.request())
                || !binding.providerId().equals(observed.providerId())
                || !binding.descriptorSha256().equals(observed.descriptorSha256())
                || !binding.acceptanceEvidenceSha256().equals(observed.acceptanceEvidenceSha256()))
            throw new IllegalStateException("sandbox verified observation trust pin differs");
    }

    private static void requireCurrentScope(SandboxExecutionIdentity identity) {
        Long user = OwnerContext.currentUserId();
        if (identity == null || user == null || user <= 0
                || !Objects.equals(OwnerContext.currentTenantId(), identity.tenantId())
                || !user.toString().equals(identity.ownerId())
                || !Objects.equals(WorkspaceContext.getSessionOverride(), identity.sessionId()))
            throw new SecurityException("sandbox requires the current authenticated tenant, owner and workspace session");
    }

    private static Result unknown(String code) { return new Result(SandboxExecutionState.UNKNOWN, code, true, null); }

    public static final class Result {
        private final SandboxExecutionState state;
        private final String reasonCode;
        private final boolean reconciliationRequired;
        private final CompletedExecution completion;
        private final VerifiedFailure failure;
        private Result(SandboxExecutionState state, String reasonCode, boolean reconciliationRequired, CompletedExecution completion) {
            this(state, reasonCode, reconciliationRequired, completion, null);
        }
        private Result(SandboxExecutionState state, String reasonCode, boolean reconciliationRequired,
                       CompletedExecution completion, VerifiedFailure failure) {
            this.state = state;
            this.reasonCode = reasonCode;
            this.reconciliationRequired = reconciliationRequired;
            this.completion = completion;
            this.failure = failure;
        }
        public SandboxExecutionState state() { return state; }
        public String reasonCode() { return reasonCode; }
        public boolean reconciliationRequired() { return reconciliationRequired; }
        public Optional<CompletedExecution> completion() { return Optional.ofNullable(completion); }
        public Optional<VerifiedFailure> failure() { return Optional.ofNullable(failure); }
    }

    /** Opaque capability, never a model-authored or synthesized tool result. */
    public static final class CompletedExecution {
        private final SandboxExecutionRequest request;
        private final SandboxOperationJournal.ProviderBinding provider;
        private final SandboxExecutionReceipt receipt;
        private final long journalVersion;
        private final VerifiedOutput output;
        private CompletedExecution(SandboxExecutionRequest request, SandboxOperationJournal.ProviderBinding provider,
                                   SandboxExecutionReceipt receipt, long journalVersion, VerifiedOutput output) {
            this.request = request;
            this.provider = provider;
            this.receipt = receipt;
            this.journalVersion = journalVersion;
            this.output = output;
        }
        public SandboxExecutionRequest request() { return request; }
        public SandboxOperationJournal.ProviderBinding provider() { return provider; }
        public SandboxExecutionReceipt receipt() { return receipt; }
        public long journalVersion() { return journalVersion; }
        public String outputSha256() { return output.outputSha256(); }
        public long outputByteCount() { return output.outputByteCount(); }
        public Map<String, String> artifactSha256ById() { return output.artifactSha256ById(); }
        public String outputPreview() { return output.outputPreview(); }
    }

    /** Opaque proof of a signed nonzero exit with confirmed worker cleanup. */
    public static final class VerifiedFailure {
        private final SandboxExecutionRequest request;
        private final SandboxOperationJournal.ProviderBinding provider;
        private final SandboxExecutionReceipt receipt;
        private final long journalVersion;
        private final VerifiedOutput output;
        private VerifiedFailure(SandboxExecutionRequest request, SandboxOperationJournal.ProviderBinding provider,
                                SandboxExecutionReceipt receipt, long journalVersion, VerifiedOutput output) {
            this.request = request; this.provider = provider; this.receipt = receipt;
            this.journalVersion = journalVersion; this.output = output;
        }
        public SandboxExecutionRequest request() { return request; }
        public SandboxOperationJournal.ProviderBinding provider() { return provider; }
        public SandboxExecutionReceipt receipt() { return receipt; }
        public long journalVersion() { return journalVersion; }
        public String outputSha256() { return output.outputSha256(); }
        public long outputByteCount() { return output.outputByteCount(); }
        public Map<String, String> artifactSha256ById() { return output.artifactSha256ById(); }
        public String outputPreview() { return output.outputPreview(); }
    }

    private record VerifiedOutput(String outputSha256, long outputByteCount, Map<String, String> artifactSha256ById,
                                  String outputPreview) {
    }
    private record Digest(String sha256, long byteCount, byte[] preview) { }

    private static final class Budget {
        private final long startedAt = System.nanoTime();
        private final long nanos;
        private Budget(Duration waitBudget) {
            if (waitBudget == null || waitBudget.isNegative() || waitBudget.isZero()
                    || waitBudget.compareTo(Duration.ofMinutes(1)) > 0)
                throw new IllegalArgumentException("sandbox wait budget must be positive and at most one minute");
            nanos = waitBudget.toNanos();
        }
        private boolean expired() { return Thread.currentThread().isInterrupted() || System.nanoTime() - startedAt >= nanos; }
    }
}
