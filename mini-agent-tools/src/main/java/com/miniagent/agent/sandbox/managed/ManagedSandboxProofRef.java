package com.miniagent.agent.sandbox.managed;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Persistable selector for an original durable operation, never execution authority.
 * Every use must resolve and revalidate the operation, outputs and current source.
 */
public record ManagedSandboxProofRef(int schemaVersion, Outcome outcome, SandboxExecutionIdentity identity,
                                     String requestDigest, String inputSha256, String outputSha256,
                                     String providerId, String descriptorSha256,
                                     String acceptanceEvidenceSha256, long journalVersion,
                                     Map<String, String> artifactSha256ById) {
    private static final int MAX_BYTES = 128 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public ManagedSandboxProofRef {
        if (schemaVersion != 1 || outcome == null || identity == null || !hash(requestDigest) || !hash(inputSha256)
                || (outputSha256 != null && !hash(outputSha256))
                || (outcome == Outcome.SUCCESS && outputSha256 == null)
                || providerId == null || !providerId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !hash(descriptorSha256) || !hash(acceptanceEvidenceSha256) || journalVersion < 0)
            throw new IllegalArgumentException("managed sandbox proof reference is invalid");
        artifactSha256ById = Map.copyOf(artifactSha256ById == null ? Map.of() : artifactSha256ById);
        if (artifactSha256ById.size() > 1024 || artifactSha256ById.entrySet().stream().anyMatch(entry ->
                !entry.getKey().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}") || !hash(entry.getValue())))
            throw new IllegalArgumentException("managed sandbox artifact reference is invalid");
    }

    public static ManagedSandboxProofRef from(ManagedSandboxExecutionCoordinator.CompletedExecution completion) {
        if (completion == null) throw new IllegalArgumentException("managed sandbox completion is required");
        return new ManagedSandboxProofRef(1, Outcome.SUCCESS, completion.request().identity(), completion.request().requestDigest(), completion.request().input().sha256(),
                completion.outputSha256(), completion.provider().providerId(), completion.provider().descriptorSha256(),
                completion.provider().acceptanceEvidenceSha256(), completion.journalVersion(), completion.artifactSha256ById());
    }

    /** Compatibility alias for callers that name the capability explicitly. */
    public static ManagedSandboxProofRef fromCompletion(ManagedSandboxExecutionCoordinator.CompletedExecution completion) {
        return from(completion);
    }

    public static ManagedSandboxProofRef from(ManagedSandboxExecutionCoordinator.VerifiedFailure failure) {
        if (failure == null) throw new IllegalArgumentException("managed sandbox failure proof is required");
        return new ManagedSandboxProofRef(1, Outcome.VERIFIED_FAILURE, failure.request().identity(),
                failure.request().requestDigest(), failure.request().input().sha256(), failure.outputSha256(),
                failure.provider().providerId(), failure.provider().descriptorSha256(),
                failure.provider().acceptanceEvidenceSha256(), failure.journalVersion(), failure.artifactSha256ById());
    }

    public String toJson() {
        try {
            String serialized = JSON.writeValueAsString(this);
            if (serialized.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
                throw new IllegalArgumentException("managed sandbox proof reference exceeds its byte limit");
            return serialized;
        } catch (java.io.IOException invalid) {
            throw new IllegalArgumentException("managed sandbox proof reference cannot be serialized", invalid);
        }
    }

    public static ManagedSandboxProofRef fromJsonStrict(String serialized) {
        if (serialized == null || serialized.isBlank()
                || serialized.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
            throw new IllegalArgumentException("managed sandbox proof reference is missing or exceeds its byte limit");
        try { return JSON.readValue(serialized, ManagedSandboxProofRef.class); }
        catch (java.io.IOException invalid) {
            throw new IllegalArgumentException("managed sandbox proof reference is malformed", invalid);
        }
    }

    /** Strict parsing alias retained for internal callers. */
    public static ManagedSandboxProofRef fromJson(String serialized) { return fromJsonStrict(serialized); }

    private static boolean hash(String value) { return value != null && value.matches("[a-f0-9]{64}"); }

    public enum Outcome { SUCCESS, VERIFIED_FAILURE }
}
