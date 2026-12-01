package com.miniagent.agent.sandbox.wasm.nativeapi;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Actual native contract tests; require an explicit pinned runtime and never invoke shell or Docker. */
class WasmtimeNativeRunnerTest {
    private static Path runtime;
    private static String runtimeDigest;
    private static final String HELLO = """
            (module
              (import "wasi_snapshot_preview1" "fd_write" (func $write (param i32 i32 i32 i32) (result i32)))
              (memory (export "memory") 1)
              (data (i32.const 8) "hello")
              (func (export "_start")
                (i32.store (i32.const 0) (i32.const 8))
                (i32.store (i32.const 4) (i32.const 5))
                (drop (call $write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 16)))))
            """;

    @BeforeAll
    static void explicitPinnedRuntime() {
        String library = System.getProperty("miniagent.wasmtime.test.library");
        runtimeDigest = System.getProperty("miniagent.wasmtime.test.sha256");
        assumeTrue(library != null && !library.isBlank() && runtimeDigest != null,
                "native Wasmtime acceptance requires an explicitly configured runtime and SHA-256");
        runtime = Path.of(library);
    }

    @Test
    void runsRawWatAndCapturesOutputWithoutInheritingStdio() throws Exception {
        var result = run(HELLO, 100_000, 65_536, 1024);
        assertThat(result.succeeded()).isTrue();
        assertThat(result.stdoutUtf8()).isEqualTo("hello");
        assertThat(result.stderr()).isEmpty();
        assertThat(result.fuelRemaining()).isBetween(0L, 99_999L);
    }

    @Test
    void stopsAnInfiniteGuestLoopAtTheFuelBoundary() throws Exception {
        var result = run("(module (memory (export \"memory\") 1)"
                + " (func (export \"_start\") (loop $repeat (br $repeat))))", 10_000, 65_536, 1024);
        assertThat(result.succeeded()).isFalse();
        assertThat(result.failure()).contains("fuel");
        assertThat(result.fuelRemaining()).isZero();
    }

    @Test
    void enforcesTheCombinedOutputCeilingWithoutAHostOutputFile() throws Exception {
        var result = run(HELLO, 100_000, 65_536, 3);
        assertThat(result.succeeded()).isFalse();
        assertThat(result.outputLimitExceeded()).isTrue();
        assertThat(result.stdoutUtf8()).isEqualTo("hel");
        assertThat(result.failure()).isEqualTo("WASM_OUTPUT_LIMIT_EXCEEDED");
    }

    @Test
    void refusesLinearMemoryAboveTheConfiguredStoreLimit() throws Exception {
        var result = run("(module (memory (export \"memory\") 2) (func (export \"_start\")))", 100_000, 65_536, 1024);
        assertThat(result.succeeded()).isFalse();
        assertThat(result.failure()).contains("memory");
    }

    @Test
    void preservesWasiNonzeroExitStatusAsFailure() throws Exception {
        var result = run("""
                (module (import "wasi_snapshot_preview1" "proc_exit" (func $exit (param i32)))
                  (memory (export "memory") 1)
                  (func (export "_start") (call $exit (i32.const 7))))
                """, 100_000, 65_536, 1024);
        assertThat(result.exitCode()).isEqualTo(7);
        assertThat(result.succeeded()).isFalse();
    }

    @Test
    void aModuleWithoutAnExplicitCommandCannotBecomeSyntheticSuccess() {
        assertThatThrownBy(() -> run("(module (func (export \"solve\")))", 100_000, 65_536, 1024))
                .isInstanceOf(IOException.class).hasMessageContaining("WASM_COMMAND_ENTRYPOINT_MISSING");
    }

    @Test
    void compiledNativeCachesAreNotDeserialized() {
        assertThatThrownBy(() -> WasmtimeNativeRunner.execute(runtime, runtimeDigest,
                new byte[]{0x7f, 'E', 'L', 'F', 0, 0, 0, 0}, List.of(), new byte[0], 100_000, 65_536, 1024))
                .isInstanceOf(IOException.class).hasMessageContaining("WASM_MODULE_ENCODING_INVALID");
    }

    @Test
    void anIncorrectRuntimeDigestIsRejectedBeforeLoadingNativeCode() {
        assertThatThrownBy(() -> WasmtimeNativeRunner.execute(runtime, "0".repeat(64),
                HELLO.getBytes(StandardCharsets.UTF_8), List.of(), new byte[0], 100_000, 65_536, 1024))
                .isInstanceOf(IOException.class).hasMessageContaining("WASM_RUNTIME_DIGEST_MISMATCH");
    }

    @Test
    void wasiPythonCanUseFrozenStdinWithNoFilesystemOrEnvironmentGrant() throws Exception {
        String pythonPath = System.getProperty("miniagent.wasmtime.test.python");
        assumeTrue(pythonPath != null, "Python WASI module is an explicit additional native test input");
        String code = """
                import json,os,sys
                assert not os.environ, 'host environment leaked'
                try:
                    open('/etc/passwd').read()
                    raise RuntimeError('host filesystem leaked')
                except OSError:
                    pass
                value=json.loads(sys.stdin.read())
                print(json.dumps({'answer':value['a']+2}))
                """;
        var result = WasmtimeNativeRunner.execute(runtime, runtimeDigest, Files.readAllBytes(Path.of(pythonPath)),
                List.of("python", "-I", "-B", "-c", code), "{\"a\":5}".getBytes(StandardCharsets.UTF_8),
                2_000_000_000L, 256L * 1024 * 1024, 4096);
        assertThat(result.succeeded()).as(result.failure() + result.stderrUtf8()).isTrue();
        assertThat(result.stdoutUtf8()).contains("\"answer\": 7");
    }

    private static WasmtimeNativeRunner.Result run(String wat, long fuel, long memory, int output) throws IOException {
        return WasmtimeNativeRunner.execute(runtime, runtimeDigest, wat.getBytes(StandardCharsets.UTF_8),
                List.of("miniagent"), new byte[0], fuel, memory, output);
    }
}
