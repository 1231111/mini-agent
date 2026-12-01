package com.miniagent.agent.sandbox.spi;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;

/** Versioned fixed-order, length-prefixed canonical payloads used for stable digests and signatures. */
public final class SandboxCanonicalizer {
    public static final int CANONICAL_SCHEMA_VERSION = 1;
    private static final int MAX_CANONICAL_PAYLOAD_BYTES = 1_048_576;
    private static final int MAX_FIELD_BYTES = 65_536;
    private static final int MAX_COLLECTION_ITEMS = 4096;

    private SandboxCanonicalizer() { }

    public static String descriptorDigest(SandboxProviderDescriptor descriptor) {
        return sha256(descriptorPayload(descriptor));
    }

    public static String policyDigest(SandboxExecutionPolicy policy) {
        return sha256(policyPayload(policy));
    }

    public static String requestDigest(SandboxExecutionRequest request) {
        return sha256(requestPayload(request));
    }

    public static String egressDigest(SandboxEgressPolicy policy) {
        return sha256(egressPayload(policy));
    }

    public static String sha256(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is unavailable", impossible); }
    }

    static byte[] platformEvidencePayload(SandboxPlatformAcceptanceEvidence evidence) {
        return encode("platform-acceptance-evidence", out -> {
            header(out, "platform-acceptance-evidence");
            text(out, evidence.evidenceId()); text(out, evidence.providerId()); text(out, evidence.providerVersion());
            text(out, evidence.descriptorSha256()); text(out, evidence.clientPlatform().name());
            text(out, evidence.runnerPlatform().name()); text(out, evidence.isolationKind());
            text(out, evidence.evidenceDigest()); instant(out, evidence.issuedAt()); instant(out, evidence.expiresAt());
            text(out, evidence.signerKeyId());
        });
    }

    static String platformEvidenceDigest(SandboxPlatformAcceptanceEvidence evidence) {
        byte[] signedPayload = platformEvidencePayload(evidence);
        return sha256(encode("signed-platform-evidence", out -> {
            header(out, "signed-platform-evidence"); bytes(out, signedPayload); text(out, evidence.signature());
        }));
    }

    static byte[] descriptorPayload(SandboxProviderDescriptor descriptor) {
        return encode("provider-descriptor", out -> {
            header(out, "provider-descriptor"); text(out, descriptor.providerId()); text(out, descriptor.providerVersion());
            enumValues(out, descriptor.clientPlatforms()); text(out, descriptor.runnerPlatform().name());
            text(out, descriptor.isolationKind()); enumValues(out, descriptor.capabilities()); limits(out, descriptor.maximumLimits());
        });
    }

    static byte[] policyPayload(SandboxExecutionPolicy policy) {
        return encode("execution-policy", out -> {
            header(out, "execution-policy"); text(out, policy.profileId()); text(out, policy.profileVersion());
            enumValues(out, policy.requiredCapabilities()); sortedTexts(out, policy.allowedExecutableProfileIds());
            sortedTexts(out, policy.allowedArgumentBindingIds());
            sortedTexts(out, policy.allowedEnvironmentBindingIds()); limits(out, policy.maximumLimits());
            out.writeLong(policy.maximumInputBytes()); out.writeInt(policy.maximumInputFiles());
            out.writeBoolean(policy.requireArtifactOutput());
            bytes(out, egressPayload(policy.egressPolicy())); out.writeLong(policy.receiptValidityMillis());
        });
    }

    private static byte[] egressPayload(SandboxEgressPolicy policy) {
        return encode("egress-policy", out -> {
            header(out, "egress-policy"); text(out, policy.mode().name()); nullableText(out, policy.proxyProfileId());
            sortedTexts(out, policy.allowedDomains().stream().map(value -> value.toLowerCase(java.util.Locale.ROOT)).toList());
        });
    }

    static byte[] requestPayload(SandboxExecutionRequest request) {
        return encode("execution-request", out -> {
            header(out, "execution-request"); identity(out, request.identity());
            text(out, request.input().artifactId()); text(out, request.input().sha256());
            out.writeLong(request.input().byteCount()); out.writeInt(request.input().fileCount());
            bytes(out, policyPayload(request.policy())); text(out, request.policy().digest());
            text(out, request.command().executableProfileId()); text(out, request.command().workingDirectory());
            boundedSize(out, request.command().arguments().size());
            for (SandboxCommandArgument argument : request.command().arguments()) {
                text(out, argument.kind().name()); text(out, argument.value());
            }
            sortedTexts(out, request.command().environmentBindingIds()); limits(out, request.requestedLimits());
        });
    }

    static byte[] receiptPayload(SandboxExecutionReceipt receipt) {
        return encode("execution-receipt", out -> {
            header(out, "execution-receipt"); out.writeInt(receipt.schemaVersion());
            text(out, receipt.providerId()); text(out, receipt.providerVersion()); text(out, receipt.operationId());
            identity(out, receipt.identity()); text(out, receipt.requestDigest()); text(out, receipt.inputSha256());
            text(out, receipt.policyDigest()); text(out, receipt.platformAcceptanceEvidenceDigest());
            text(out, receipt.clientPlatform().name()); text(out, receipt.runnerPlatform().name());
            text(out, receipt.isolationKind()); text(out, receipt.runtimeVersion()); text(out, receipt.state().name());
            instant(out, receipt.issuedAt()); instant(out, receipt.expiresAt()); instant(out, receipt.dispatchedAt());
            nullableInstant(out, receipt.startedAt()); nullableInstant(out, receipt.finishedAt());
            limits(out, receipt.requestedLimits()); limits(out, receipt.enforcedLimits());
            text(out, receipt.egressPolicyDigest()); nullableText(out, receipt.egressEnforcementEvidenceSha256());
            out.writeBoolean(receipt.egressEnforced());
            text(out, receipt.cleanupState().name()); nullableInteger(out, receipt.exitCode());
            out.writeBoolean(receipt.timedOut()); out.writeBoolean(receipt.cancelled()); out.writeBoolean(receipt.oomKilled());
            nullableText(out, receipt.outputSha256()); boundedSize(out, receipt.artifactSha256ById().size());
            receipt.artifactSha256ById().entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> uncheckedWrite(out, () -> { text(out, entry.getKey()); text(out, entry.getValue()); }));
            text(out, receipt.signatureKeyId());
        });
    }

    private static void identity(DataOutputStream out, SandboxExecutionIdentity identity) throws IOException {
        text(out, identity.tenantId()); text(out, identity.ownerId()); text(out, identity.sessionId());
        text(out, identity.executionId().toString()); text(out, identity.idempotencyKey().toString());
    }

    private static void limits(DataOutputStream out, SandboxResourceLimits value) throws IOException {
        out.writeLong(value.cpuMillis()); out.writeLong(value.memoryBytes()); out.writeLong(value.scratchBytes());
        out.writeInt(value.processCount()); out.writeLong(value.timeoutMillis()); out.writeLong(value.outputBytes());
        if (value.scope() == SandboxResourceLimits.Scope.WASM_STORE) {
            text(out, "wasm-store-resources-v1"); out.writeLong(value.fuel());
        }
    }

    private static void instant(DataOutputStream out, Instant instant) throws IOException {
        out.writeLong(instant.getEpochSecond()); out.writeInt(instant.getNano());
    }

    private static void nullableInstant(DataOutputStream out, Instant instant) throws IOException {
        out.writeBoolean(instant != null); if (instant != null) instant(out, instant);
    }

    private static void nullableInteger(DataOutputStream out, Integer value) throws IOException {
        out.writeBoolean(value != null); if (value != null) out.writeInt(value);
    }

    private static void nullableText(DataOutputStream out, String value) throws IOException {
        out.writeBoolean(value != null); if (value != null) text(out, value);
    }

    private static void enumValues(DataOutputStream out, Collection<? extends Enum<?>> values) throws IOException {
        boundedSize(out, values.size());
        values.stream().map(Enum::name).sorted().forEach(value -> uncheckedWrite(out, () -> text(out, value)));
    }

    private static void sortedTexts(DataOutputStream out, Collection<String> values) throws IOException {
        boundedSize(out, values.size());
        values.stream().sorted(Comparator.naturalOrder()).forEach(value -> uncheckedWrite(out, () -> text(out, value)));
    }

    private static void text(DataOutputStream out, String value) throws IOException {
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_FIELD_BYTES) throw new IllegalArgumentException("canonical field exceeds byte limit");
        bytes(out, encoded);
    }

    private static void bytes(DataOutputStream out, byte[] value) throws IOException {
        if (value.length > MAX_CANONICAL_PAYLOAD_BYTES) throw new IllegalArgumentException("canonical byte field exceeds limit");
        out.writeInt(value.length); out.write(value);
    }

    private static void boundedSize(DataOutputStream out, int size) throws IOException {
        if (size < 0 || size > MAX_COLLECTION_ITEMS) throw new IllegalArgumentException("canonical collection exceeds item limit");
        out.writeInt(size);
    }

    private static byte[] encode(String kind, Writer writer) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) { writer.write(out); }
            if (bytes.size() > MAX_CANONICAL_PAYLOAD_BYTES)
                throw new IllegalArgumentException(kind + " canonical payload exceeds byte limit");
            return bytes.toByteArray();
        } catch (IOException impossible) { throw new IllegalStateException("cannot build canonical sandbox payload", impossible); }
    }

    private static void header(DataOutputStream out, String kind) throws IOException {
        out.writeInt(CANONICAL_SCHEMA_VERSION); text(out, kind);
    }

    private static void uncheckedWrite(DataOutputStream out, IoRunnable write) {
        try { write.run(); } catch (IOException failure) { throw new IllegalStateException("cannot build canonical sandbox payload", failure); }
    }

    @FunctionalInterface private interface Writer { void write(DataOutputStream out) throws IOException; }
    @FunctionalInterface private interface IoRunnable { void run() throws IOException; }
}
