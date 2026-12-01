package com.miniagent.config.security;

import com.miniagent.agent.sandbox.managed.*;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.sandbox.wasm.*;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.config.service.DbSandboxOperationJournal;
import com.miniagent.migration.V59__SandboxOperationJournal;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.*;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/** Real Wasmtime, WASI Python, child processes, signatures, CAS and H2 persistence; no model or Docker. */
class WasmtimeExecutionClosureIntegrationTest {
    @TempDir Path temporary;
    private WasmtimeSandboxConfiguration configuration;
    private WasmtimeSandboxConfiguration.WasmtimeInstallation installation;
    private com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore artifacts;
    private WasmtimeSandboxProvider provider;
    private ManagedSandboxExecutionCoordinator coordinator;
    private ManagedSandboxRequestFactory factory;

    @BeforeEach void setUp() throws Exception {
        String library = System.getProperty("miniagent.wasmtime.test.library");
        String module = System.getProperty("miniagent.wasmtime.test.python");
        assumeTrue(library != null && module != null, "explicit pinned Wasmtime runtime required");
        temporary = temporary.toRealPath();
        configuration = new WasmtimeSandboxConfiguration();
        var properties = new WasmtimeSandboxProperties();
        properties.setLibrary(library); properties.setPythonModule(module);
        properties.setLibrarySha256(System.getProperty("miniagent.wasmtime.test.sha256"));
        properties.setPythonModuleSha256("e5dc5a398b07b54ea8fdb503bf68fb583d533f10ec3f930963e02b9505f7a763");
        var paths = new AgentDataPaths(temporary.toString());
        artifacts = configuration.wasmtimeArtifactStore(paths);
        installation = configuration.wasmtimeInstallation(properties, paths, new MockEnvironment());
        provider = configuration.wasmtimeProvider(installation, artifacts);
        var registry = configuration.wasmtimeRegistry(installation, provider);
        assertThat(registry.assurance()).isEqualTo(SandboxProviderRegistry.Assurance.LOCAL_RUNTIME_POLICY);
        assertThat(registry.descriptor().capabilities()).doesNotContain(SandboxCapability.DISPOSABLE_MICRO_VM,
                SandboxCapability.ENFORCED_CPU_LIMIT, SandboxCapability.ENFORCED_MEMORY_LIMIT);
        var source = new DriverManagerDataSource("jdbc:h2:mem:wasm_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V59__SandboxOperationJournal().migrate(context);
        }
        var journal = new DbSandboxOperationJournal(source, new DataSourceTransactionManager(source));
        coordinator = configuration.wasmtimeCoordinator(registry, journal, artifacts);
        factory = configuration.wasmtimeRequestFactory(artifacts);
        OwnerContext.setCurrentUser(71L); OwnerContext.setCurrentTenant("wasm-closure");
        WorkspaceContext.setSessionOverride("wasm-session");
    }

    @AfterEach void tearDown() {
        if (provider != null) provider.close();
        WorkspaceContext.clearAll(); OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant();
    }

    @Test void realFailureThenRevisedCodeRunsAndIndependentHostAcceptancePasses() throws Exception {
        UUID execution = UUID.randomUUID();
        String harness = "import json\nvalues = [3, -2, 5, 4]\nactual = candidate.product(values)\n"
                + "assert actual == -120, 'PRODUCT_ASSERTION_FAILED'\n"
                + "print(json.dumps({'product': actual, 'count': len(values)}, sort_keys=True))\n";
        String broken = "def product(values):\n    result = 0\n    for value in values:\n        result *= value\n    return result\n";
        var first = factory.create(execution, UUID.randomUUID(), harness, broken, 45, null);
        var failed = await(first);
        assertThat(failed.failure()).as("state=%s reason=%s", failed.state(), failed.reasonCode()).isPresent();
        assertThat(failed.failure().orElseThrow().outputPreview()).contains("AssertionError", "PRODUCT_ASSERTION_FAILED");
        assertThat(failed.failure().orElseThrow().receipt().cleanupState()).isEqualTo(SandboxCleanupState.CONFIRMED);

        String fixed = "def product(values):\n    result = 1\n    for value in values:\n        result *= value\n    return result\n";
        var second = factory.create(execution, UUID.randomUUID(), harness, fixed, 45, null);
        var succeeded = await(second);
        var completion = succeeded.completion().orElseThrow();
        var actual = new com.fasterxml.jackson.databind.ObjectMapper().readTree(completion.outputPreview());
        // Expected values come from the host acceptance contract, never from guest "passed" text.
        assertThat(actual).isEqualTo(new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"product\":-120,\"count\":4}"));
        assertThat(second.input().sha256()).isNotEqualTo(first.input().sha256());
        assertThat(factory.matchesCurrentSnapshot(second, harness, fixed, null)).isTrue();
        assertThat(factory.matchesCurrentSnapshot(second, harness, broken, null)).isFalse();
        assertThat(factory.matchesCurrentSnapshot(second, harness, null)).isTrue();
        assertThat(factory.matchesCurrentSnapshot(second, harness + "# changed", null)).isFalse();
        assertThat(coordinator.resume(second.identity()).completion()).isPresent();
        // Provider re-creation observes the same committed operation and cannot submit a replacement.
        try (var restarted = configuration.wasmtimeProvider(installation, artifacts)) {
            assertThat(restarted.observe(second.identity()).receipt()).isEqualTo(completion.receipt());
            assertThat(restarted.submit(second).operation().operationId()).isEqualTo(completion.receipt().operationId());
        }
    }

    @Test void timeoutKillsTheWorkerBeforeIssuingFailureCleanupEvidence() throws Exception {
        var request = factory.create(UUID.randomUUID(), UUID.randomUUID(), "while True:\n    pass\n", 1, null);
        var result = await(request);
        assertThat(result.failure()).as("state=%s reason=%s", result.state(), result.reasonCode()).isPresent();
        var failure = result.failure().orElseThrow();
        assertThat(failure.receipt().exitCode()).isNotZero();
        assertThat(failure.receipt().cleanupState()).isEqualTo(SandboxCleanupState.CONFIRMED);
        assertThat(failure.outputPreview()).contains("WASM_TIMEOUT");
    }

    private ManagedSandboxExecutionCoordinator.Result await(SandboxExecutionRequest request) throws Exception {
        var result = coordinator.execute(request, Duration.ofSeconds(5));
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (result.state() == SandboxExecutionState.RUNNING || result.state() == SandboxExecutionState.QUEUED) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(100);
            result = coordinator.resume(request.identity(), () -> false, Duration.ofSeconds(5));
        }
        return result;
    }
}
