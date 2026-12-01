package com.miniagent.agent.sandbox.wasm;

import com.miniagent.agent.sandbox.spi.*;
import java.util.Optional;

/** Provider-owned durable facts, independent from the coordinator's dispatch journal. */
public interface WasmOperationStore {
    record Record(SandboxExecutionRequest request, SandboxOperationStatus status) { }
    boolean reserve(SandboxExecutionRequest request, SandboxOperationHandle handle);
    Optional<Record> record(SandboxExecutionIdentity identity);
    Optional<SandboxOperationStatus> find(SandboxExecutionIdentity identity);
    void complete(SandboxExecutionRequest request, SandboxOperationStatus terminal);
}
