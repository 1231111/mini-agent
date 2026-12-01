package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.SandboxExecutionReceipt;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

/**
 * Trusted, operator-provisioned output channel, separate from provider status.
 * Implementations must open an immutable snapshot belonging to the exact request
 * and receipt, read actual bytes from controlled storage, reject host paths and
 * cross-owner references, and bound their own I/O time. Returning provider-declared
 * digests without reading content does not implement this contract.
 *
 * <p>The coordinator hashes every stream itself. There is deliberately no default
 * implementation: an unavailable output channel cannot authorize completion.</p>
 */
@FunctionalInterface
public interface SandboxOutputVerifier {
    OutputSnapshot open(SandboxExecutionRequest request, SandboxExecutionReceipt receipt) throws IOException;

    interface OutputSnapshot extends AutoCloseable {
        InputStream openOutput() throws IOException;
        Set<String> artifactIds() throws IOException;
        InputStream openArtifact(String artifactId) throws IOException;
        @Override void close() throws IOException;
    }
}
