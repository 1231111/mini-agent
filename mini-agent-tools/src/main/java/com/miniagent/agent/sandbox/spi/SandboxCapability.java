package com.miniagent.agent.sandbox.spi;

/** Security and lifecycle guarantees a provider must enforce, not optional feature hints. */
public enum SandboxCapability {
    DISPOSABLE_MICRO_VM,
    IMMUTABLE_INPUT_SNAPSHOT,
    BOUNDED_SCRATCH_STORAGE,
    NETWORK_ISOLATION,
    CONTROLLED_PROXY_EGRESS,
    ENFORCED_CPU_LIMIT,
    ENFORCED_MEMORY_LIMIT,
    ENFORCED_PROCESS_LIMIT,
    ENFORCED_STORAGE_LIMIT,
    ENFORCED_TIMEOUT,
    ENFORCED_OUTPUT_LIMIT,
    DURABLE_OPERATION_STATUS,
    CANCELLATION_AND_CLEANUP,
    SIGNED_RECEIPTS,
    ARTIFACT_DIGESTS
}
