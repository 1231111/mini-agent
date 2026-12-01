package com.miniagent.agent.sandbox.wasm;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Host supervisor. One task owns one child JVM; no shell or guest host-process creation is exposed. */
public final class WasmtimeWorkerProcess {
    private static final java.util.Set<Process> CHILDREN = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Process child : CHILDREN) child.destroyForcibly();
            for (Process child : CHILDREN) {
                try { child.waitFor(2000, TimeUnit.MILLISECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        }, "wasmtime-child-cleanup"));
    }
    public record Result(WasmtimeWorker.Response response, boolean exited, boolean timedOut, boolean cancelled) { }
    private final Path directory;

    public WasmtimeWorkerProcess(Path privateEmptyDirectory) { directory = privateEmptyDirectory; }

    public Result execute(WasmtimeWorker.Request request, long timeoutMillis, BooleanSupplier cancelled) throws Exception {
        var runtimeJava = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        classPath = java.util.Arrays.stream(classPath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator), -1))
                .filter(entry -> !entry.isBlank())
                .map(entry -> Path.of(entry).toAbsolutePath().normalize().toString())
                .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
        if (classPath.isEmpty()) throw new IllegalStateException("WASM_WORKER_CLASSPATH_EMPTY");
        List<String> args = new ArrayList<>(List.of(runtimeJava.toString(), "-Xmx256m", "-XX:MaxDirectMemorySize=32m",
                "-Dfile.encoding=UTF-8", "-Djava.awt.headless=true", "-Djava.io.tmpdir=" + directory,
                "-Djna.tmpdir=" + directory, "-cp", classPath));
        if (classPath.indexOf(java.io.File.pathSeparatorChar) < 0 && classPath.endsWith(".jar")
                && !classPath.contains("surefirebooter")) {
            args.add(1, "-Dloader.main=" + WasmtimeWorker.class.getName());
            args.add("org.springframework.boot.loader.launch.PropertiesLauncher");
        } else args.add(WasmtimeWorker.class.getName());
        // Windows caps the command line at 32K. Keep the trusted runtime classpath in a
        // private Java argument file; no guest source or credentials are written here.
        Path argumentFile = Files.createTempFile(directory, "wasmtime-worker-", ".args");
        try {
            String argumentText = args.subList(1, args.size()).stream().map(WasmtimeWorkerProcess::quoteJavaArgument)
                    .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
            Files.writeString(argumentFile, argumentText, java.nio.charset.StandardCharsets.UTF_8);
            return executeProcess(runtimeJava, argumentFile, request, timeoutMillis, cancelled);
        } finally { Files.deleteIfExists(argumentFile); }
    }

    private Result executeProcess(Path runtimeJava, Path argumentFile, WasmtimeWorker.Request request,
                                  long timeoutMillis, BooleanSupplier cancelled) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(runtimeJava.toString(), "@" + argumentFile)
                .directory(directory.toFile()).redirectErrorStream(false);
        builder.environment().clear();
        Process process = builder.start();
        CHILDREN.add(process);
        FutureTask<byte[]> output = new FutureTask<>(() -> boundedRead(process.getInputStream(), 1_500_000));
        FutureTask<byte[]> error = new FutureTask<>(() -> boundedRead(process.getErrorStream(), 4096));
        FutureTask<Void> input = new FutureTask<>(() -> {
            try (var stream = process.getOutputStream()) { new ObjectMapper().writeValue(stream, request); }
            return null;
        });
        Thread.ofVirtual().start(output); Thread.ofVirtual().start(error); Thread.ofVirtual().start(input);
        long started = System.nanoTime();
        boolean timeout = false, cancellation = false;
        try {
            while (process.isAlive()) {
                cancellation = cancelled.getAsBoolean() || Thread.currentThread().isInterrupted();
                timeout = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= timeoutMillis;
                if (cancellation || timeout || error.isDone() && error.get().length > 0) break;
                if (output.isDone()) output.get();
                if (input.isDone()) input.get();
                process.waitFor(25, TimeUnit.MILLISECONDS);
            }
            if (process.isAlive()) process.destroyForcibly();
            boolean exited = process.waitFor(2000, TimeUnit.MILLISECONDS);
            if (!exited) return new Result(null, false, timeout, cancellation);
            if (timeout || cancellation) return new Result(null, true, timeout, cancellation);
            if (process.exitValue() != 0) throw new IOException("WASM_WORKER_EXIT_FAILED");
            input.get(1000, TimeUnit.MILLISECONDS);
            byte[] bytes = output.get(1000, TimeUnit.MILLISECONDS);
            if (error.get(1000, TimeUnit.MILLISECONDS).length > 0) throw new IOException("WASM_WORKER_PROTOCOL_FAILED");
            var response = new ObjectMapper().enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(bytes, WasmtimeWorker.Response.class);
            return new Result(response, true, false, false);
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(2000, TimeUnit.MILLISECONDS); }
            if (!process.isAlive()) CHILDREN.remove(process);
            process.getInputStream().close(); process.getErrorStream().close(); process.getOutputStream().close();
        }
    }

    private static String quoteJavaArgument(String value) {
        if (value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0)
            throw new IllegalStateException("WASM_WORKER_ARGUMENT_INVALID");
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static byte[] boundedRead(java.io.InputStream input, int limit) throws IOException {
        byte[] bytes = input.readNBytes(limit + 1);
        if (bytes.length > limit) throw new IOException("WASM_WORKER_OUTPUT_EXCEEDED");
        return bytes;
    }
}
