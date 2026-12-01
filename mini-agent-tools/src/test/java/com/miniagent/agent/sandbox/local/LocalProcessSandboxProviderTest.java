package com.miniagent.agent.sandbox.local;

import com.miniagent.agent.sandbox.spi.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalProcessSandboxProviderTest {
    @TempDir Path temp;

    private static final SandboxResourceLimits LIMITS = new SandboxResourceLimits(
            1000, 512L * 1024 * 1024, 128L * 1024 * 1024, 32, 30_000, 65_536);
    private static final Set<SandboxCapability> CAPABILITIES = Set.of(
            SandboxCapability.NETWORK_ISOLATION,
            SandboxCapability.DURABLE_OPERATION_STATUS,
            SandboxCapability.CANCELLATION_AND_CLEANUP,
            SandboxCapability.SIGNED_RECEIPTS,
            SandboxCapability.ENFORCED_TIMEOUT,
            SandboxCapability.ENFORCED_OUTPUT_LIMIT);

    @Test
    void helperIsInvokedAsArgumentVectorWithCleanEnvironmentAndUntrustedReceiptRemainsUnaccepted() throws Exception {
        LocalProcessSandboxProvider provider = provider("normal", Duration.ofSeconds(10), null);
        SandboxExecutionRequest request = request();

        SandboxSubmission submission = provider.submit(request);

        assertThat(submission.disposition()).isEqualTo(SandboxSubmission.Disposition.ACCEPTED);
        assertThat(submission.operation()).isNotNull();
        assertThat(submission.operation().identity()).isEqualTo(request.identity());
        assertThat(submission.operation().requestDigest()).isEqualTo(request.requestDigest());
        SandboxOperationStatus status = provider.status(submission.operation());
        assertThat(status.state()).isEqualTo(SandboxExecutionState.RUNNING);
        assertThat(status.identity()).isEqualTo(request.identity());
        assertThat(status.receipt()).isNull();
    }

    @Test
    void helperTimeoutAndOutputFloodRemainUnknownAndAreNeverSafeRejections() throws Exception {
        SandboxExecutionRequest request = request();
        LocalProcessSandboxProvider slow = provider("sleep", Duration.ofMillis(200), null);
        assertThat(slow.submit(request).disposition()).isEqualTo(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH);

        LocalProcessSandboxProvider flood = provider("flood", Duration.ofSeconds(3), null);
        assertThat(flood.submit(request).disposition()).isEqualTo(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH);

        LocalProcessSandboxProvider retainedPipe = provider("child-holds-pipe", Duration.ofMillis(300), null);
        long started = System.nanoTime();
        assertThat(retainedPipe.submit(request).disposition()).isEqualTo(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH);
        assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(4L);
    }

    @Test
    void wrongHelperDigestAndPlatformMismatchFailBeforeLaunching() throws Exception {
        SandboxExecutionRequest request = request();
        LocalProcessSandboxProvider wrongDigest = provider("normal", Duration.ofSeconds(3), "0".repeat(64));
        assertThat(wrongDigest.submit(request).disposition())
                .isEqualTo(SandboxSubmission.Disposition.REJECTED_BEFORE_DISPATCH);
        assertThat(wrongDigest.submit(request).rejectionCode()).isEqualTo("HELPER_IDENTITY_CHANGED");

        SandboxPlatform other = currentPlatform() == SandboxPlatform.LINUX
                ? SandboxPlatform.WINDOWS : SandboxPlatform.LINUX;
        SandboxProviderDescriptor wrongPlatform = new SandboxProviderDescriptor(
                "native-helper", "v1", Set.of(other), other, "native-helper-v1", CAPABILITIES, LIMITS);
        assertThatThrownBy(() -> new LocalProcessSandboxProvider(wrongPlatform, javaExecutable(),
                sha256(javaExecutable()), arguments("normal"), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("current client platform");
    }

    @Test
    void missingHelperRelativePathAndChangedResponseBindingNeverGrantDispatch() throws Exception {
        LocalProcessSandboxProvider missing = new LocalProcessSandboxProvider(descriptor(),
                temp.resolve("missing-helper"), "a".repeat(64), List.of(), Duration.ofSeconds(1));
        assertThat(missing.submit(request()).disposition())
                .isEqualTo(SandboxSubmission.Disposition.REJECTED_BEFORE_DISPATCH);
        assertThatThrownBy(() -> new LocalProcessSandboxProvider(descriptor(), Path.of("helper"),
                "a".repeat(64), List.of(), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("absolute");

        LocalProcessSandboxProvider swapped = provider("bad-binding", Duration.ofSeconds(3), null);
        assertThat(swapped.submit(request()).disposition())
                .isEqualTo(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH);

        Path copy = temp.resolve(javaExecutable().getFileName());
        java.nio.file.Files.copy(javaExecutable(), copy);
        copy.toFile().setExecutable(true);
        LocalProcessSandboxProvider changed = new LocalProcessSandboxProvider(descriptor(), copy,
                sha256(copy), List.of(), Duration.ofSeconds(1));
        java.nio.file.Files.write(copy, new byte[]{1}, java.nio.file.StandardOpenOption.APPEND);
        assertThat(changed.submit(request()).rejectionCode()).isEqualTo("HELPER_IDENTITY_CHANGED");
    }

    @Test
    void statusAndCancellationDoNotInventTerminalReceipt() throws Exception {
        LocalProcessSandboxProvider provider = provider("normal", Duration.ofSeconds(3), null);
        SandboxExecutionIdentity requestIdentity = identity();
        SandboxOperationHandle operation = new SandboxOperationHandle("native-helper", "op", requestIdentity,
                "a".repeat(64), java.time.Instant.now());
        assertThat(provider.status(operation).state()).isEqualTo(SandboxExecutionState.RUNNING);
        assertThat(provider.cancel(operation).state()).isEqualTo(SandboxExecutionState.RUNNING);
        assertThat(provider.observe(requestIdentity).state()).isEqualTo(SandboxExecutionState.UNKNOWN);

        LocalProcessSandboxProvider terminal = provider("terminal-no-receipt", Duration.ofSeconds(3), null);
        assertThat(terminal.status(operation).state()).isEqualTo(SandboxExecutionState.UNKNOWN);
    }

    @Test
    void malformedDuplicateTrailingWrongProtocolAndNonzeroResponsesRemainUnknown() throws Exception {
        SandboxExecutionRequest request = request();
        for (String scenario : List.of("malformed", "duplicate", "trailing", "wrong-protocol", "nonzero")) {
            assertThat(provider(scenario, Duration.ofSeconds(3), null).submit(request).disposition())
                    .as("helper response scenario %s", scenario)
                    .isEqualTo(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH);
        }
        assertThat(provider("claims-rejected", Duration.ofSeconds(3), null).submit(request()).disposition())
                .as("an unsigned helper rejection after process start is not proof of non-dispatch")
                .isEqualTo(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH);
    }

    private LocalProcessSandboxProvider provider(String scenario, Duration timeout, String digestOverride) throws Exception {
        Path java = javaExecutable();
        return new LocalProcessSandboxProvider(descriptor(), java,
                digestOverride == null ? sha256(java) : digestOverride,
                arguments(scenario), timeout);
    }

    private static List<String> arguments(String scenario) {
        String raw = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String classpath = java.util.Arrays.stream(raw.split(java.util.regex.Pattern.quote(
                        System.getProperty("path.separator"))))
                .map(entry -> Path.of(entry).toAbsolutePath().normalize().toString())
                .collect(java.util.stream.Collectors.joining(System.getProperty("path.separator")));
        return List.of("-cp", classpath, LocalProcessSandboxTestHelper.class.getName(), scenario);
    }

    private static Path javaExecutable() throws java.io.IOException {
        String executable = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")
                ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable).toRealPath();
    }

    private static String sha256(Path path) throws Exception {
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(path));
        return HexFormat.of().formatHex(bytes);
    }

    private static SandboxProviderDescriptor descriptor() {
        SandboxPlatform platform = currentPlatform();
        return new SandboxProviderDescriptor("native-helper", "v1", Set.of(platform), platform,
                "native-helper-v1", CAPABILITIES, LIMITS);
    }

    private static SandboxPlatform currentPlatform() { return SandboxPlatform.detectCurrent(); }

    private static SandboxExecutionIdentity identity() {
        return new SandboxExecutionIdentity("tenant-test", "owner-test", "session-test", UUID.randomUUID(), UUID.randomUUID());
    }

    private static SandboxExecutionRequest request() {
        SandboxExecutionIdentity identity = identity();
        SandboxEgressPolicy egress = new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of());
        SandboxExecutionPolicy policy = new SandboxExecutionPolicy("offline", "v1", CAPABILITIES,
                Set.of("python"), Set.of(), Set.of(), LIMITS, 1024 * 1024, 100, false, egress, 60_000);
        SandboxCommand command = new SandboxCommand("python", List.of(), "workspace", Set.of());
        SandboxInputArtifact input = new SandboxInputArtifact("artifact-1", "b".repeat(64), 10, 1);
        return new SandboxExecutionRequest(identity, input, policy, command, LIMITS);
    }
}
