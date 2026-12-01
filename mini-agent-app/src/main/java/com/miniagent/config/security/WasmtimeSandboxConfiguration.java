package com.miniagent.config.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore;
import com.miniagent.agent.sandbox.managed.*;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.sandbox.wasm.*;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.common.io.AtomicFiles;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.security.spec.*;
import java.time.*;
import java.util.*;

/** Final local execution architecture: supervised Wasmtime + WASI, without Docker or a guest OS. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(WasmtimeSandboxProperties.class)
@ConditionalOnProperty(prefix = "agent.tools.wasmtime", name = "enabled", havingValue = "true")
public class WasmtimeSandboxConfiguration {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @Bean public OwnerScopedSandboxArtifactStore wasmtimeArtifactStore(AgentDataPaths dataPaths) throws IOException {
        return new LocalVmSandboxConfiguration().localVmArtifactStore(dataPaths);
    }

    @Bean public WasmtimeInstallation wasmtimeInstallation(WasmtimeSandboxProperties properties,
            AgentDataPaths paths, Environment environment) throws Exception {
        if (environment.getProperty("agent.tools.local-vm.enabled", Boolean.class, false))
            throw new IllegalArgumentException("select exactly one execution backend: Wasmtime is the selected architecture");
        if (Arrays.asList(environment.getActiveProfiles()).contains("prod"))
            throw new IllegalStateException("WASM production platform acceptance and remaining file boundaries must pass before prod startup");
        Path library = Path.of(properties.getLibrary()), module = Path.of(properties.getPythonModule());
        WasmtimeWorker.readPinned(library, properties.getLibrarySha256(), 128 * 1024 * 1024);
        WasmtimeWorker.readPinned(module, properties.getPythonModuleSha256(), 64 * 1024 * 1024);
        Path root = privateChild(paths.root().toAbsolutePath().normalize(), "wasmtime-state");
        Path operations = privateChild(root, "operations"), worker = privateChild(root, "worker");
        KeyPair executionKey = keyPair(root.resolve("execution-key.json"));
        KeyPair policyKey = keyPair(root.resolve("local-policy-key.json"));
        SandboxPlatform platform = SandboxPlatform.detectCurrent();
        var descriptor = new SandboxProviderDescriptor("local-wasmtime", WasmtimeSandboxProvider.VERSION,
                Set.of(platform), platform, WasmtimeSandboxProvider.ISOLATION,
                SandboxExecutionProfiles.WASM_CAPABILITIES, ManagedSandboxRequestFactory.wasiLimits(60));
        String runtimeDigest = SandboxCanonicalizer.sha256((properties.getLibrarySha256() + "\n"
                + properties.getPythonModuleSha256()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        Path evidenceFile = root.resolve("local-runtime-policy.json");
        SandboxPlatformAcceptanceEvidence evidence;
        if (!Files.exists(evidenceFile, LinkOption.NOFOLLOW_LINKS)) {
            Instant now = Instant.now();
            var unsigned = new SandboxPlatformAcceptanceEvidence("local-runtime-policy-v1", descriptor.providerId(), descriptor.providerVersion(),
                    SandboxCanonicalizer.descriptorDigest(descriptor), platform, platform, descriptor.isolationKind(), runtimeDigest,
                    now, now.plus(Duration.ofDays(3650)), "local-policy", "pending");
            Signature signer = Signature.getInstance("Ed25519"); signer.initSign(policyKey.getPrivate()); signer.update(unsigned.canonicalPayload());
            var tree = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.valueToTree(unsigned);
            tree.put("signature", Base64.getEncoder().encodeToString(signer.sign()));
            byte[] bytes = JSON.writeValueAsBytes(tree);
            try { AtomicFiles.writeNewExistingParent(evidenceFile, out -> out.write(bytes)); }
            catch (FileAlreadyExistsException concurrentBootstrap) { /* Read and validate the winning installation policy. */ }
        }
        evidence = JSON.readValue(boundedFile(evidenceFile), SandboxPlatformAcceptanceEvidence.class);
        if (!evidence.evidenceDigest().equals(runtimeDigest)
                || !evidence.descriptorSha256().equals(SandboxCanonicalizer.descriptorDigest(descriptor)))
            throw new IOException("WASM_INSTALLATION_CHANGED: retain old operation records and install upgraded runtime separately");
        return new WasmtimeInstallation(library, properties.getLibrarySha256(), module, properties.getPythonModuleSha256(),
                operations, worker, executionKey, policyKey, descriptor, evidence);
    }

    @Bean(destroyMethod = "close") public WasmtimeSandboxProvider wasmtimeProvider(WasmtimeInstallation install,
            OwnerScopedSandboxArtifactStore artifacts) throws IOException {
        return new WasmtimeSandboxProvider(install.descriptor(), install.evidence(), "local-execution", install.executionKey().getPrivate(),
                artifacts, new FileWasmOperationStore(install.operations()), install.library(), install.libraryDigest(),
                install.module(), install.moduleDigest(), install.worker());
    }

    @Bean public SandboxProviderRegistry wasmtimeRegistry(WasmtimeInstallation install, WasmtimeSandboxProvider provider) {
        var trust = new Ed25519SandboxTrustStore(Map.of("local-execution", encode(install.executionKey().getPublic().getEncoded())), Set.of(),
                Map.of("local-policy", encode(install.policyKey().getPublic().getEncoded())), Set.of());
        Clock clock = Clock.systemUTC();
        var age = Duration.ofDays(3650);
        var validator = new SandboxReceiptValidator(trust.receiptVerifier(), trust.platformEvidenceVerifier(),
                new SandboxReceiptValidationPolicy(Set.of(1), Duration.ofDays(1), Duration.ofSeconds(2), age), clock);
        return SandboxProviderRegistry.localRuntimePolicy(provider.descriptor().providerId(),
                List.of(new SandboxProviderRegistration(provider, List.of(install.evidence()))), trust.platformEvidenceVerifier(),
                validator, clock, age, Duration.ofSeconds(2));
    }

    @Bean public ManagedSandboxExecutionCoordinator wasmtimeCoordinator(SandboxProviderRegistry registry,
            SandboxOperationJournal journal, OwnerScopedSandboxArtifactStore artifacts) {
        return new ManagedSandboxExecutionCoordinator(registry, journal, new FileSandboxInputVerifier(artifacts),
                new FileSandboxOutputVerifier(artifacts), 2);
    }

    @Bean public ManagedSandboxRequestFactory wasmtimeRequestFactory(OwnerScopedSandboxArtifactStore artifacts) {
        return new ManagedSandboxRequestFactory(artifacts, true);
    }

    @Bean public ManagedSandboxValidationVerifier wasmtimeValidationVerifier(ManagedSandboxExecutionCoordinator coordinator,
            ManagedSandboxRequestFactory factory) {
        return new LocalVmSandboxConfiguration.SandboxValidationVerifier(coordinator, factory);
    }

    public record WasmtimeInstallation(Path library, String libraryDigest, Path module, String moduleDigest,
            Path operations, Path worker, KeyPair executionKey, KeyPair policyKey,
            SandboxProviderDescriptor descriptor, SandboxPlatformAcceptanceEvidence evidence) { }

    static Path privateChild(Path parent, String name) throws IOException {
        if (!parent.toRealPath().equals(parent) || !name.matches("[a-z-]+")) throw new IOException("WASM_PRIVATE_PARENT_INVALID");
        Path child = parent.resolve(name);
        try {
            if (Files.getFileStore(parent).supportsFileAttributeView("posix"))
                Files.createDirectory(child, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else {
                UserPrincipal owner = Files.getOwner(parent, LinkOption.NOFOLLOW_LINKS);
                var grant = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                        .setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT).build();
                Files.createDirectory(child, new FileAttribute<List<AclEntry>>() {
                    public String name() { return "acl:acl"; }
                    public List<AclEntry> value() { return List.of(grant); }
                });
            }
        } catch (FileAlreadyExistsException exists) { /* Existing installation state is never replaced. */ }
        if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) || !child.toRealPath().equals(child))
            throw new IOException("WASM_PRIVATE_DIRECTORY_UNSAFE");
        if (Files.getFileStore(child).supportsFileAttributeView("posix")) {
            if (!Files.getPosixFilePermissions(child).equals(PosixFilePermissions.fromString("rwx------")))
                throw new IOException("WASM_PRIVATE_DIRECTORY_PERMISSIONS");
        } else {
            var acl = Files.getFileAttributeView(child, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).getAcl();
            if (acl.size() != 1 || acl.getFirst().type() != AclEntryType.ALLOW
                    || !acl.getFirst().principal().equals(Files.getOwner(child, LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("WASM_PRIVATE_DIRECTORY_ACL");
        }
        return child;
    }

    private static KeyPair keyPair(Path file) throws Exception {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            KeyPair created = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] bytes = JSON.writeValueAsBytes(Map.of("privateKey", encode(created.getPrivate().getEncoded()),
                    "publicKey", encode(created.getPublic().getEncoded())));
            try { AtomicFiles.writeNewExistingParent(file, out -> out.write(bytes)); }
            catch (FileAlreadyExistsException concurrentBootstrap) { /* Read winning key, never overwrite. */ }
        }
        var value = JSON.readTree(boundedFile(file));
        var factory = KeyFactory.getInstance("Ed25519");
        var publicKey = factory.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(value.path("publicKey").asText())));
        var privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(value.path("privateKey").asText())));
        var signature = Signature.getInstance("Ed25519"); signature.initSign(privateKey); signature.update(new byte[]{1, 2, 3});
        byte[] proof = signature.sign(); signature.initVerify(publicKey); signature.update(new byte[]{1, 2, 3});
        if (!signature.verify(proof)) throw new IOException("WASM_INSTALLATION_KEY_MISMATCH");
        return new KeyPair(publicKey, privateKey);
    }

    private static byte[] boundedFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().equals(file) || Files.size(file) > 32768)
            throw new IOException("WASM_INSTALLATION_STATE_INVALID");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(32769);
            if (bytes.length > 32768) throw new IOException("WASM_INSTALLATION_STATE_TOO_LARGE");
            return bytes;
        }
    }

    private static String encode(byte[] bytes) { return Base64.getEncoder().encodeToString(bytes); }
}
