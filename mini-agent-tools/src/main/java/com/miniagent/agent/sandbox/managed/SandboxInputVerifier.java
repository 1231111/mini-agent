package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;

import java.io.IOException;

/**
 * Mandatory operator-provisioned input CAS verification. Implementations read the
 * actual immutable bundle, validate its content digest, byte/file counts and
 * ownership against the complete request, and keep it available to the pinned
 * provider. Validating only the reference syntax is insufficient. A missing,
 * changed, unreadable or cross-owner bundle must throw. Implementations must
 * enforce an I/O deadline. There is deliberately no permissive default.
 */
@FunctionalInterface
public interface SandboxInputVerifier {
    void verify(SandboxExecutionRequest request) throws IOException;
}
