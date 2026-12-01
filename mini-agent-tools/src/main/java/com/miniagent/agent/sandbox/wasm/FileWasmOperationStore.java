package com.miniagent.agent.sandbox.wasm;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.common.io.AtomicFiles;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Optional;

/** Same-host durable operation store. Existing reservations are never dispatched again. */
public final class FileWasmOperationStore implements WasmOperationStore {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Path root;
    private final BasicFileAttributes rootIdentity;

    public FileWasmOperationStore(Path privateRoot) throws IOException {
        root = privateRoot.toRealPath();
        if (!root.equals(privateRoot) || Files.isSymbolicLink(root)) throw new IOException("WASM_STORE_PATH_INVALID");
        rootIdentity = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }


    @Override public synchronized boolean reserve(SandboxExecutionRequest request, SandboxOperationHandle handle) {
        return locked(request.identity(), () -> {
            Path target = path(request.identity());
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Record existing = read(target);
                if (!existing.request().equals(request)) throw new IOException("WASM_OPERATION_REQUEST_CONFLICT");
                return false;
            }
            var running = new SandboxOperationStatus(SandboxExecutionState.RUNNING, request.identity(), handle, Instant.now(), null);
            byte[] bytes = JSON.writeValueAsBytes(new Record(request, running));
            AtomicFiles.writeNewExistingParent(target, output -> output.write(bytes));
            return true;
        });
    }

    @Override public synchronized Optional<SandboxOperationStatus> find(SandboxExecutionIdentity identity) {
        return record(identity).map(Record::status);
    }

    @Override public synchronized Optional<Record> record(SandboxExecutionIdentity identity) {
        return locked(identity, () -> {
            Path target = path(identity);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
            Record record = read(target);
            if (!record.request().identity().equals(identity)) throw new IOException("WASM_OPERATION_IDENTITY_CONFLICT");
            // A reservation left by another process/restart is observable but never replaced or rerun.
            return Optional.of(record);
        });
    }


    @Override public synchronized void complete(SandboxExecutionRequest request, SandboxOperationStatus terminal) {
        locked(request.identity(), () -> {
            if (!terminal.state().terminal() || terminal.receipt() == null
                    || !terminal.identity().equals(request.identity())
                    || !terminal.receipt().requestDigest().equals(request.requestDigest()))
                throw new IOException("WASM_TERMINAL_BINDING_INVALID");
            Path target = path(request.identity());
            Record existing = read(target);
            if (!existing.request().equals(request)) throw new IOException("WASM_TERMINAL_REQUEST_CONFLICT");
            if (existing.status().state().terminal()) {
                if (!existing.status().equals(terminal)) throw new IOException("WASM_TERMINAL_ALREADY_COMMITTED");
                return null;
            }
            byte[] bytes = JSON.writeValueAsBytes(new Record(request, terminal));
            AtomicFiles.writeExistingParent(target, output -> output.write(bytes));
            if (!read(target).status().equals(terminal)) throw new IOException("WASM_TERMINAL_COMMIT_UNCONFIRMED");
            return null;
        });
    }

    private Record read(Path target) throws IOException {
        BasicFileAttributes before = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isSymbolicLink() || before.size() > 1_048_576 || !target.toRealPath().equals(target))
            throw new IOException("WASM_OPERATION_STORAGE_INVALID");
        byte[] bytes;
        try (var input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) { bytes = input.readNBytes(1_048_577); }
        BasicFileAttributes after = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (bytes.length > 1_048_576 || !java.util.Objects.equals(before.fileKey(), after.fileKey())
                || before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !before.creationTime().equals(after.creationTime())) throw new IOException("WASM_OPERATION_STORAGE_CHANGED");
        return JSON.readValue(bytes, Record.class);
    }

    private Path path(SandboxExecutionIdentity identity) {
        String digest = SandboxCanonicalizer.sha256(JSON.valueToTree(identity).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return root.resolve(digest + ".json");
    }

    private <T> T locked(SandboxExecutionIdentity identity, IoSupplier<T> action) {
        try {
            verifyRoot();
            Path lock = root.resolve(path(identity).getFileName() + ".state.lock");
            try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 var ignored = channel.lock()) { return action.get(); }
        } catch (IOException failure) { throw new IllegalStateException("WASM_OPERATION_STORAGE_UNAVAILABLE", failure); }
    }

    private void verifyRoot() throws IOException {
        BasicFileAttributes current = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!current.isDirectory() || current.isSymbolicLink() || !root.toRealPath().equals(root)
                || !java.util.Objects.equals(current.fileKey(), rootIdentity.fileKey())
                || !current.creationTime().equals(rootIdentity.creationTime())) throw new IOException("WASM_STORE_ROOT_CHANGED");
    }

    @FunctionalInterface private interface IoSupplier<T> { T get() throws IOException; }
}
