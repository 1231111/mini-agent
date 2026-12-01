package com.miniagent.agent.sandbox.wasm;

import com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore;
import com.miniagent.agent.sandbox.artifact.SandboxBundleCodec;
import com.miniagent.agent.sandbox.managed.SandboxExecutionProfiles;
import com.miniagent.agent.sandbox.managed.ManagedSandboxRequestFactory;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Scheduling seam: real provider signatures and durable-operation semantics; the worker is controlled, not native Wasmtime. */
class WasmtimeSandboxProviderSchedulingTest {
    @TempDir Path temporary;

    @Test void thirdOperationWaitsAndQueueTimeoutIsSignedWithoutLaunchingOrRedispatching() throws Exception {
        try (var scope = OwnerContext.bind(new OwnerContext(7L, "tenant")); var fixture = new Fixture()) {
            WorkspaceContext.setSessionOverride("session");
            try {
                var first = fixture.provider.submit(fixture.request(30_000));
                var second = fixture.provider.submit(fixture.request(30_000));
                assertThat(fixture.entered.await(2, TimeUnit.SECONDS)).isTrue();
                var thirdRequest = fixture.request(50);
                var third = fixture.provider.submit(thirdRequest);
                var terminal = terminal(fixture.provider, third.operation());
                assertThat(terminal.state()).isEqualTo(SandboxExecutionState.FAILED);
                assertThat(terminal.receipt().startedAt()).isNull();
                assertThat(terminal.receipt().timedOut()).isTrue();
                fixture.verify(terminal.receipt());
                assertThat(fixture.launched.get()).isEqualTo(2);
                assertThat(fixture.provider.submit(thirdRequest).operation()).isEqualTo(third.operation());
                assertThat(fixture.provider.status(third.operation()).receipt()).isEqualTo(terminal.receipt());
                assertThat(fixture.launched.get()).isEqualTo(2);
                var fourth = fixture.provider.submit(fixture.request(5_000));
                assertThat(fixture.launched.get()).isEqualTo(2);
                fixture.release.countDown();
                assertThat(terminal(fixture.provider, first.operation()).state()).isEqualTo(SandboxExecutionState.SUCCEEDED);
                assertThat(terminal(fixture.provider, second.operation()).state()).isEqualTo(SandboxExecutionState.SUCCEEDED);
                assertThat(terminal(fixture.provider, fourth.operation()).state()).isEqualTo(SandboxExecutionState.SUCCEEDED);
                assertThat(fixture.launched.get()).isEqualTo(3);
            } finally { WorkspaceContext.clearAll(); }
        }
    }

    @Test void boundedQueueOverflowSettlesOriginalAndCloseCancelsEveryAcceptedTask() throws Exception {
        try (var scope = OwnerContext.bind(new OwnerContext(7L, "tenant")); var fixture = new Fixture()) {
            WorkspaceContext.setSessionOverride("session");
            try {
                List<SandboxSubmission> accepted = new ArrayList<>();
                accepted.add(fixture.provider.submit(fixture.request(30_000)));
                accepted.add(fixture.provider.submit(fixture.request(30_000)));
                assertThat(fixture.entered.await(2, TimeUnit.SECONDS)).isTrue();
                for (int i = 2; i < 32; i++) accepted.add(fixture.provider.submit(fixture.request(30_000)));
                var overflowRequest = fixture.request(30_000);
                var overflow = fixture.provider.submit(overflowRequest);
                var failed = fixture.provider.status(overflow.operation());
                assertThat(failed.state()).isEqualTo(SandboxExecutionState.FAILED);
                assertThat(failed.receipt().exitCode()).isEqualTo(75);
                assertThat(failed.receipt().startedAt()).isNull();
                fixture.verify(failed.receipt());
                assertThat(fixture.outputs.get(failed.receipt().outputSha256())).contains("WASM_QUEUE_FULL");
                assertThat(fixture.launched.get()).isEqualTo(2);
                assertThat(fixture.provider.submit(overflowRequest).operation()).isEqualTo(overflow.operation());
                fixture.provider.close();
                for (var original : accepted) {
                    var cancelled = fixture.provider.status(original.operation());
                    assertThat(cancelled.state()).isEqualTo(SandboxExecutionState.CANCELLED);
                    assertThat(cancelled.receipt().cleanupState()).isEqualTo(SandboxCleanupState.CONFIRMED);
                    fixture.verify(cancelled.receipt());
                }
                assertThat(fixture.launched.get()).isEqualTo(2);
            } finally { WorkspaceContext.clearAll(); }
        }
    }

    @Test void closeFencesSubmissionStillReadingItsInputBeforeRegistration() throws Exception {
        try (var scope = OwnerContext.bind(new OwnerContext(7L, "tenant")); var fixture = new Fixture()) {
            WorkspaceContext.setSessionOverride("session");
            var reading = new CountDownLatch(1);
            var resumeRead = new CountDownLatch(1);
            when(fixture.artifacts.openVerified(any())).thenAnswer(invocation -> {
                reading.countDown(); assertThat(resumeRead.await(2, TimeUnit.SECONDS)).isTrue();
                return new ByteArrayInputStream(fixture.bundle);
            });
            AtomicReference<Throwable> failure = new AtomicReference<>();
            var request = fixture.request(30_000);
            Thread submission = Thread.ofVirtual().start(() -> {
                try (var owner = OwnerContext.bind(new OwnerContext(7L, "tenant"))) {
                    WorkspaceContext.setSessionOverride("session");
                    fixture.provider.submit(request);
                } catch (Throwable expected) { failure.set(expected); }
                finally { WorkspaceContext.clearAll(); }
            });
            try {
                assertThat(reading.await(2, TimeUnit.SECONDS)).isTrue();
                fixture.provider.close();
                resumeRead.countDown();
                submission.join(Duration.ofSeconds(2));
                assertThat(submission.isAlive()).isFalse();
                assertThat(failure.get()).isInstanceOf(IllegalStateException.class).hasMessage("WASM_PROVIDER_CLOSED");
                assertThat(fixture.store.record(request.identity())).isEmpty();
                assertThat(fixture.launched.get()).isZero();
            } finally { resumeRead.countDown(); WorkspaceContext.clearAll(); }
        }
    }

    private static SandboxOperationStatus terminal(WasmtimeSandboxProvider provider, SandboxOperationHandle operation) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        SandboxOperationStatus status;
        do {
            status = provider.status(operation);
            if (status.state().terminal()) return status;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("operation remained " + status.state());
    }

    private final class Fixture implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        final AtomicInteger launched = new AtomicInteger();
        final Map<String, String> outputs = new ConcurrentHashMap<>();
        final OwnerScopedSandboxArtifactStore artifacts = mock(OwnerScopedSandboxArtifactStore.class);
        final MemoryStore store = new MemoryStore();
        final KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final byte[] bundle = new SandboxBundleCodec().encode(List.of(new SandboxBundleCodec.Entry(
                "input/main.py", "print(1)".getBytes(StandardCharsets.UTF_8))));
        final SandboxInputArtifact input = new SandboxBundleCodec().validate(new ByteArrayInputStream(bundle));
        final SandboxResourceLimits ceiling = ManagedSandboxRequestFactory.wasiLimits(60);
        final WasmtimeSandboxProvider provider;

        Fixture() throws Exception {
            Path root = Files.createTempDirectory(temporary, "provider-").toRealPath();
            Path library = Files.write(root.resolve("pinned-library"), new byte[]{1, 2, 3});
            Path module = Files.write(root.resolve("pinned-module"), new byte[]{4, 5, 6});
            when(artifacts.openVerified(any())).thenAnswer(invocation -> new ByteArrayInputStream(bundle));
            when(artifacts.putReceiptBlob(any(), any(byte[].class), anyLong())).thenAnswer(invocation -> {
                byte[] bytes = invocation.getArgument(1); String digest = SandboxCanonicalizer.sha256(bytes);
                outputs.put(digest, new String(bytes, StandardCharsets.UTF_8)); return digest;
            });
            var platform = SandboxPlatform.detectCurrent();
            var descriptor = new SandboxProviderDescriptor("test-wasmtime", WasmtimeSandboxProvider.VERSION,
                    Set.of(platform), platform, WasmtimeSandboxProvider.ISOLATION, SandboxExecutionProfiles.WASM_CAPABILITIES, ceiling);
            Instant now = Instant.now();
            var evidence = new SandboxPlatformAcceptanceEvidence("test-policy", descriptor.providerId(), descriptor.providerVersion(),
                    SandboxCanonicalizer.descriptorDigest(descriptor), platform, platform, descriptor.isolationKind(), "a".repeat(64),
                    now, now.plusSeconds(3600), "test-policy-key", "pending");
            provider = new WasmtimeSandboxProvider(descriptor, evidence, "test-key", key.getPrivate(), artifacts, store,
                    library, SandboxCanonicalizer.sha256(Files.readAllBytes(library)), module,
                    SandboxCanonicalizer.sha256(Files.readAllBytes(module)), root, (request, timeoutMillis, cancelled) -> {
                launched.incrementAndGet(); entered.countDown();
                while (!cancelled.getAsBoolean() && !release.await(5, TimeUnit.MILLISECONDS)) { }
                return cancelled.getAsBoolean() ? new WasmtimeWorkerProcess.Result(null, true, false, true)
                        : new WasmtimeWorkerProcess.Result(new WasmtimeWorker.Response(0, "NONE", "MQ==", "", false, false, 1), true, false, false);
            });
        }

        SandboxExecutionRequest request(long timeoutMillis) {
            var identity = new SandboxExecutionIdentity("tenant", "7", "session", UUID.randomUUID(), UUID.randomUUID());
            var limits = SandboxResourceLimits.wasm(ceiling.fuel(), ceiling.memoryBytes(), timeoutMillis, ceiling.outputBytes());
            var policy = new SandboxExecutionPolicy("wasi-test", "v1", SandboxExecutionProfiles.WASM_CAPABILITIES,
                    Set.of(SandboxExecutionProfiles.WASI_PYTHON), Set.of(), Set.of(), ceiling, 70_000, 1, false,
                    new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()), 60_000);
            return new SandboxExecutionRequest(identity, input, policy, new SandboxCommand(SandboxExecutionProfiles.WASI_PYTHON,
                    List.of(SandboxCommandArgument.workspacePath("input/main.py")), "input", Set.of()), limits);
        }

        void verify(SandboxExecutionReceipt receipt) throws Exception {
            Signature verifier = Signature.getInstance("Ed25519"); verifier.initVerify(key.getPublic());
            verifier.update(receipt.canonicalPayload()); assertThat(verifier.verify(Base64.getDecoder().decode(receipt.signature()))).isTrue();
        }
        @Override public void close() { release.countDown(); provider.close(); }
    }

    private static final class MemoryStore implements WasmOperationStore {
        private final Map<SandboxExecutionIdentity, Record> records = new ConcurrentHashMap<>();
        @Override public boolean reserve(SandboxExecutionRequest request, SandboxOperationHandle handle) {
            Record existing = records.putIfAbsent(request.identity(), new Record(request,
                    new SandboxOperationStatus(SandboxExecutionState.RUNNING, request.identity(), handle, Instant.now(), null)));
            if (existing != null && !existing.request().equals(request)) throw new IllegalStateException("request changed");
            return existing == null;
        }
        @Override public Optional<Record> record(SandboxExecutionIdentity identity) { return Optional.ofNullable(records.get(identity)); }
        @Override public Optional<SandboxOperationStatus> find(SandboxExecutionIdentity identity) { return record(identity).map(Record::status); }
        @Override public void complete(SandboxExecutionRequest request, SandboxOperationStatus terminal) { records.put(request.identity(), new Record(request, terminal)); }
    }
}
