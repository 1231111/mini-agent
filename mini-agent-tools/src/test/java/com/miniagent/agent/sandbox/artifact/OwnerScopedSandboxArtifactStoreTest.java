package com.miniagent.agent.sandbox.artifact;

import com.miniagent.agent.sandbox.spi.SandboxCapability;
import com.miniagent.agent.sandbox.spi.SandboxCommand;
import com.miniagent.agent.sandbox.spi.SandboxEgressPolicy;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.spi.SandboxExecutionPolicy;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import com.miniagent.agent.sandbox.spi.SandboxResourceLimits;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OwnerScopedSandboxArtifactStoreTest {
    private static final Set<PosixFilePermission> PRIVATE = Set.of(PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
    private static final SandboxResourceLimits LIMITS = new SandboxResourceLimits(
            1_000, 512L * 1024 * 1024, 64L * 1024 * 1024, 4, 30_000, 64 * 1024);
    private static final SandboxExecutionPolicy POLICY = new SandboxExecutionPolicy(
            "test-policy", "v1", Set.of(SandboxCapability.NETWORK_ISOLATION), Set.of("python"), Set.of(), Set.of(),
            LIMITS, SandboxBundleCodec.DEFAULT_MAX_BUNDLE_BYTES, SandboxBundleCodec.DEFAULT_MAX_FILES, false,
            new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()), 60_000);

    @TempDir Path temporary;
    private Path base;
    private OwnerScopedSandboxArtifactStore store;
    private final SandboxBundleCodec codec = new SandboxBundleCodec();

    @BeforeEach void setUp() throws Exception {
        temporary = temporary.toRealPath();
        base = Files.createDirectory(temporary.resolve("sandbox-inputs"));
        setPrivatePermissions(base);
        store = new OwnerScopedSandboxArtifactStore(base);
    }

    @AfterEach void clearContexts() {
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void sameDigestIsIsolatedPerOwnerAndEachOwnerCanReadOnlyItsOwnPublishedCopy() throws Exception {
        List<SandboxBundleCodec.Entry> entries = entries("same source bytes");
        bind("tenant-a", 7L, "session-a");
        SandboxInputArtifact first = store.putInput(entries);
        SandboxExecutionRequest firstRequest = request("tenant-a", 7L, "session-a", first);
        try (InputStream opened = store.openVerified(firstRequest)) {
            assertThat(opened.readAllBytes()).isEqualTo(codec.encode(entries));
        }

        bind("tenant-a", 8L, "session-b");
        assertThatThrownBy(() -> store.openVerified(firstRequest)).isInstanceOf(SecurityException.class);
        SandboxInputArtifact second = store.putInput(entries);
        assertThat(second.sha256()).isEqualTo(first.sha256());
        SandboxExecutionRequest secondRequest = request("tenant-a", 8L, "session-b", second);
        try (InputStream opened = store.openVerified(secondRequest)) {
            assertThat(opened.readAllBytes()).isEqualTo(codec.encode(entries));
        }

        List<Path> ownerDirectories = childDirectories();
        assertThat(ownerDirectories).hasSize(2);
        assertThat(ownerDirectories.stream().map(path -> path.getFileName().toString()))
                .allMatch(name -> name.matches("owner-[a-f0-9]{64}"));
        assertThat(ownerDirectories.get(0)).isNotEqualTo(ownerDirectories.get(1));
        for (Path ownerDirectory : ownerDirectories) assertPrivateOwnerDirectory(ownerDirectory);
    }

    @Test void aWrongTenantCannotReadEvenWhenTheUserSessionAndContentDigestMatch() throws Exception {
        bind("tenant-a", 7L, "session-a");
        SandboxInputArtifact artifact = store.putInput(entries("tenant private"));
        SandboxExecutionRequest request = request("tenant-a", 7L, "session-a", artifact);

        bind("tenant-b", 7L, "session-a");
        assertThatThrownBy(() -> store.openVerified(request)).isInstanceOf(SecurityException.class);
        assertThat(childDirectories()).hasSize(1);
    }

    @Test void missingSessionAndMissingOwnerDirectoryAreRejectedWithoutCreatingDirectories() throws Exception {
        bind("tenant-a", 7L, "session-a");
        SandboxInputArtifact artifact = store.putInput(entries("private"));
        SandboxExecutionRequest existingRequest = request("tenant-a", 7L, "session-a", artifact);
        WorkspaceContext.clearSessionOverride();
        assertThatThrownBy(() -> store.openVerified(existingRequest)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> store.putInput(entries("must not create another scope"))).isInstanceOf(SecurityException.class);
        assertThat(childDirectories()).hasSize(1);

        bind("tenant-b", 9L, "session-b");
        SandboxInputArtifact unownedArtifact = codec.validate(new java.io.ByteArrayInputStream(codec.encode(entries("not published"))));
        SandboxExecutionRequest unownedRequest = request("tenant-b", 9L, "session-b", unownedArtifact);
        assertThatThrownBy(() -> store.openVerified(unownedRequest)).isInstanceOf(java.io.IOException.class);
        assertThat(childDirectories()).hasSize(1);
    }

    @Test void requestSessionMustExactlyMatchWorkspaceSession() throws Exception {
        bind("tenant-a", 7L, "session-a");
        SandboxInputArtifact artifact = store.putInput(entries("session bound request"));
        SandboxExecutionRequest otherSession = request("tenant-a", 7L, "session-b", artifact);
        assertThatThrownBy(() -> store.openVerified(otherSession)).isInstanceOf(SecurityException.class);
        assertThat(childDirectories()).hasSize(1);
    }

    @Test void replacingAnOwnerDirectoryCannotRedirectWritesThroughItsPinnedCas() throws Exception {
        bind("tenant-a", 7L, "session-a");
        store.putInput(entries("before replacement"));
        Path ownerRoot = childDirectories().getFirst();
        Path moved = temporary.resolve("moved-owner-directory");
        Files.move(ownerRoot, moved);
        Files.createDirectory(ownerRoot);
        assertThatThrownBy(() -> store.putInput(entries("must not reach replacement")))
                .isInstanceOf(java.io.IOException.class);
        try (var files = Files.list(ownerRoot)) { assertThat(files.count()).isZero(); }
    }

    @Test void replacingTheBaseDirectoryCannotCreateOrWriteAChildInItsReplacement() throws Exception {
        bind("tenant-a", 7L, "session-a");
        Path moved = temporary.resolve("moved-base-directory");
        Files.move(base, moved);
        Files.createDirectory(base);
        setPrivatePermissions(base);
        assertThatThrownBy(() -> store.putInput(entries("must not reach replacement base")))
                .isInstanceOf(java.io.IOException.class);
        try (var files = Files.list(base)) { assertThat(files.count()).isZero(); }
    }

    @Test void tenantAndOwnerAreLengthPrefixedAndNeverUsedAsDirectoryNames() throws Exception {
        bind("ab", 12L, "session-a");
        store.putInput(entries("one"));
        bind("a", 2L, "session-b");
        store.putInput(entries("two"));
        assertThat(childDirectories()).hasSize(2);
        assertThat(childDirectories().stream().map(path -> path.getFileName().toString()))
                .allMatch(name -> name.matches("owner-[a-f0-9]{64}"));
    }

    private List<Path> childDirectories() throws Exception {
        try (var children = Files.list(base)) {
            return children.filter(Files::isDirectory).sorted().toList();
        }
    }

    private static List<SandboxBundleCodec.Entry> entries(String text) {
        return List.of(new SandboxBundleCodec.Entry("workspace/main.py", text.getBytes(StandardCharsets.UTF_8)));
    }

    private static SandboxExecutionRequest request(String tenant, long owner, String session, SandboxInputArtifact input) {
        var identity = new SandboxExecutionIdentity(tenant, Long.toString(owner), session, UUID.randomUUID(), UUID.randomUUID());
        var command = new SandboxCommand("python", List.of(), "workspace", Set.of());
        return new SandboxExecutionRequest(identity, input, POLICY, command, LIMITS);
    }

    private static void bind(String tenant, long user, String session) {
        OwnerContext.setCurrentTenant(tenant);
        OwnerContext.setCurrentUser(user);
        WorkspaceContext.setSessionOverride(session);
    }

    private static void setPrivatePermissions(Path directory) throws Exception {
        if (Files.getFileStore(directory).supportsFileAttributeView("posix"))
            Files.setPosixFilePermissions(directory, PRIVATE);
    }

    private static void assertPrivateOwnerDirectory(Path directory) throws Exception {
        if (Files.getFileStore(directory).supportsFileAttributeView("posix"))
            assertThat(Files.getPosixFilePermissions(directory)).isEqualTo(PRIVATE);
        else if (Files.getFileStore(directory).supportsFileAttributeView("acl")) {
            AclFileAttributeView acl = Files.getFileAttributeView(directory, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            UserPrincipal owner = Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS);
            assertThat(acl.getAcl()).singleElement().satisfies(entry -> {
                assertThat(entry.type()).isEqualTo(AclEntryType.ALLOW);
                assertThat(entry.principal()).isEqualTo(owner);
                assertThat(entry.permissions()).containsAll(java.util.EnumSet.allOf(AclEntryPermission.class));
                assertThat(entry.flags()).isEmpty();
            });
        }
    }
}
