package com.miniagent.agent.sandbox.wasm;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.spi.SandboxCanonicalizer;
import com.miniagent.agent.sandbox.wasm.nativeapi.WasmtimeNativeRunner;

import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Base64;
import java.util.List;

/** Dedicated child JVM with no signer. WASI limits guest imports, not the worker's host OS authority. */
public final class WasmtimeWorker {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public record Request(String library, String librarySha256, String module, String moduleSha256,
                          String source, String candidate, long fuel, long memoryBytes, int outputBytes) {
        public Request(String library, String librarySha256, String module, String moduleSha256,
                       String source, long fuel, long memoryBytes, int outputBytes) {
            this(library, librarySha256, module, moduleSha256, source, null, fuel, memoryBytes, outputBytes);
        }
    }
    public record Response(int exitCode, String reasonCode, String stdoutBase64, String stderrBase64,
                           boolean trapped, boolean outputLimitExceeded, long fuelRemaining) { }

    public static void main(String[] args) {
        try {
            byte[] wire = System.in.readNBytes(524_289);
            if (wire.length > 524_288 || args.length != 0) throw new IllegalArgumentException("WASM_WORKER_REQUEST_INVALID");
            Request request = JSON.readValue(wire, Request.class);
            if (request.source() == null || request.source().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65_536
                    || request.candidate() != null && (request.candidate().isBlank()
                    || request.candidate().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65_536
                    || request.source().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                    + request.candidate().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65_536)
                    || request.fuel() < 1 || request.fuel() > 2_000_000_000L
                    || request.memoryBytes() < 65_536 || request.memoryBytes() > 256L * 1024 * 1024
                    || request.outputBytes() < 1 || request.outputBytes() > 1_048_576)
                throw new IllegalArgumentException("WASM_WORKER_LIMIT_INVALID");
            byte[] module = readPinned(Path.of(request.module()), request.moduleSha256(), 64 * 1024 * 1024);
            readPinned(Path.of(request.library()), request.librarySha256(), 128 * 1024 * 1024);
            String bootstrap = request.candidate() == null
                    ? "import sys; exec(compile(sys.stdin.buffer.read(), '<agent>', 'exec'))"
                    : "import json,sys,types; p=json.load(sys.stdin); "
                    + "n={'__name__':'candidate'}; exec(compile(p['candidate'],'<candidate>','exec'),n,n); "
                    + "candidate=types.SimpleNamespace(**{k:v for k,v in n.items() if not k.startswith('__')}); "
                    + "g={'__name__':'__main__','candidate':candidate}; exec(compile(p['harness'],'<harness>','exec'),g,g)";
            byte[] guestInput = request.candidate() == null ? request.source().getBytes(java.nio.charset.StandardCharsets.UTF_8)
                    : JSON.writeValueAsBytes(java.util.Map.of("harness", request.source(), "candidate", request.candidate()));
            var result = WasmtimeNativeRunner.execute(Path.of(request.library()), request.librarySha256(), module,
                    List.of("python", "-I", "-B", "-c", bootstrap), guestInput,
                    request.fuel(), request.memoryBytes(), request.outputBytes());
            Response response = new Response(result.exitCode(), result.failure() == null ? "NONE" : result.failure(),
                    Base64.getEncoder().encodeToString(result.stdout()), Base64.getEncoder().encodeToString(result.stderr()),
                    !result.succeeded(), result.outputLimitExceeded(), result.fuelRemaining());
            System.out.write(JSON.writeValueAsBytes(response));
            System.out.flush();
        } catch (Throwable failure) {
            // A worker failure is not a guest terminal result and cannot grant retry authority.
            String reason = failure.getMessage();
            String code = reason != null && reason.matches("WASM_[A-Z0-9_]{1,100}") ? reason : "WASM_WORKER_FAILED";
            System.err.print(code + ":" + failure.getClass().getSimpleName());
            System.exit(70);
        }
    }

    public static byte[] readPinned(Path path, String digest, int maximumBytes) throws java.io.IOException {
        if (path == null || !path.isAbsolute() || digest == null || !digest.matches("[a-f0-9]{64}"))
            throw new java.io.IOException("WASM_RUNTIME_PIN_REQUIRED");
        Path current = path.getRoot();
        for (Path part : path.getRoot().relativize(path)) {
            current = current.resolve(part);
            BasicFileAttributes item = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (item.isSymbolicLink() || item.isOther() || !current.toRealPath().equals(current))
                throw new java.io.IOException("WASM_RUNTIME_PATH_UNSAFE");
            if (!current.equals(path) && !item.isDirectory()) throw new java.io.IOException("WASM_RUNTIME_PARENT_INVALID");
        }
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.size() > maximumBytes) throw new java.io.IOException("WASM_RUNTIME_SIZE_INVALID");
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { bytes = input.readNBytes(maximumBytes + 1); }
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (bytes.length > maximumBytes || bytes.length != before.size()
                || !java.util.Objects.equals(before.fileKey(), after.fileKey()) || before.size() != after.size()
                || !before.creationTime().equals(after.creationTime()) || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !SandboxCanonicalizer.sha256(bytes).equals(digest))
            throw new java.io.IOException("WASM_RUNTIME_PIN_CHANGED");
        return bytes;
    }
}
