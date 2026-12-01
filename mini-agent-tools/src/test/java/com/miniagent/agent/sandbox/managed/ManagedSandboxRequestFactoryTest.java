package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore;
import com.miniagent.agent.sandbox.artifact.SandboxBundleCodec;
import com.miniagent.agent.sandbox.spi.SandboxCapability;
import com.miniagent.agent.sandbox.spi.SandboxCommandArgument;
import com.miniagent.agent.sandbox.spi.SandboxEgressPolicy;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.agent.effect.NativeSandboxSnapshotReader;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ManagedSandboxRequestFactoryTest {
    private static final Set<PosixFilePermission> OWNER_ONLY = Set.of(PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
    private static final String SHELL = "printf 'inside vm only\\n'\n";

    @TempDir Path temporary;
    private Path workspace;
    private Path casRoot;
    private OwnerScopedSandboxArtifactStore store;
    private ManagedSandboxRequestFactory factory;

    @BeforeEach void setUp() throws Exception {
        workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        casRoot = Files.createDirectory(temporary.resolve("sandbox-cas")).toRealPath();
        makePrivate(casRoot);
        store = new OwnerScopedSandboxArtifactStore(casRoot);
        factory = new ManagedSandboxRequestFactory(store);
        OwnerContext.setCurrentTenant("tenant-test");
        OwnerContext.setCurrentUser(41L);
        WorkspaceContext.setRootOverride(workspace);
        WorkspaceContext.setSessionOverride("session-test");
    }

    @AfterEach void clearScope() {
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void buildsAnOfflineVmRequestAndStoresCommandOnlyInOwnerCasBundle() throws Exception {
        requireSecureDirectoryRelativeTraversal();
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/main.py"), "print('ok')\n");
        Files.writeString(workspace.resolve(".env"), "TOKEN=do-not-include\n");
        Files.createDirectories(workspace.resolve("target"));
        Files.writeString(workspace.resolve("target/generated.bin"), "ignored-build-output");
        Files.createDirectories(workspace.resolve(".ssh"));
        Files.writeString(workspace.resolve(".ssh/id_ed25519"), "private-key");

        UUID executionId = UUID.randomUUID();
        UUID actionId = UUID.randomUUID();
        SandboxExecutionRequest request = factory.create(executionId, actionId, SHELL, 900, workspace);

        assertThat(request.identity().tenantId()).isEqualTo("tenant-test");
        assertThat(request.identity().ownerId()).isEqualTo("41");
        assertThat(request.identity().sessionId()).isEqualTo("session-test");
        assertThat(request.identity().executionId()).isEqualTo(executionId);
        assertThat(request.identity().idempotencyKey()).isEqualTo(actionId);
        assertThat(request.command().executableProfileId()).isEqualTo(ManagedSandboxRequestFactory.EXECUTABLE_PROFILE);
        assertThat(request.command().arguments()).containsExactly(SandboxCommandArgument.workspacePath(
                "workspace/" + ManagedSandboxRequestFactory.COMMAND_DIRECTORY + "/command-" + actionId + ".sh"));
        assertThat(request.command().environmentBindingIds()).isEmpty();
        assertThat(request.policy().allowedExecutableProfileIds()).containsExactly(ManagedSandboxRequestFactory.EXECUTABLE_PROFILE);
        assertThat(request.policy().requiredCapabilities()).containsAll(Set.of(
                SandboxCapability.DISPOSABLE_MICRO_VM, SandboxCapability.IMMUTABLE_INPUT_SNAPSHOT,
                SandboxCapability.BOUNDED_SCRATCH_STORAGE, SandboxCapability.NETWORK_ISOLATION,
                SandboxCapability.ENFORCED_CPU_LIMIT, SandboxCapability.ENFORCED_MEMORY_LIMIT,
                SandboxCapability.ENFORCED_PROCESS_LIMIT, SandboxCapability.ENFORCED_STORAGE_LIMIT,
                SandboxCapability.ENFORCED_TIMEOUT, SandboxCapability.ENFORCED_OUTPUT_LIMIT,
                SandboxCapability.DURABLE_OPERATION_STATUS, SandboxCapability.CANCELLATION_AND_CLEANUP,
                SandboxCapability.SIGNED_RECEIPTS));
        assertThat(request.policy().egressPolicy().mode()).isEqualTo(SandboxEgressPolicy.Mode.DENY_ALL);
        assertThat(request.requestedLimits().timeoutMillis()).isEqualTo(ManagedSandboxRequestFactory.MAX_TIMEOUT_SECONDS * 1_000L);
        assertThat(request.input().fileCount()).isEqualTo(2);

        List<SandboxBundleCodec.Entry> expectedEntries = List.of(
                new SandboxBundleCodec.Entry("workspace/src/main.py", "print('ok')\n".getBytes(StandardCharsets.UTF_8)),
                new SandboxBundleCodec.Entry("workspace/" + ManagedSandboxRequestFactory.COMMAND_DIRECTORY
                        + "/command-" + actionId + ".sh", SHELL.getBytes(StandardCharsets.UTF_8)));
        byte[] expectedBundle = new SandboxBundleCodec().encode(expectedEntries);
        try (InputStream opened = store.openVerified(request)) {
            byte[] actual = opened.readAllBytes();
            assertThat(actual).containsSequence(SHELL.getBytes(StandardCharsets.UTF_8));
            assertThat(actual).isEqualTo(expectedBundle);
            assertThat(new SandboxBundleCodec().validate(new java.io.ByteArrayInputStream(actual)))
                    .isEqualTo(request.input());
        }
        String serializedRequestFields = request.command().toString() + request.policy().toString();
        assertThat(serializedRequestFields).doesNotContain(SHELL);
        assertThat(Files.readString(workspace.resolve("src/main.py"))).isEqualTo("print('ok')\n");
    }

    @Test void currentInputCaptureDoesNotPublishAndVerificationDetectsWorkspaceChanges() throws Exception {
        requireSecureDirectoryRelativeTraversal();
        Files.writeString(workspace.resolve("input.txt"), "before");
        UUID actionId = UUID.randomUUID();
        SandboxInputArtifact preview = factory.captureCurrentInput(actionId, SHELL, workspace);
        try (var paths = Files.list(casRoot)) { assertThat(paths.toList()).isEmpty(); }

        SandboxExecutionRequest request = factory.create(UUID.randomUUID(), actionId, SHELL, 10, workspace);
        assertThat(preview).isEqualTo(request.input());
        factory.verifyCurrentInput(request, SHELL, workspace);

        Files.writeString(workspace.resolve("input.txt"), "after");
        assertThatThrownBy(() -> factory.verifyCurrentInput(request, SHELL, workspace))
                .isInstanceOf(java.io.IOException.class)
                .hasMessage("sandbox workspace input changed after request creation");
    }

    @Test void reservedCommandDestinationConflictFailsBeforeCasPublication() throws Exception {
        requireSecureDirectoryRelativeTraversal();
        UUID actionId = UUID.randomUUID();
        Path reserved = workspace.resolve(ManagedSandboxRequestFactory.COMMAND_DIRECTORY)
                .resolve("command-" + actionId + ".sh");
        Files.createDirectories(reserved.getParent());
        Files.writeString(reserved, "untrusted pre-existing target");

        assertThatThrownBy(() -> factory.create(UUID.randomUUID(), actionId, SHELL, 10, workspace))
                .isInstanceOf(SecurityException.class)
                .hasMessage("reserved sandbox command directory already exists");
        try (var paths = Files.list(casRoot)) { assertThat(paths.toList()).isEmpty(); }
    }

    @Test void symlinkIsRejectedWithoutFollowingItOrPublishingInput() throws Exception {
        requireSecureDirectoryRelativeTraversal();
        Path outside = temporary.resolve("outside.txt");
        Files.writeString(outside, "outside-secret");
        try { Files.createSymbolicLink(workspace.resolve("linked.txt"), outside); }
        catch (UnsupportedOperationException | SecurityException | java.io.IOException unavailable) {
            Assumptions.abort("test filesystem cannot create a symbolic link");
        }

        assertThatThrownBy(() -> factory.create(UUID.randomUUID(), UUID.randomUUID(), SHELL, 10, workspace))
                .isInstanceOf(java.io.IOException.class);
        try (var paths = Files.list(casRoot)) { assertThat(paths.toList()).isEmpty(); }
        assertThat(Files.readString(outside)).isEqualTo("outside-secret");
    }

    @Test void hardLinksAreRejectedWhenTheFilesystemCanCreateThem() throws Exception {
        requireSecureDirectoryRelativeTraversal();
        Path original = workspace.resolve("original.txt");
        Files.writeString(original, "same inode");
        try { Files.createLink(workspace.resolve("linked.txt"), original); }
        catch (UnsupportedOperationException | SecurityException | java.io.IOException unavailable) {
            Assumptions.abort("test filesystem cannot create a hard link");
        }

        assertThatThrownBy(() -> factory.create(UUID.randomUUID(), UUID.randomUUID(), SHELL, 10, workspace))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("HARDLINK_UNSAFE");
        try (var paths = Files.list(casRoot)) { assertThat(paths.toList()).isEmpty(); }
    }

    @Test void rejectsInvalidOwnerWorkspaceAndOversizedCommandBeforePublishing() throws Exception {
        UUID actionId = UUID.randomUUID();
        OwnerContext.clearCurrentUser();
        assertThatThrownBy(() -> factory.create(UUID.randomUUID(), actionId, SHELL, 10, workspace))
                .isInstanceOf(SecurityException.class);
        OwnerContext.setCurrentUser(41L);

        WorkspaceContext.setRootOverride(temporary);
        assertThatThrownBy(() -> factory.create(UUID.randomUUID(), actionId, SHELL, 10, workspace))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("canonical workspace override");
        WorkspaceContext.setRootOverride(workspace);

        assertThatThrownBy(() -> factory.create(UUID.randomUUID(), actionId,
                "x".repeat(ManagedSandboxRequestFactory.MAX_COMMAND_BYTES + 1), 10, workspace))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("sandbox command script exceeds its UTF-8 byte limit");
        try (var paths = Files.list(casRoot)) { assertThat(paths.toList()).isEmpty(); }
    }

    @Test void unsupportedFilesystemAccessFailsClosedWithoutPathBasedFallback() throws Exception {
        if (NativeSandboxSnapshotReader.available()) Assumptions.abort("native descriptor snapshot backend is available");
        assertThatThrownBy(() -> factory.create(UUID.randomUUID(), UUID.randomUUID(), SHELL, 10, workspace))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("native descriptor backend");
        try (var paths = Files.list(casRoot)) { assertThat(paths.toList()).isEmpty(); }
    }

    private void requireSecureDirectoryRelativeTraversal() throws Exception {
        Assumptions.assumeTrue(NativeSandboxSnapshotReader.available(),
                "host does not provide the native descriptor snapshot backend");
    }

    private static void makePrivate(Path path) throws Exception {
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, OWNER_ONLY);
            return;
        }
        if (!Files.getFileStore(path).supportsFileAttributeView("acl")) return;
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        UserPrincipal owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
        AclEntry grant = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
        view.setAcl(new ArrayList<>(List.of(grant)));
    }
}
