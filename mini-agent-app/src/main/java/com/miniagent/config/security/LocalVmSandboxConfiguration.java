package com.miniagent.config.security;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.local.LocalProcessSandboxProvider;
import com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore;
import com.miniagent.agent.sandbox.managed.FileSandboxInputVerifier;
import com.miniagent.agent.sandbox.managed.FileSandboxOutputVerifier;
import com.miniagent.agent.sandbox.managed.SandboxInputVerifier;
import com.miniagent.agent.sandbox.managed.SandboxOutputVerifier;
import com.miniagent.agent.sandbox.managed.SandboxOperationJournal;
import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.ManagedSandboxRequestFactory;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.common.io.AgentDataPaths;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.nio.file.FileAlreadyExistsException;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Explicit local-VM provider registration. Loading a registry does not enable
 * sandbox_exec, grant file capabilities, or bypass production readiness.
 * Install files must additionally be protected by the host service ACL.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LocalVmSandboxProperties.class)
@ConditionalOnProperty(prefix = "agent.tools.local-vm", name = "enabled", havingValue = "true")
public class LocalVmSandboxConfiguration {
    private static final int MAX_REGISTRATION_BYTES = 128 * 1024;

    @Bean
    public SandboxProviderRegistry localVmSandboxProviderRegistry(LocalVmSandboxProperties configuration) throws IOException {
        requireDuration(configuration.getControlTimeoutMs(), 100, 30_000, "control timeout");
        requireDuration(configuration.getReceiptMaxAgeMs(), 1_000, 3_600_000, "receipt max age");
        requireDuration(configuration.getEvidenceMaxAgeMs(), 1_000, 30L * 86_400_000, "evidence max age");
        requireDuration(configuration.getAllowedClockSkewMs(), 0, 30_000, "clock skew");
        ObjectMapper json = new ObjectMapper().findAndRegisterModules()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        SandboxProviderDescriptor descriptor = json.readValue(readPinned(configuration.getDescriptorFile(),
                configuration.getDescriptorSha256()), SandboxProviderDescriptor.class);
        SandboxPlatformAcceptanceEvidence evidence = json.readValue(readPinned(configuration.getPlatformEvidenceFile(),
                configuration.getPlatformEvidenceFileSha256()), SandboxPlatformAcceptanceEvidence.class);
        SandboxPlatform platform = SandboxPlatform.detectCurrent();
        if (descriptor.runnerPlatform() != platform || !descriptor.clientPlatforms().equals(Set.of(platform))
                || evidence.clientPlatform() != platform || evidence.runnerPlatform() != platform
                || !descriptor.capabilities().contains(SandboxCapability.DISPOSABLE_MICRO_VM))
            throw new IllegalArgumentException("local VM registration must attest a disposable VM on this exact host platform");
        requireSeparateTrustRoots(configuration);
        var trust = new Ed25519SandboxTrustStore(configuration.getReceiptPublicKeys(), configuration.getRevokedReceiptKeyIds(),
                configuration.getEvidencePublicKeys(), configuration.getRevokedEvidenceKeyIds());
        Clock clock = Clock.systemUTC();
        Duration skew = Duration.ofMillis(configuration.getAllowedClockSkewMs());
        Duration evidenceAge = Duration.ofMillis(configuration.getEvidenceMaxAgeMs());
        var validator = new SandboxReceiptValidator(trust.receiptVerifier(), trust.platformEvidenceVerifier(),
                new SandboxReceiptValidationPolicy(Set.of(1), Duration.ofMillis(configuration.getReceiptMaxAgeMs()),
                        skew, evidenceAge), clock);
        var provider = new LocalProcessSandboxProvider(descriptor, absolute(configuration.getHelperExecutable()),
                configuration.getHelperSha256(), configuration.getHelperArguments(),
                Duration.ofMillis(configuration.getControlTimeoutMs()));
        return new SandboxProviderRegistry(descriptor.providerId(), List.of(new SandboxProviderRegistration(provider, List.of(evidence))),
                trust.platformEvidenceVerifier(), validator, clock, evidenceAge, skew);
    }

    @Bean
    public OwnerScopedSandboxArtifactStore localVmArtifactStore(AgentDataPaths dataPaths) throws IOException {
        Path dataRoot = dataPaths.root().toAbsolutePath().normalize();
        if (!dataRoot.equals(dataRoot.toRealPath())) throw new IOException("sandbox CAS data root is not canonical");
        Path casRoot = dataRoot.resolve("sandbox-cas");
        try {
            if (Files.getFileStore(dataRoot).supportsFileAttributeView("posix")) {
                Files.createDirectory(casRoot, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.util.Set.of(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                        java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE)));
            } else if (Files.getFileStore(dataRoot).supportsFileAttributeView("acl")) {
                var owner = Files.getOwner(dataRoot, LinkOption.NOFOLLOW_LINKS);
                var grant = java.nio.file.attribute.AclEntry.newBuilder().setPrincipal(owner)
                        .setType(java.nio.file.attribute.AclEntryType.ALLOW)
                        .setPermissions(java.util.EnumSet.allOf(java.nio.file.attribute.AclEntryPermission.class)).build();
                Files.createDirectory(casRoot, new java.nio.file.attribute.FileAttribute<List<java.nio.file.attribute.AclEntry>>() {
                    @Override public String name() { return "acl:acl"; }
                    @Override public List<java.nio.file.attribute.AclEntry> value() { return List.of(grant); }
                });
            } else throw new IOException("sandbox CAS requires a private filesystem permission model");
        }
        catch (FileAlreadyExistsException exists) { /* validate; never recursively create through links */ }
        if (!Files.isDirectory(casRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(casRoot)
                || !casRoot.toRealPath().equals(casRoot)) throw new IOException("sandbox CAS root is linked or non-canonical");
        if (Files.getFileStore(casRoot).supportsFileAttributeView("acl")) {
            var owner = Files.getOwner(casRoot, LinkOption.NOFOLLOW_LINKS);
            var view = Files.getFileAttributeView(casRoot, java.nio.file.attribute.AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null || view.getAcl().size() != 1 || view.getAcl().getFirst().type() != java.nio.file.attribute.AclEntryType.ALLOW
                    || !view.getAcl().getFirst().principal().equals(owner) || !view.getAcl().getFirst().flags().isEmpty())
                throw new IOException("sandbox CAS root must have a private service-owner ACL");
        }
        return new OwnerScopedSandboxArtifactStore(casRoot);
    }

    @Bean
    public SandboxInputVerifier localVmInputVerifier(OwnerScopedSandboxArtifactStore store) {
        return new FileSandboxInputVerifier(store);
    }

    @Bean
    public SandboxOutputVerifier localVmOutputVerifier(OwnerScopedSandboxArtifactStore store) {
        return new FileSandboxOutputVerifier(store);
    }

    @Bean
    public ManagedSandboxExecutionCoordinator localVmExecutionCoordinator(SandboxProviderRegistry registry,
            SandboxOperationJournal journal, SandboxInputVerifier inputs, SandboxOutputVerifier outputs) {
        return new ManagedSandboxExecutionCoordinator(registry, journal, inputs, outputs, 4);
    }

    @Bean
    public ManagedSandboxRequestFactory localVmSandboxRequestFactory(OwnerScopedSandboxArtifactStore store) {
        return new ManagedSandboxRequestFactory(store);
    }

    @Bean
    public SandboxValidationVerifier localVmSandboxValidationVerifier(
            ManagedSandboxExecutionCoordinator coordinator, ManagedSandboxRequestFactory factory) {
        return new SandboxValidationVerifier(coordinator, factory);
    }

    /** Revalidates durable proof selectors; no selector alone grants authority. */
    static final class SandboxValidationVerifier implements com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier {
        private final ManagedSandboxExecutionCoordinator coordinator;
        private final ManagedSandboxRequestFactory factory;

        SandboxValidationVerifier(ManagedSandboxExecutionCoordinator coordinator, ManagedSandboxRequestFactory factory) {
            this.coordinator = coordinator;
            this.factory = factory;
        }

        @Override
        public boolean verify(com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef reference, String command) {
            if (reference == null || command == null || command.isBlank()) return false;
            try {
                if (!com.miniagent.agent.sandbox.managed.SandboxValidationContext.matches(reference.identity())) return false;
                var result = coordinator.resume(reference.identity());
                if (reference.outcome() == com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef.Outcome.SUCCESS) {
                    if (result.completion().isEmpty()) return false;
                    var completion = result.completion().orElseThrow();
                    return reference.equals(com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef.from(completion))
                            && factory.matchesCurrentSnapshot(completion.request(), command,
                            com.miniagent.agent.tool.BuiltinTools.effectiveWorkspaceRoot());
                }
                if (result.failure().isEmpty()) return false;
                var failure = result.failure().orElseThrow();
                return reference.equals(com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef.from(failure))
                        && factory.matchesCurrentSnapshot(failure.request(), command,
                        com.miniagent.agent.tool.BuiltinTools.effectiveWorkspaceRoot());
            } catch (RuntimeException | java.io.IOException unavailable) {
                return false;
            }
        }
    }

    private static void requireDuration(long value, long minimum, long maximum, String field) {
        if (value < minimum || value > maximum) throw new IllegalArgumentException("local VM " + field + " is invalid");
    }

    private static void requireSeparateTrustRoots(LocalVmSandboxProperties configuration) {
        var receipts = configuration.getReceiptPublicKeys();
        var evidence = configuration.getEvidencePublicKeys();
        if (receipts == null || evidence == null) throw new IllegalArgumentException("local VM trust roots are missing");
        for (String receipt : receipts.values()) for (String approval : evidence.values()) {
            if (receipt == null || approval == null || java.security.MessageDigest.isEqual(
                    Base64.getDecoder().decode(receipt), Base64.getDecoder().decode(approval)))
                throw new IllegalArgumentException("local VM execution and platform acceptance need separate trust roots");
        }
    }

    private static Path absolute(String requested) {
        if (requested == null || requested.isBlank()) throw new IllegalArgumentException("local VM install path is missing");
        Path path = Path.of(requested);
        if (!path.isAbsolute()) throw new IllegalArgumentException("local VM install paths must be absolute");
        return path.normalize();
    }

    static byte[] readPinned(String requested, String digest) throws IOException {
        if (digest == null || !digest.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("local VM registration SHA-256 is missing or invalid");
        Path path = absolute(requested);
        Path parent = path.getRoot();
        for (Path part : parent.relativize(path.getParent())) {
            parent = parent.resolve(part);
            BasicFileAttributes directory = Files.readAttributes(parent, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!directory.isDirectory() || directory.isSymbolicLink() || !parent.toRealPath().equals(parent))
                throw new IOException("local VM install directory is linked or non-canonical");
        }
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isSymbolicLink() || before.size() > MAX_REGISTRATION_BYTES
                || !path.toRealPath().equals(path)) throw new IOException("local VM registration file is unsafe");
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_REGISTRATION_BYTES + 1);
        }
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (bytes.length > MAX_REGISTRATION_BYTES || bytes.length != before.size() || !after.isRegularFile()
                || !Objects.equals(before.fileKey(), after.fileKey()) || before.size() != after.size()
                || !before.creationTime().equals(after.creationTime()) || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !SandboxCanonicalizer.sha256(bytes).equals(digest))
            throw new IOException("local VM registration identity or SHA-256 changed");
        return bytes;
    }
}
