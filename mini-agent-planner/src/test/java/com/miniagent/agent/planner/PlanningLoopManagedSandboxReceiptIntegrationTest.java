package com.miniagent.agent.planner;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.managed.SandboxOperationJournal;
import com.miniagent.agent.sandbox.managed.SandboxOutputVerifier;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.managed.SandboxInvocationContext;
import com.miniagent.agent.execution.ActionJournalKey;
import com.miniagent.agent.execution.ActionJournalEntry;
import com.miniagent.agent.execution.ActionExecutionStatus;
import com.miniagent.agent.execution.FileActionJournal;
import com.miniagent.agent.execution.SandboxOperationCorrelation;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real Ed25519 validation, coordinator-issued capability and planner projection.
 * Provider, source selector and durable storage are in-process fixtures; no VM runs.
 */
class PlanningLoopManagedSandboxReceiptIntegrationTest {
    private static final String TENANT = "managed-test-tenant";
    private static final String SESSION = "managed-test-session";
    private static final String EXECUTION = "managed-test-execution";
    private static final String COMMAND = "python3 -m unittest";
    private static final String ARGS = "{\"command\":\"" + COMMAND + "\"}";
    private static final ActionJournalKey OPERATION = new ActionJournalKey(SESSION, "plan", "test", "test-call");
    private static final ActionJournalKey EFFECT = new ActionJournalKey(SESSION, "execution", "effect", "effect-call");
    private static final Instant NOW = Instant.now();
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final SandboxPlatform PLATFORM = SandboxPlatform.detectCurrent();
    private static final SandboxResourceLimits LIMITS = new SandboxResourceLimits(
            10_000, 1_073_741_824, 268_435_456, 64, 30_000, 65_536);
    private static final KeyPair RECEIPT_KEY = keyPair();
    private static final KeyPair EVIDENCE_KEY = keyPair();
    private static final Ed25519SandboxTrustStore TRUST = new Ed25519SandboxTrustStore(
            Map.of("receipt-key", Base64.getEncoder().encodeToString(RECEIPT_KEY.getPublic().getEncoded())), Set.of(),
            Map.of("evidence-key", Base64.getEncoder().encodeToString(EVIDENCE_KEY.getPublic().getEncoded())), Set.of());

    @Test void realManagedCapabilitySurvivesProjectionAndDurableFinalRevalidation() {
        OwnerContext previousOwner = OwnerContext.capture();
        String previousSession = WorkspaceContext.getSessionOverride();
        OwnerContext.setCurrentUser(41L);
        OwnerContext.setCurrentTenant(TENANT);
        WorkspaceContext.setSessionOverride(SESSION);
        try (var ignored = SandboxValidationContext.bind(EXECUTION)) {
            Fixture fixture = new Fixture();
            var completed = fixture.coordinator.execute(fixture.request).completion().orElseThrow();
            String raw = "{\"success\":true,\"exit_code\":0,\"output\":\"all tests passed\"}";
            ToolResult actual = ToolResult.managedSandboxSuccess(raw, completed);
            List<ChatMessage> messages = List.of(AiMessage.from(ToolExecutionRequest.builder()
                            .id("test-call").name("sandbox_exec").arguments(ARGS).build()),
                    ToolExecutionResultMessage.from("test-call", "sandbox_exec", raw));
            var receipts = PlanningLoop.toolExecutionReceipts(messages,
                    List.of(new AgentLoop.RuntimeToolReceipt("test-call", "sandbox_exec", ARGS, actual)));
            assertThat(receipts).singleElement().satisfies(receipt ->
                    assertThat(receipt.result().sandboxCompletion()).isSameAs(completed));

            StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
            ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", fixture.verifier());
            TaskNode running = node(raw);
            assertThat(evaluator.evaluate(running, actual, raw, receipts).ok()).isTrue();
            String proof = StepEvaluator.managedSandboxProofJson(receipts.getFirst().result());
            assertThat(proof).isNotBlank();
            TaskNode persisted = running.withStatus(TaskNodeStatus.SUCCESS).withOutput(raw,
                    Map.of("__command_receipt", "{\"tool\":\"sandbox_exec\",\"command\":\"" + COMMAND + "\"}",
                            "__sandbox_proof", proof));
            TaskGraph graph = new TaskGraph(List.of(persisted));
            assertThat(evaluator.evaluateGraph(null, graph).ok()).isTrue();
            assertThat(evaluator.revalidateCommandEvidence(graph).ok()).isTrue();
            assertThat(fixture.provider.submitCount).isEqualTo(1);
            assertThat(fixture.provider.observeCount).isGreaterThanOrEqualTo(3);

            fixture.sourceDigest.set("0".repeat(64));
            assertThat(evaluator.revalidateCommandEvidence(graph).ok()).isFalse();
            fixture.sourceDigest.set(fixture.request.input().sha256());
            fixture.output.set("tampered output".getBytes(StandardCharsets.UTF_8));
            assertThat(evaluator.revalidateCommandEvidence(graph).ok()).isFalse();
            assertThat(fixture.provider.submitCount).isEqualTo(1);
        } finally {
            OwnerContext.setCurrentUser(previousOwner.userId());
            OwnerContext.setCurrentTenant(previousOwner.tenantId());
            WorkspaceContext.setSessionOverride(previousSession);
        }
    }

    @Test void realSignedOriginalOutcomeResolvesUnknownWithoutSubmittingAgain(@TempDir Path root) {
        try (var owner = OwnerContext.bind(new OwnerContext(41L, TENANT))) {
            String previousSession = WorkspaceContext.getSessionOverride(); WorkspaceContext.setSessionOverride(SESSION);
            try (var expected = SandboxValidationContext.bind(EXECUTION);
                 var journal = new FileActionJournal(new AgentDataPaths(root.toString()))) {
                ReflectionTestUtils.invokeMethod(journal, "initialize");
                Fixture fixture = new Fixture();
                fixture.provider.unknown = true;
                assertThat(fixture.coordinator.execute(fixture.request).completion()).isEmpty();
                var operation = journal.claim(OPERATION, "sandbox_exec", SandboxOperationCorrelation.commandDigest(ARGS), false).entry();
                var effect = journal.claimEffect(EFFECT, "sandbox_exec", "b".repeat(64)).entry();
                var correlation = SandboxOperationCorrelation.create(OPERATION, 1,
                        SandboxOperationCorrelation.commandDigest(ARGS), EFFECT, 1, "b".repeat(64), fixture.request, COMMAND);
                try (var invocation = SandboxInvocationContext.bind(new SandboxInvocationContext.Invocation(
                        fixture.identity.executionId(), fixture.identity.idempotencyKey()))) {
                    journal.bindSandboxOperation(correlation);
                }
                journal.append(unknown(operation)); journal.append(unknown(effect));
                TaskNode node = node("").withStatus(TaskNodeStatus.OUTCOME_UNKNOWN).withToolStatus(ToolStatus.UNKNOWN);
                PlannerStateStore store = new PlannerStateStore();
                var initial = store.init(SESSION, EXECUTION, null, new TaskGraph(List.of(node)));
                var selector = new ManagedSandboxRecoveryMetadata.Selector(1, node.id(), initial.planVersion(), ARGS, COMMAND, correlation);
                var saved = store.commit(SESSION, initial.version(), initial.withExecution(Map.of(
                        ManagedSandboxRecoveryMetadata.OPERATIONS, Map.of(correlation.operationReceiptId(), selector),
                        ManagedSandboxRecoveryMetadata.UNKNOWN_CAUSES, Map.of(node.id(), correlation.operationReceiptId()))));
                StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
                ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", fixture.verifier());
                ManagedSandboxUnknownRecovery recovery = new ManagedSandboxUnknownRecovery(journal, store, evaluator);
                recovery.setCoordinator(fixture.coordinator); recovery.setVerifier(fixture.verifier());
                assertThat(recovery.tryRecover(SESSION, saved, node, () -> true).graph().byId(node.id()).status())
                        .isEqualTo(TaskNodeStatus.OUTCOME_UNKNOWN);
                fixture.provider.unknown = false;
                fixture.sourceDigest.set("0".repeat(64));
                assertThat(recovery.tryRecover(SESSION, saved, node, () -> true)).isEqualTo(saved);
                fixture.sourceDigest.set(fixture.request.input().sha256());
                assertThat(recovery.tryRecover(SESSION, saved, node, () -> false)).isEqualTo(saved);
                assertThat(recovery.tryRecover(SESSION, saved, node.withPorts(List.of(), List.of("business-output")), () -> true))
                        .isEqualTo(saved);
                assertThat(journal.latest(OPERATION).orElseThrow().status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
                var recovered = recovery.tryRecover(SESSION, saved, node, () -> true);
                assertThat(recovered.graph().byId(node.id()).status()).isEqualTo(TaskNodeStatus.SUCCESS);
                assertThat(journal.latest(OPERATION).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
                assertThat(journal.latest(EFFECT).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
                assertThat(evaluator.evaluateGraph(null, recovered.graph()).ok()).isTrue();
                assertThat(fixture.provider.submitCount).isEqualTo(1);
            } finally { WorkspaceContext.setSessionOverride(previousSession); }
        }
    }

    @Test void realSignedFailureRequiresGraphRepairAndDoesNotSubmitAgain(@TempDir Path root) {
        try (var owner = OwnerContext.bind(new OwnerContext(41L, TENANT))) {
            String previousSession = WorkspaceContext.getSessionOverride(); WorkspaceContext.setSessionOverride(SESSION);
            try (var expected = SandboxValidationContext.bind(EXECUTION);
                 var journal = new FileActionJournal(new AgentDataPaths(root.toString()))) {
                ReflectionTestUtils.invokeMethod(journal, "initialize");
                Fixture fixture = new Fixture(true);
                fixture.provider.unknown = true;
                assertThat(fixture.coordinator.execute(fixture.request).failure()).isEmpty();
                var operation = journal.claim(OPERATION, "sandbox_exec", SandboxOperationCorrelation.commandDigest(ARGS), false).entry();
                var effect = journal.claimEffect(EFFECT, "sandbox_exec", "b".repeat(64)).entry();
                var correlation = SandboxOperationCorrelation.create(OPERATION, 1,
                        SandboxOperationCorrelation.commandDigest(ARGS), EFFECT, 1, "b".repeat(64), fixture.request, COMMAND);
                try (var invocation = SandboxInvocationContext.bind(new SandboxInvocationContext.Invocation(
                        fixture.identity.executionId(), fixture.identity.idempotencyKey()))) {
                    journal.bindSandboxOperation(correlation);
                }
                journal.append(unknown(operation)); journal.append(unknown(effect));
                TaskNode node = node("").withStatus(TaskNodeStatus.OUTCOME_UNKNOWN).withToolStatus(ToolStatus.UNKNOWN);
                PlannerStateStore store = new PlannerStateStore();
                var initial = store.init(SESSION, EXECUTION, null, new TaskGraph(List.of(node)));
                var selector = new ManagedSandboxRecoveryMetadata.Selector(1, node.id(), initial.planVersion(), ARGS, COMMAND, correlation);
                var saved = store.commit(SESSION, initial.version(), initial.withExecution(Map.of(
                        ManagedSandboxRecoveryMetadata.OPERATIONS, Map.of(correlation.operationReceiptId(), selector),
                        ManagedSandboxRecoveryMetadata.UNKNOWN_CAUSES, Map.of(node.id(), correlation.operationReceiptId()))));
                StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
                ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", fixture.verifier());
                ManagedSandboxUnknownRecovery recovery = new ManagedSandboxUnknownRecovery(journal, store, evaluator);
                recovery.setCoordinator(fixture.coordinator); recovery.setVerifier(fixture.verifier());
                fixture.provider.unknown = false;
                var recovered = recovery.tryRecover(SESSION, saved, node, () -> true);
                var failed = recovered.graph().byId(node.id());
                assertThat(failed.status()).isEqualTo(TaskNodeStatus.FAILED);
                assertThat(failed.lastError()).contains("AssertionError: actual != expected");
                assertThat(RecoveryRequirement.diagnosis(recovered, failed).failureClass()).isEqualTo(FailureClass.REWRITE_GRAPH);
                assertThat(journal.latest(OPERATION).orElseThrow().status()).isEqualTo(ActionExecutionStatus.FAILED);
                assertThat(journal.latest(EFFECT).orElseThrow().status()).isEqualTo(ActionExecutionStatus.FAILED);
                assertThat(fixture.provider.submitCount).isEqualTo(1);
            } finally { WorkspaceContext.setSessionOverride(previousSession); }
        }
    }

    private static ActionJournalEntry unknown(ActionJournalEntry running) {
        return new ActionJournalEntry(running.key(), running.toolName(), running.argumentsHash(),
                ActionExecutionStatus.UNKNOWN, running.attempt(), System.currentTimeMillis(), "OUTCOME_UNKNOWN", "", "");
    }

    private static TaskNode node(String raw) {
        return new TaskNode("test", "Independent tests", "shell", List.of(), List.of(), List.of(),
                TaskNodeStatus.RUNNING, 90, DoneWhen.command(COMMAND), "", "", 0, raw)
                .withToolStatus(ToolStatus.SUCCESS);
    }

    private static final class Fixture {
        private final AtomicReference<byte[]> output = new AtomicReference<>("all tests passed\n".getBytes(StandardCharsets.UTF_8));
        private final SandboxExecutionIdentity identity = new SandboxExecutionIdentity(TENANT, "41", SESSION,
                SandboxValidationContext.executionId(TENANT, 41L, SESSION, EXECUTION),
                SandboxValidationContext.actionId(OPERATION.sessionId(), OPERATION.planVersion(), OPERATION.nodeId(), OPERATION.idempotencyKey(), 1));
        private final SandboxExecutionRequest request = request(identity);
        private final AtomicReference<String> sourceDigest = new AtomicReference<>(request.input().sha256());
        private final SandboxProviderDescriptor descriptor = new SandboxProviderDescriptor("fixture-runner", "v1",
                Set.of(PLATFORM), PLATFORM, "disposable-microvm-test-fixture", Set.of(SandboxCapability.values()), LIMITS);
        private final SandboxPlatformAcceptanceEvidence evidence = evidence(descriptor);
        private final SandboxOperationHandle operation = new SandboxOperationHandle(descriptor.providerId(),
                "operation-1", identity, request.requestDigest(), NOW);
        private final SandboxExecutionReceipt receipt;
        private final FixtureProvider provider;
        private final MemoryJournal journal = new MemoryJournal();
        private final ManagedSandboxExecutionCoordinator coordinator;

        private Fixture() { this(false); }

        private Fixture(boolean failure) {
            if (failure) output.set("AssertionError: actual != expected\n".getBytes(StandardCharsets.UTF_8));
            receipt = receipt(request, operation, evidence, SandboxCanonicalizer.sha256(output.get()), failure);
            provider = new FixtureProvider(descriptor, operation, new SandboxOperationStatus(
                    failure ? SandboxExecutionState.FAILED : SandboxExecutionState.SUCCEEDED, identity, operation, NOW, receipt));
            SandboxProviderRegistry registry = new SandboxProviderRegistry(descriptor.providerId(),
                    List.of(new SandboxProviderRegistration(provider, List.of(evidence))), TRUST.platformEvidenceVerifier(),
                    new SandboxReceiptValidator(TRUST.receiptVerifier(), TRUST.platformEvidenceVerifier(),
                            new SandboxReceiptValidationPolicy(Set.of(1), Duration.ofHours(1), Duration.ofSeconds(2), Duration.ofHours(1)), CLOCK),
                    CLOCK, Duration.ofHours(1), Duration.ofSeconds(2));
            SandboxOutputVerifier outputVerifier = (ignoredRequest, ignoredReceipt) -> new SandboxOutputVerifier.OutputSnapshot() {
                @Override public InputStream openOutput() { return new ByteArrayInputStream(output.get()); }
                @Override public Set<String> artifactIds() { return Set.of(); }
                @Override public InputStream openArtifact(String id) { return null; }
                @Override public void close() { }
            };
            coordinator = new ManagedSandboxExecutionCoordinator(registry, journal, ignoredRequest -> { }, outputVerifier, 3);
        }

        private ManagedSandboxValidationVerifier verifier() {
            return (reference, command) -> {
                if (!COMMAND.equals(command) || !SandboxValidationContext.matches(reference.identity())) return false;
                var resumed = coordinator.resume(reference.identity());
                ManagedSandboxProofRef actual = resumed.completion().map(ManagedSandboxProofRef::from)
                        .orElseGet(() -> resumed.failure().map(ManagedSandboxProofRef::from).orElse(null));
                return reference.equals(actual) && sourceDigest.get().equals(request.input().sha256());
            };
        }
    }

    private static SandboxExecutionRequest request(SandboxExecutionIdentity identity) {
        var policy = new SandboxExecutionPolicy("fixture-policy", "v1", Set.of(SandboxCapability.values()),
                Set.of("python-tests"), Set.of(), Set.of(), LIMITS, 1_000_000, 100, false,
                new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()), 60_000);
        var command = new SandboxCommand("python-tests", List.of(SandboxCommandArgument.workspacePath("test_main.py")),
                "workspace", Set.of());
        return new SandboxExecutionRequest(identity, new SandboxInputArtifact("input-main", "c".repeat(64), 100, 1),
                policy, command, LIMITS);
    }

    private static SandboxPlatformAcceptanceEvidence evidence(SandboxProviderDescriptor descriptor) {
        var unsigned = new SandboxPlatformAcceptanceEvidence("acceptance-1", descriptor.providerId(), descriptor.providerVersion(),
                SandboxCanonicalizer.descriptorDigest(descriptor), PLATFORM, PLATFORM, descriptor.isolationKind(), "b".repeat(64),
                NOW.minusSeconds(1), NOW.plusSeconds(1800), "evidence-key", "pending");
        return new SandboxPlatformAcceptanceEvidence(unsigned.evidenceId(), unsigned.providerId(), unsigned.providerVersion(),
                unsigned.descriptorSha256(), unsigned.clientPlatform(), unsigned.runnerPlatform(), unsigned.isolationKind(),
                unsigned.evidenceDigest(), unsigned.issuedAt(), unsigned.expiresAt(), unsigned.signerKeyId(),
                sign(unsigned.canonicalPayload(), EVIDENCE_KEY));
    }

    private static SandboxExecutionReceipt receipt(SandboxExecutionRequest request, SandboxOperationHandle operation,
                                                   SandboxPlatformAcceptanceEvidence evidence, String outputDigest, boolean failure) {
        var unsigned = new SandboxExecutionReceipt(1, operation.providerId(), "v1", operation.operationId(), request.identity(),
                request.requestDigest(), request.input().sha256(), request.policy().digest(), evidence.signedEvidenceDigest(),
                PLATFORM, PLATFORM, evidence.isolationKind(), "fixture-runtime-v1", failure ? SandboxExecutionState.FAILED : SandboxExecutionState.SUCCEEDED,
                NOW, NOW.plusMillis(request.policy().receiptValidityMillis()), NOW.minusSeconds(20), NOW.minusSeconds(10),
                NOW.minusSeconds(1), LIMITS, LIMITS, SandboxCanonicalizer.egressDigest(request.policy().egressPolicy()),
                "a".repeat(64), true, SandboxCleanupState.CONFIRMED, failure ? 1 : 0, false, false, false, outputDigest, Map.of(), "receipt-key", "pending");
        return new SandboxExecutionReceipt(unsigned.schemaVersion(), unsigned.providerId(), unsigned.providerVersion(), unsigned.operationId(),
                unsigned.identity(), unsigned.requestDigest(), unsigned.inputSha256(), unsigned.policyDigest(), unsigned.platformAcceptanceEvidenceDigest(),
                unsigned.clientPlatform(), unsigned.runnerPlatform(), unsigned.isolationKind(), unsigned.runtimeVersion(), unsigned.state(), unsigned.issuedAt(),
                unsigned.expiresAt(), unsigned.dispatchedAt(), unsigned.startedAt(), unsigned.finishedAt(), unsigned.requestedLimits(), unsigned.enforcedLimits(),
                unsigned.egressPolicyDigest(), unsigned.egressEnforcementEvidenceSha256(), unsigned.egressEnforced(), unsigned.cleanupState(), unsigned.exitCode(),
                unsigned.timedOut(), unsigned.cancelled(), unsigned.oomKilled(), unsigned.outputSha256(), unsigned.artifactSha256ById(), unsigned.signatureKeyId(),
                sign(unsigned.canonicalPayload(), RECEIPT_KEY));
    }

    private static final class FixtureProvider implements SandboxProvider {
        private final SandboxProviderDescriptor descriptor;
        private final SandboxOperationHandle operation;
        private final SandboxOperationStatus status;
        private int submitCount;
        private int observeCount;
        private boolean unknown;
        private FixtureProvider(SandboxProviderDescriptor descriptor, SandboxOperationHandle operation, SandboxOperationStatus status) {
            this.descriptor = descriptor; this.operation = operation; this.status = status;
        }
        @Override public SandboxProviderDescriptor descriptor() { return descriptor; }
        @Override public SandboxSubmission submit(SandboxExecutionRequest request) {
            submitCount++; return new SandboxSubmission(SandboxSubmission.Disposition.ACCEPTED, operation, NOW, null);
        }
        @Override public SandboxOperationStatus status(SandboxOperationHandle operation) { return current(); }
        @Override public SandboxOperationStatus cancel(SandboxOperationHandle operation) { return current(); }
        @Override public SandboxOperationStatus observe(SandboxExecutionIdentity identity) { observeCount++; return current(); }
        private SandboxOperationStatus current() {
            return unknown ? new SandboxOperationStatus(SandboxExecutionState.UNKNOWN, operation.identity(), operation, NOW, null) : status;
        }
    }

    private static final class MemoryJournal implements SandboxOperationJournal {
        private final Map<SandboxExecutionIdentity, Entry> entries = new HashMap<>();
        @Override public Reservation reserve(SandboxExecutionRequest request, ProviderBinding provider) {
            Entry existing = entries.get(request.identity());
            if (existing != null) return new Reservation(false, existing);
            Entry created = new Entry(0, State.RESERVED, request, provider, null, null, false, NOW, NOW);
            entries.put(request.identity(), created); return new Reservation(true, created);
        }
        @Override public Optional<Entry> find(SandboxExecutionIdentity identity) { return Optional.ofNullable(entries.get(identity)); }
        @Override public Entry markDispatchIntent(Entry expected) { return update(expected, State.DISPATCH_INTENT, null, null, false); }
        @Override public Entry recordSubmission(Entry expected, SandboxSubmission submission) {
            return update(expected, State.SUBMITTED, submission, null, false);
        }
        @Override public Entry recordObservation(Entry expected, SandboxProviderRegistry.VerifiedObservation observation) {
            return update(expected, State.valueOf(observation.status().state().name()), expected.submission(), observation.status(), expected.cancellationRequested());
        }
        @Override public Entry requestCancellation(Entry expected) {
            return update(expected, State.CANCEL_INTENT, expected.submission(), expected.observation(), true);
        }
        private Entry update(Entry expected, State state, SandboxSubmission submission, SandboxOperationStatus observation, boolean cancelled) {
            Entry current = entries.get(expected.request().identity());
            if (current == null || current.version() != expected.version()) throw new IllegalStateException("fixture CAS conflict");
            Entry updated = new Entry(current.version() + 1, state, current.request(), current.provider(), submission,
                    observation, cancelled, current.createdAt(), NOW);
            entries.put(current.request().identity(), updated); return updated;
        }
    }

    private static KeyPair keyPair() {
        try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
        catch (GeneralSecurityException invalid) { throw new IllegalStateException(invalid); }
    }
    private static String sign(byte[] payload, KeyPair key) {
        try {
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(key.getPrivate()); signature.update(payload);
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException invalid) { throw new IllegalStateException(invalid); }
    }
}
