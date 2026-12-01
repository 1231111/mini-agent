package com.miniagent.config.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.spi.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class LocalVmSandboxConfigurationTest {
    @TempDir Path root;
    @BeforeEach void canonical() throws Exception { root = root.toRealPath(); }

    @Test void defaultConfigurationNeverLoadsOrLaunchesAProvider() {
        new ApplicationContextRunner().withUserConfiguration(LocalVmSandboxConfiguration.class)
                .run(context -> assertThat(context).doesNotHaveBean(SandboxProviderRegistry.class));
    }

    @Test void enablingWithoutExplicitPinnedInstallFilesFailsClosed() {
        new ApplicationContextRunner().withUserConfiguration(LocalVmSandboxConfiguration.class)
                .withPropertyValues("agent.tools.local-vm.enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test void registrationReadsAreBoundedAndRequireExactContentIdentity() throws Exception {
        Path file = Files.writeString(root.resolve("descriptor.json"), "{}");
        String digest = SandboxCanonicalizer.sha256(Files.readAllBytes(file));
        assertThat(LocalVmSandboxConfiguration.readPinned(file.toString(), digest)).containsExactly((byte) '{', (byte) '}');
        assertThatThrownBy(() -> LocalVmSandboxConfiguration.readPinned(file.toString(), "a".repeat(64)))
                .isInstanceOf(java.io.IOException.class);
        Files.write(file, new byte[128 * 1024 + 1]);
        assertThatThrownBy(() -> LocalVmSandboxConfiguration.readPinned(file.toString(), digest))
                .isInstanceOf(java.io.IOException.class);
    }

    @Test void remoteRunnerAndSelfApprovedTrustCannotBecomeLocalVmRegistrations() throws Exception {
        SandboxPlatform current = SandboxPlatform.detectCurrent();
        SandboxPlatform remote = current == SandboxPlatform.LINUX ? SandboxPlatform.WINDOWS : SandboxPlatform.LINUX;
        var remoteConfiguration = properties(new SandboxProviderDescriptor("local-vm", "v1", Set.of(current), remote,
                "qemu-vm", Set.of(SandboxCapability.DISPOSABLE_MICRO_VM), limits()), current);
        assertThatThrownBy(() -> new LocalVmSandboxConfiguration().localVmSandboxProviderRegistry(remoteConfiguration))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exact host platform");
        var configuration = properties(new SandboxProviderDescriptor("local-vm", "v1", Set.of(current), current,
                "qemu-vm", Set.of(SandboxCapability.DISPOSABLE_MICRO_VM), limits()), current);
        var sameKey = Base64.getEncoder().encodeToString(KeyPairGenerator.getInstance("Ed25519")
                .generateKeyPair().getPublic().getEncoded());
        configuration.setReceiptPublicKeys(Map.of("run", sameKey));
        configuration.setEvidencePublicKeys(Map.of("accept", sameKey));
        var selfApproved = configuration;
        assertThatThrownBy(() -> new LocalVmSandboxConfiguration().localVmSandboxProviderRegistry(selfApproved))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("separate trust roots");
    }

    private LocalVmSandboxProperties properties(SandboxProviderDescriptor descriptor, SandboxPlatform client) throws Exception {
        var json = new ObjectMapper().findAndRegisterModules();
        Path descriptorPath = root.resolve("descriptor.json");
        Files.write(descriptorPath, json.writeValueAsBytes(descriptor));
        var evidence = new SandboxPlatformAcceptanceEvidence("acceptance-v1", descriptor.providerId(), descriptor.providerVersion(),
                SandboxCanonicalizer.descriptorDigest(descriptor), client, descriptor.runnerPlatform(), descriptor.isolationKind(),
                "c".repeat(64), Instant.now().minusSeconds(5), Instant.now().plusSeconds(60), "accept-key", "not-a-signature");
        Path evidencePath = root.resolve("evidence.json");
        Files.write(evidencePath, json.writeValueAsBytes(evidence));
        var configuration = new LocalVmSandboxProperties();
        configuration.setDescriptorFile(descriptorPath.toString());
        configuration.setDescriptorSha256(SandboxCanonicalizer.sha256(Files.readAllBytes(descriptorPath)));
        configuration.setPlatformEvidenceFile(evidencePath.toString());
        configuration.setPlatformEvidenceFileSha256(SandboxCanonicalizer.sha256(Files.readAllBytes(evidencePath)));
        return configuration;
    }
    private static SandboxResourceLimits limits() { return new SandboxResourceLimits(1_000, 1_048_576, 1_048_576, 1, 1_000, 1_024); }
}
