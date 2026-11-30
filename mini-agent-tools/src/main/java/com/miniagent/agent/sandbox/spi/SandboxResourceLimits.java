package com.miniagent.agent.sandbox.spi;

/** Positive, operator-bounded resource ceilings. Values are explicit and never inferred from code defaults. */
public record SandboxResourceLimits(long cpuMillis, long memoryBytes, long scratchBytes,
                                    int processCount, long timeoutMillis, long outputBytes) {
    public SandboxResourceLimits {
        if (cpuMillis <= 0 || memoryBytes <= 0 || scratchBytes <= 0 || processCount <= 0
                || timeoutMillis <= 0 || outputBytes <= 0) {
            throw new IllegalArgumentException("sandbox resource limits must all be positive");
        }
    }

    /** True when this limit set is no more permissive than the supplied ceiling. */
    public boolean isWithin(SandboxResourceLimits ceiling) {
        return ceiling != null && cpuMillis <= ceiling.cpuMillis && memoryBytes <= ceiling.memoryBytes
                && scratchBytes <= ceiling.scratchBytes && processCount <= ceiling.processCount
                && timeoutMillis <= ceiling.timeoutMillis && outputBytes <= ceiling.outputBytes;
    }
}
