package com.miniagent.agent.sandbox.spi;

/** Operator-bounded ceilings with explicit process or WASM-store resource semantics. */
public record SandboxResourceLimits(long cpuMillis, long memoryBytes, long scratchBytes,
                                    int processCount, long timeoutMillis, long outputBytes,
                                    Scope scope, long fuel) {
    public enum Scope { PROCESS, WASM_STORE }

    /** Existing process profiles retain their original six-field wire/signature semantics. */
    public SandboxResourceLimits(long cpuMillis, long memoryBytes, long scratchBytes,
                                 int processCount, long timeoutMillis, long outputBytes) {
        this(cpuMillis, memoryBytes, scratchBytes, processCount, timeoutMillis, outputBytes, Scope.PROCESS, 0);
    }

    public static SandboxResourceLimits wasm(long fuel, long linearMemoryBytes, long timeoutMillis, long outputBytes) {
        return new SandboxResourceLimits(0, linearMemoryBytes, 0, 0, timeoutMillis, outputBytes, Scope.WASM_STORE, fuel);
    }

    public SandboxResourceLimits {
        // Missing scope in pre-WASM persisted requests denotes the original process profile.
        scope = scope == null ? Scope.PROCESS : scope;
        if (memoryBytes <= 0 || timeoutMillis <= 0 || outputBytes <= 0)
            throw new IllegalArgumentException("sandbox memory, timeout and output limits must be positive");
        if (scope == Scope.PROCESS && (cpuMillis <= 0 || scratchBytes <= 0 || processCount <= 0 || fuel != 0))
            throw new IllegalArgumentException("process resource limits require positive CPU, scratch and process ceilings");
        if (scope == Scope.WASM_STORE && (cpuMillis != 0 || scratchBytes != 0 || processCount != 0 || fuel <= 0))
            throw new IllegalArgumentException("WASM limits describe fuel and linear memory, not host CPU/RSS or writable storage");
    }

    /** True when this limit set is no more permissive than the supplied ceiling. */
    public boolean isWithin(SandboxResourceLimits ceiling) {
        return ceiling != null && scope == ceiling.scope && fuel <= ceiling.fuel
                && cpuMillis <= ceiling.cpuMillis && memoryBytes <= ceiling.memoryBytes
                && scratchBytes <= ceiling.scratchBytes && processCount <= ceiling.processCount
                && timeoutMillis <= ceiling.timeoutMillis && outputBytes <= ceiling.outputBytes;
    }
}
