package com.miniagent.agent.sandbox.wasm.nativeapi;

import com.sun.jna.Callback;
import com.sun.jna.IntegerType;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HexFormat;
import java.lang.ref.Reference;

/**
 * One-shot, no-preopen Wasmtime C API runner. Bindings and structure layouts are pinned to the
 * official Wasmtime C API v51.0.0 headers. This class compiles raw Wasm or WAT; it deliberately
 * has no API for deserializing Wasmtime's native .cwasm cache format.
 *
 * <p>The runtime path is an operator-selected install file and its full SHA-256 is mandatory.
 * The caller should invoke this class from a disposable, externally supervised worker process;
 * Java-side wall-clock termination must kill and wait for that process. Fuel is a Wasm instruction
 * budget, linear-memory size is not total process RSS, and this class does not claim OS isolation.</p>
 */
public final class WasmtimeNativeRunner {
    public static final String C_API_VERSION = "51.0.0";
    public static final int MAX_MODULE_BYTES = 64 * 1024 * 1024;
    public static final int MAX_STDIN_BYTES = 16 * 1024 * 1024;
    public static final int MAX_ARGUMENTS = 256;
    public static final int MAX_ARGUMENT_BYTES = 8192;
    public static final int MAX_OUTPUT_BYTES = 4 * 1024 * 1024;
    private static final byte[] WASM_MAGIC = {0, 0x61, 0x73, 0x6d};
    private static final long MAX_LINEAR_MEMORY_BYTES = 1024L * 1024 * 1024;
    private static final int MAX_TABLE_ELEMENTS = 10_000;
    private static final int MAX_INSTANCES = 1;
    private static final int MAX_TABLES = 8;
    private static final int MAX_MEMORIES = 4;
    private static final int ENOSPC = 28;
    // Wasmtime installs process-wide trap handlers. Retain its JNA library through
    // process exit so GC cannot unload a DLL still referenced by those handlers.
    private static final java.util.concurrent.ConcurrentMap<String, NativeApi> PINNED_LIBRARIES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private WasmtimeNativeRunner() { }

    /**
     * Runs a command-style WASI module. No host environment, network, inherited stdio, or host
     * filesystem directories are granted. The default WASI module boundary is intentionally empty.
     */
    public static Result execute(Path runtimeLibrary, String expectedRuntimeSha256,
                                 byte[] wasmOrWat, List<String> arguments, byte[] stdin,
                                 long fuel, long maxLinearMemoryBytes, int maxOutputBytes) throws IOException {
        validateRequest(runtimeLibrary, expectedRuntimeSha256, wasmOrWat, arguments, stdin,
                fuel, maxLinearMemoryBytes, maxOutputBytes);
        List<String> frozenArguments = List.copyOf(arguments);
        byte[] frozenStdin = stdin.clone();
        NativeApi api = loadPinned(runtimeLibrary, expectedRuntimeSha256);
        byte[] moduleBytes = normalizeModule(api, wasmOrWat);
        return executeModule(api, moduleBytes, frozenArguments, frozenStdin, fuel, maxLinearMemoryBytes, maxOutputBytes);
    }

    private static void validateRequest(Path runtimeLibrary, String expectedHash, byte[] module,
                                        List<String> arguments, byte[] stdin, long fuel,
                                        long memoryBytes, int outputBytes) throws IOException {
        if (runtimeLibrary == null || !runtimeLibrary.isAbsolute() || !runtimeLibrary.normalize().equals(runtimeLibrary))
            throw new IllegalArgumentException("WASM_RUNTIME_PATH_INVALID");
        if (expectedHash == null || !expectedHash.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("WASM_RUNTIME_DIGEST_REQUIRED");
        if (module == null || module.length == 0 || module.length > MAX_MODULE_BYTES)
            throw new IllegalArgumentException("WASM_MODULE_SIZE_INVALID");
        if (stdin == null || stdin.length > MAX_STDIN_BYTES) throw new IllegalArgumentException("WASM_STDIN_SIZE_INVALID");
        if (arguments == null || arguments.size() > MAX_ARGUMENTS)
            throw new IllegalArgumentException("WASM_ARGUMENT_COUNT_INVALID");
        long argumentBytes = 0;
        for (String argument : arguments) {
            byte[] encoded = strictUtf8(argument, MAX_ARGUMENT_BYTES, "WASM_ARGUMENT_INVALID");
            argumentBytes += encoded.length;
            for (byte value : encoded) if (value == 0) throw new IllegalArgumentException("WASM_ARGUMENT_INVALID");
        }
        if (argumentBytes > 256 * 1024L) throw new IllegalArgumentException("WASM_ARGUMENT_BYTES_EXCEEDED");
        if (fuel <= 0 || fuel > 10_000_000_000L) throw new IllegalArgumentException("WASM_FUEL_INVALID");
        if (memoryBytes <= 0 || memoryBytes > MAX_LINEAR_MEMORY_BYTES)
            throw new IllegalArgumentException("WASM_LINEAR_MEMORY_LIMIT_INVALID");
        if (outputBytes <= 0 || outputBytes > MAX_OUTPUT_BYTES) throw new IllegalArgumentException("WASM_OUTPUT_LIMIT_INVALID");
        if (Native.POINTER_SIZE != Long.BYTES || Native.SIZE_T_SIZE != Long.BYTES)
            throw new IOException("WASM_C_API_REQUIRES_64_BIT_PROCESS");
        if (new ByteVec().size() != 2 * Long.BYTES)
            throw new IOException("WASM_C_API_STRUCTURE_ABI_MISMATCH");
        BasicFileAttributes attributes = Files.readAttributes(runtimeLibrary, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.size() <= 0
                || !runtimeLibrary.toRealPath().equals(runtimeLibrary))
            throw new IOException("WASM_RUNTIME_FILE_UNSAFE");
    }

    private static NativeApi loadPinned(Path runtimeLibrary, String expectedHash) throws IOException {
        String actual = sha256File(runtimeLibrary);
        if (!MessageDigest.isEqual(actual.getBytes(StandardCharsets.US_ASCII), expectedHash.getBytes(StandardCharsets.US_ASCII)))
            throw new IOException("WASM_RUNTIME_DIGEST_MISMATCH");
        try {
            NativeApi api = PINNED_LIBRARIES.computeIfAbsent(runtimeLibrary + ":" + expectedHash,
                    ignored -> Native.load(runtimeLibrary.toString(), NativeApi.class,
                            java.util.Map.of(Library.OPTION_STRING_ENCODING, StandardCharsets.UTF_8.name())));
            // Probe allocations are always released. The library itself remains loaded by JNA.
            Pointer probe = api.wasm_config_new();
            if (probe == null) throw new IOException("WASM_C_API_VERSION_OR_ABI_MISMATCH");
            api.wasm_config_delete(probe);
            return api;
        } catch (UnsatisfiedLinkError | RuntimeException unavailable) {
            throw new IOException("WASM_C_API_LOAD_FAILED", unavailable);
        }
    }

    private static byte[] normalizeModule(NativeApi api, byte[] supplied) throws IOException {
        if (supplied.length >= WASM_MAGIC.length
                && Arrays.equals(WASM_MAGIC, Arrays.copyOf(supplied, WASM_MAGIC.length))) return supplied.clone();
        strictUtf8(supplied, MAX_MODULE_BYTES, "WASM_MODULE_ENCODING_INVALID");
        if (indexOfNul(supplied) >= 0) throw new IOException("WASM_MODULE_ENCODING_INVALID");
        ByteVec converted = new ByteVec();
        Pointer error = null;
        try (Memory source = new Memory(supplied.length)) {
            source.write(0, supplied, 0, supplied.length);
            clearVector(converted);
            error = api.wasmtime_wat2wasm(source, new SizeT(supplied.length), converted.getPointer());
            converted.read();
            if (error != null) throw new IOException("WASM_WAT_PARSE_FAILED: " + errorText(api, error));
            if (converted.size.longValue() <= 0 || converted.size.longValue() > MAX_MODULE_BYTES || converted.data == null)
                throw new IOException("WASM_WAT_OUTPUT_INVALID");
            return converted.data.getByteArray(0, Math.toIntExact(converted.size.longValue()));
        } finally {
            if (error != null) api.wasmtime_error_delete(error);
            api.wasm_byte_vec_delete(converted.getPointer());
        }
    }

    private static Result executeModule(NativeApi api, byte[] module, List<String> args,
                                        byte[] stdin, long fuel, long memoryLimit, int outputLimit) throws IOException {
        Pointer engine = null, nativeModule = null, store = null, linker = null, config = null, wasi = null;
        Pointer activeError = null, activeTrap = null;
        OutputCapture capture = new OutputCapture(outputLimit);
        WriteCallback stdout = capture::writeStdout;
        WriteCallback stderr = capture::writeStderr;
        long fuelRemaining = -1;
        try {
            config = api.wasm_config_new();
            if (config == null) throw new IOException("WASM_CONFIG_CREATE_FAILED");
            api.wasmtime_config_consume_fuel_set(config, (byte) 1);
            api.wasmtime_config_parallel_compilation_set(config, (byte) 0);
            api.wasmtime_config_wasm_threads_set(config, (byte) 0);
            api.wasmtime_config_shared_memory_set(config, (byte) 0);
            api.wasmtime_config_wasm_memory64_set(config, (byte) 0);
            api.wasmtime_config_wasm_multi_memory_set(config, (byte) 0);
            api.wasmtime_config_max_wasm_stack_set(config, new SizeT(512 * 1024L));
            engine = api.wasm_engine_new_with_config(config); // transfers config ownership
            config = null;
            if (engine == null) throw new IOException("WASM_ENGINE_CREATE_FAILED");

            try (Memory binary = new Memory(module.length)) {
                binary.write(0, module, 0, module.length);
                PointerByReference nativeModuleOut = new PointerByReference();
                activeError = api.wasmtime_module_new(engine, binary, new SizeT(module.length), nativeModuleOut);
                if (activeError != null) throw nativeError(api, "WASM_MODULE_COMPILE_FAILED", activeError);
                nativeModule = nativeModuleOut.getValue();
                activeError = null;
                if (nativeModule == null) throw new IOException("WASM_MODULE_COMPILE_FAILED");
                requireCommandExport(api, nativeModule);
            }

            store = api.wasmtime_store_new(engine, null, null);
            if (store == null) throw new IOException("WASM_STORE_CREATE_FAILED");
            api.wasmtime_store_limiter(store, memoryLimit, MAX_TABLE_ELEMENTS,
                    MAX_INSTANCES, MAX_TABLES, MAX_MEMORIES);
            Pointer context = api.wasmtime_store_context(store);
            activeError = api.wasmtime_context_set_fuel(context, fuel);
            if (activeError != null) throw nativeError(api, "WASM_FUEL_SETUP_FAILED", activeError);
            activeError = null;

            wasi = api.wasi_config_new();
            if (wasi == null) throw new IOException("WASM_WASI_CONFIG_CREATE_FAILED");
            if (!configureArguments(api, wasi, args)) {
                api.wasi_config_delete(wasi);
                wasi = null;
                throw new IOException("WASM_ARGUMENT_ENCODING_INVALID");
            }
            ByteVec stdinVec = new ByteVec();
            try (Memory input = new Memory(Math.max(1, stdin.length))) {
                if (stdin.length > 0) input.write(0, stdin, 0, stdin.length);
                api.wasm_byte_vec_new(stdinVec.getPointer(), new SizeT(stdin.length), input);
            }
            stdinVec.read();
            api.wasi_config_set_stdin_bytes(wasi, stdinVec.getPointer()); // transfers vector ownership
            api.wasi_config_set_stdout_custom(wasi, stdout, null, null);
            api.wasi_config_set_stderr_custom(wasi, stderr, null, null);
            // No preopens, no inherited process environment/stdin/stdout/stderr, no sockets.
            activeError = api.wasmtime_context_set_wasi(context, wasi); // consumes wasi even on error
            wasi = null;
            if (activeError != null) throw nativeError(api, "WASM_WASI_SETUP_FAILED", activeError);
            activeError = null;

            linker = api.wasmtime_linker_new(engine);
            if (linker == null) throw new IOException("WASM_LINKER_CREATE_FAILED");
            activeError = api.wasmtime_linker_define_wasi(linker);
            if (activeError != null) throw nativeError(api, "WASM_WASI_LINK_FAILED", activeError);
            activeError = null;
            try (Memory moduleName = cString("miniagent")) {
                activeError = api.wasmtime_linker_module(linker, context, moduleName,
                        new SizeT("miniagent".length()), nativeModule);
            }
            if (activeError != null) throw nativeError(api, "WASM_MODULE_LINK_FAILED", activeError);
            activeError = null;

            FunctionHandle function = new FunctionHandle();
            try (Memory moduleName = cString("miniagent")) {
                activeError = api.wasmtime_linker_get_default(linker, context, moduleName,
                        new SizeT("miniagent".length()), function.getPointer());
            }
            if (activeError != null) throw nativeError(api, "WASM_COMMAND_ENTRYPOINT_MISSING", activeError);
            activeError = null;
            function.read();
            if (function.storeId == 0) throw new IOException("WASM_COMMAND_ENTRYPOINT_INVALID");
            PointerByReference trapOut = new PointerByReference();
            activeError = api.wasmtime_func_call(context, function.getPointer(), null, new SizeT(0),
                    null, new SizeT(0), trapOut);
            activeTrap = trapOut.getValue();
            if (activeError != null) {
                Integer exitCode = wasiExitStatus(api, activeError);
                if (exitCode != null) {
                    api.wasmtime_error_delete(activeError);
                    activeError = null;
                    activeTrap = null;
                    fuelRemaining = fuelRemaining(api, context);
                    if (capture.overflowed()) return capture.result(-1, "WASM_OUTPUT_LIMIT_EXCEEDED", fuelRemaining);
                    return capture.result(exitCode, null, fuelRemaining);
                }
                String message = errorText(api, activeError);
                api.wasmtime_error_delete(activeError);
                activeError = null;
                fuelRemaining = fuelRemaining(api, context);
                if (capture.overflowed()) return capture.result(-1, "WASM_OUTPUT_LIMIT_EXCEEDED", fuelRemaining);
                return capture.result(-1, "WASM_EXECUTION_FAILED: " + message, fuelRemaining);
            }
            if (activeTrap != null) {
                String message = trapText(api, activeTrap);
                api.wasm_trap_delete(activeTrap);
                activeTrap = null;
                fuelRemaining = fuelRemaining(api, context);
                if (capture.overflowed()) return capture.result(-1, "WASM_OUTPUT_LIMIT_EXCEEDED", fuelRemaining);
                return capture.result(-1, "WASM_TRAP: " + message, fuelRemaining);
            }
            fuelRemaining = fuelRemaining(api, context);
            if (capture.overflowed()) return capture.result(-1, "WASM_OUTPUT_LIMIT_EXCEEDED", fuelRemaining);
            return capture.result(0, null, fuelRemaining);
        } finally {
            if (activeError != null) api.wasmtime_error_delete(activeError);
            if (activeTrap != null) api.wasm_trap_delete(activeTrap);
            if (linker != null) api.wasmtime_linker_delete(linker);
            if (wasi != null) api.wasi_config_delete(wasi);
            if (store != null) api.wasmtime_store_delete(store);
            if (nativeModule != null) api.wasmtime_module_delete(nativeModule);
            if (engine != null) api.wasm_engine_delete(engine);
            if (config != null) api.wasm_config_delete(config);
            // WASI owns only C callback pointers; retain their Java implementations through destruction.
            Reference.reachabilityFence(stdout);
            Reference.reachabilityFence(stderr);
        }
    }

    /** get_default alone may return a synthetic no-op for a module without _start. */
    private static void requireCommandExport(NativeApi api, Pointer module) throws IOException {
        ByteVec exports = new ByteVec();
        clearVector(exports);
        api.wasmtime_module_exports(module, exports.getPointer());
        exports.read();
        try {
            long size = exports.size.longValue();
            if (size < 1 || size > 65_536 || exports.data == null) throw new IOException("WASM_COMMAND_ENTRYPOINT_MISSING");
            boolean startExport = false;
            for (int i = 0; i < size; i++) {
                Pointer entry = exports.data.getPointer((long) i * Native.POINTER_SIZE);
                Pointer namePointer = api.wasm_exporttype_name(entry);
                if (namePointer == null) continue;
                ByteVec name = new ByteVec(namePointer);
                if (name.data == null) continue;
                long nameLength = name.size.longValue();
                if (nameLength == 6 && Arrays.equals(name.data.getByteArray(0, 6),
                        "_start".getBytes(StandardCharsets.US_ASCII))
                        && api.wasm_externtype_kind(api.wasm_exporttype_type(entry)) == 0) startExport = true;
            }
            if (startExport) return;
            throw new IOException("WASM_COMMAND_ENTRYPOINT_MISSING");
        } finally { api.wasm_exporttype_vec_delete(exports.getPointer()); }
    }

    private static boolean configureArguments(NativeApi api, Pointer wasi, List<String> args) throws IOException {
        if (args.isEmpty()) return api.wasi_config_set_argv(wasi, new SizeT(0), null) != 0;
        List<Memory> values = new ArrayList<>(args.size());
        try (Memory pointers = new Memory((long) args.size() * Native.POINTER_SIZE)) {
            for (int i = 0; i < args.size(); i++) {
                byte[] bytes = strictUtf8(args.get(i), MAX_ARGUMENT_BYTES, "WASM_ARGUMENT_INVALID");
                Memory cstring = new Memory(bytes.length + 1L);
                cstring.write(0, bytes, 0, bytes.length);
                cstring.setByte(bytes.length, (byte) 0);
                values.add(cstring);
                pointers.setPointer((long) i * Native.POINTER_SIZE, cstring);
            }
            return api.wasi_config_set_argv(wasi, new SizeT(args.size()), pointers) != 0;
        } finally {
            for (Memory value : values) value.close();
        }
    }

    private static Integer wasiExitStatus(NativeApi api, Pointer error) {
        IntByReference status = new IntByReference();
        return api.wasmtime_error_exit_status(error, status) != 0 ? status.getValue() : null;
    }

    private static long fuelRemaining(NativeApi api, Pointer context) {
        try (Memory remaining = new Memory(Long.BYTES)) {
            Pointer error = api.wasmtime_context_get_fuel(context, remaining);
            if (error != null) { api.wasmtime_error_delete(error); return -1; }
            return remaining.getLong(0);
        }
    }

    private static IOException nativeError(NativeApi api, String code, Pointer error) {
        return new IOException(code + ": " + errorText(api, error));
    }

    private static String errorText(NativeApi api, Pointer error) {
        ByteVec message = new ByteVec();
        api.wasmtime_error_message(error, message.getPointer());
        message.read();
        return vectorText(api, message);
    }

    private static String trapText(NativeApi api, Pointer trap) {
        ByteVec message = new ByteVec();
        api.wasm_trap_message(trap, message.getPointer());
        message.read();
        return vectorText(api, message);
    }

    private static String vectorText(NativeApi api, ByteVec value) {
        try {
            long size = value.size.longValue();
            if (size <= 0 || size > 64 * 1024L || value.data == null) return "native diagnostic unavailable";
            return new String(value.data.getByteArray(0, (int) size), StandardCharsets.UTF_8);
        } finally { api.wasm_byte_vec_delete(value.getPointer()); }
    }

    private static void clearVector(ByteVec vector) {
        vector.getPointer().clear(vector.size());
        vector.size = new SizeT(0);
        vector.data = null;
        vector.write();
    }

    private static Memory cString(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        Memory memory = new Memory(bytes.length + 1L);
        memory.write(0, bytes, 0, bytes.length);
        memory.setByte(bytes.length, (byte) 0);
        return memory;
    }

    private static byte[] strictUtf8(String value, int maxBytes, String code) {
        if (value == null || value.length() > maxBytes) throw new IllegalArgumentException(code);
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(value));
            if (encoded.remaining() > maxBytes) throw new IllegalArgumentException(code);
            byte[] output = new byte[encoded.remaining()];
            encoded.get(output);
            return output;
        } catch (CharacterCodingException malformed) { throw new IllegalArgumentException(code, malformed); }
    }

    private static void strictUtf8(byte[] value, int maxBytes, String code) throws IOException {
        if (value == null || value.length > maxBytes) throw new IOException(code);
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(value));
        } catch (CharacterCodingException malformed) { throw new IOException(code, malformed); }
    }

    private static int indexOfNul(byte[] value) {
        for (int i = 0; i < value.length; i++) if (value[i] == 0) return i;
        return -1;
    }

    private static String sha256File(Path path) throws IOException {
        java.security.MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isSymbolicLink() || !path.toRealPath().equals(path))
            throw new IOException("WASM_RUNTIME_FILE_UNSAFE");
        byte[] buffer = new byte[64 * 1024];
        long count = 0;
        try (var channel = Files.newByteChannel(path, java.util.Set.of(java.nio.file.StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
             var input = java.nio.channels.Channels.newInputStream(channel)) {
            int n;
            while ((n = input.read(buffer)) >= 0) {
                if (n == 0) continue;
                count += n;
                if (count > 512L * 1024 * 1024) throw new IOException("WASM_RUNTIME_SIZE_LIMIT_EXCEEDED");
                digest.update(buffer, 0, n);
            }
        }
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (count != before.size() || after.size() != before.size()
                || !java.util.Objects.equals(before.fileKey(), after.fileKey())
                || !before.creationTime().equals(after.creationTime())
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !after.isRegularFile() || after.isSymbolicLink() || !path.toRealPath().equals(path))
            throw new IOException("WASM_RUNTIME_CHANGED_WHILE_HASHING");
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Native API boundary, pinned to the v51.0.0 WASI-enabled C headers. */
    public interface NativeApi extends Library {
        Pointer wasm_config_new();
        void wasm_config_delete(Pointer config);
        Pointer wasm_engine_new_with_config(Pointer ownedConfig);
        void wasm_engine_delete(Pointer engine);
        Pointer wasmtime_module_new(Pointer engine, Pointer bytes, SizeT length, PointerByReference moduleOut);
        void wasmtime_module_delete(Pointer module);
        void wasmtime_module_exports(Pointer module, Pointer vectorOut);
        Pointer wasm_exporttype_name(Pointer exportType);
        Pointer wasm_exporttype_type(Pointer exportType);
        byte wasm_externtype_kind(Pointer type);
        void wasm_exporttype_vec_delete(Pointer vector);
        Pointer wasmtime_store_new(Pointer engine, Pointer data, Pointer finalizer);
        void wasmtime_store_delete(Pointer store);
        Pointer wasmtime_store_context(Pointer store);
        void wasmtime_store_limiter(Pointer store, long memoryBytes, long tableElements,
                                    long instanceCount, long tableCount, long memoryCount);
        void wasmtime_config_consume_fuel_set(Pointer config, byte enabled);
        void wasmtime_config_parallel_compilation_set(Pointer config, byte enabled);
        void wasmtime_config_wasm_threads_set(Pointer config, byte enabled);
        void wasmtime_config_shared_memory_set(Pointer config, byte enabled);
        void wasmtime_config_wasm_memory64_set(Pointer config, byte enabled);
        void wasmtime_config_wasm_multi_memory_set(Pointer config, byte enabled);
        void wasmtime_config_max_wasm_stack_set(Pointer config, SizeT bytes);
        Pointer wasmtime_context_set_fuel(Pointer context, long fuel);
        Pointer wasmtime_context_get_fuel(Pointer context, Pointer remainingFuelOut);
        Pointer wasi_config_new();
        void wasi_config_delete(Pointer config);
        byte wasi_config_set_argv(Pointer config, SizeT argc, Pointer argv);
        void wasi_config_set_stdin_bytes(Pointer config, Pointer ownedVector);
        void wasi_config_set_stdout_custom(Pointer config, WriteCallback callback, Pointer data, Finalizer finalizer);
        void wasi_config_set_stderr_custom(Pointer config, WriteCallback callback, Pointer data, Finalizer finalizer);
        Pointer wasmtime_context_set_wasi(Pointer context, Pointer ownedConfig);
        Pointer wasmtime_linker_define_wasi(Pointer linker);
        Pointer wasmtime_linker_new(Pointer engine);
        void wasmtime_linker_delete(Pointer linker);
        Pointer wasmtime_linker_module(Pointer linker, Pointer context, Pointer name,
                                       SizeT nameLength, Pointer module);
        Pointer wasmtime_linker_get_default(Pointer linker, Pointer context, Pointer name,
                                            SizeT nameLength, Pointer functionOut);
        Pointer wasmtime_func_call(Pointer context, Pointer function, Pointer args, SizeT nargs,
                                   Pointer results, SizeT nresults, PointerByReference trapOut);
        byte wasmtime_error_exit_status(Pointer error, IntByReference statusOut);
        void wasmtime_error_message(Pointer error, Pointer messageVectorOut);
        void wasmtime_error_delete(Pointer error);
        void wasm_trap_message(Pointer trap, Pointer messageVectorOut);
        void wasm_trap_delete(Pointer trap);
        void wasm_byte_vec_new(Pointer vectorOut, SizeT length, Pointer bytes);
        void wasm_byte_vec_delete(Pointer vector);
        Pointer wasmtime_wat2wasm(Pointer wat, SizeT watLength, Pointer byteVectorOut);
    }

    public interface WriteCallback extends Callback {
        SignedSizeT invoke(Pointer data, Pointer bytes, SizeT length);
    }
    public interface Finalizer extends Callback { void invoke(Pointer data); }

    private static final class OutputCapture {
        private final int maximum;
        private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        private int total;
        private boolean overflowed;
        private OutputCapture(int maximum) { this.maximum = maximum; }
        private synchronized SignedSizeT writeStdout(Pointer ignored, Pointer bytes, SizeT requested) {
            return write(stdout, bytes, requested);
        }
        private synchronized SignedSizeT writeStderr(Pointer ignored, Pointer bytes, SizeT requested) {
            return write(stderr, bytes, requested);
        }
        private SignedSizeT write(ByteArrayOutputStream target, Pointer bytes, SizeT requested) {
            long size = requested.longValue();
            if (size == 0) return new SignedSizeT(0);
            if (size < 0 || size > Integer.MAX_VALUE || bytes == null) return new SignedSizeT(-ENOSPC);
            int accepted = (int) Math.min(size, maximum - total);
            if (accepted > 0) target.write(bytes.getByteArray(0, accepted), 0, accepted);
            total += accepted;
            if (accepted != size) { overflowed = true; return new SignedSizeT(-ENOSPC); }
            return new SignedSizeT(accepted);
        }
        private synchronized boolean overflowed() { return overflowed; }
        private synchronized Result result(int status, String failure, long fuel) {
            return new Result(status, failure, stdout.toByteArray(), stderr.toByteArray(), overflowed, fuel);
        }
    }

    /** C size_t / ptrdiff_t typedefs; their width follows the pinned process ABI, not C long. */
    public static final class SizeT extends IntegerType {
        private static final long serialVersionUID = 1L;
        public SizeT() { this(0); }
        public SizeT(long value) { super(Native.SIZE_T_SIZE, value, true); }
    }

    public static final class SignedSizeT extends IntegerType {
        private static final long serialVersionUID = 1L;
        public SignedSizeT() { this(0); }
        public SignedSizeT(long value) { super(Native.SIZE_T_SIZE, value, false); }
    }

    @Structure.FieldOrder({"size", "data"})
    public static final class ByteVec extends Structure {
        public SizeT size = new SizeT();
        public Pointer data;
        public ByteVec() { super(); }
        public ByteVec(Pointer pointer) { super(pointer); read(); }
    }

    @Structure.FieldOrder({"storeId", "privateData"})
    public static final class FunctionHandle extends Structure {
        public long storeId;
        public Pointer privateData;
    }

    public record Result(int exitCode, String failure, byte[] stdout, byte[] stderr,
                         boolean outputLimitExceeded, long fuelRemaining) {
        public Result {
            stdout = stdout.clone();
            stderr = stderr.clone();
        }
        @Override public byte[] stdout() { return stdout.clone(); }
        @Override public byte[] stderr() { return stderr.clone(); }
        public boolean succeeded() { return exitCode == 0 && failure == null && !outputLimitExceeded; }
        public String stdoutUtf8() { return new String(stdout, StandardCharsets.UTF_8); }
        public String stderrUtf8() { return new String(stderr, StandardCharsets.UTF_8); }
    }
}
