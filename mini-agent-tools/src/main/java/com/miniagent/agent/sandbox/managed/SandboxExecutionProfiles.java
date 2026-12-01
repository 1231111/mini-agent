package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.SandboxCapability;
import com.miniagent.agent.sandbox.spi.SandboxProviderDescriptor;
import com.miniagent.agent.sandbox.spi.SandboxResourceLimits;

import java.util.Set;

/** Fixed server-owned execution profiles; task text cannot select weaker guarantees. */
public final class SandboxExecutionProfiles {
    public static final String WASI_PYTHON = "wasi-python-inline-v1";
    public static final Set<SandboxCapability> WASM_CAPABILITIES = Set.of(
            SandboxCapability.WASM_INSTANCE_ISOLATION, SandboxCapability.IMMUTABLE_INPUT_SNAPSHOT,
            SandboxCapability.NETWORK_ISOLATION, SandboxCapability.ENFORCED_FUEL_LIMIT,
            SandboxCapability.ENFORCED_WASM_MEMORY_LIMIT, SandboxCapability.NO_GUEST_FILESYSTEM_WRITES,
            SandboxCapability.ENFORCED_TIMEOUT, SandboxCapability.ENFORCED_OUTPUT_LIMIT,
            SandboxCapability.DURABLE_OPERATION_STATUS, SandboxCapability.CANCELLATION_AND_CLEANUP,
            SandboxCapability.SIGNED_RECEIPTS);
    public static final Set<SandboxCapability> VM_CAPABILITIES = Set.of(
            SandboxCapability.DISPOSABLE_MICRO_VM, SandboxCapability.IMMUTABLE_INPUT_SNAPSHOT,
            SandboxCapability.BOUNDED_SCRATCH_STORAGE, SandboxCapability.NETWORK_ISOLATION,
            SandboxCapability.ENFORCED_CPU_LIMIT, SandboxCapability.ENFORCED_MEMORY_LIMIT,
            SandboxCapability.ENFORCED_PROCESS_LIMIT, SandboxCapability.ENFORCED_STORAGE_LIMIT,
            SandboxCapability.ENFORCED_TIMEOUT, SandboxCapability.ENFORCED_OUTPUT_LIMIT,
            SandboxCapability.DURABLE_OPERATION_STATUS, SandboxCapability.CANCELLATION_AND_CLEANUP,
            SandboxCapability.SIGNED_RECEIPTS);

    private SandboxExecutionProfiles() { }

    public static Set<SandboxCapability> mandatory(SandboxResourceLimits limits) {
        return limits.scope() == SandboxResourceLimits.Scope.WASM_STORE ? WASM_CAPABILITIES : VM_CAPABILITIES;
    }

    public static boolean supports(SandboxProviderDescriptor descriptor) {
        return descriptor != null && descriptor.capabilities().containsAll(mandatory(descriptor.maximumLimits()));
    }
}
