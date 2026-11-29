package com.miniagent.agent.sandbox;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Experimental Linux-only host sandbox, selectable only through an explicit opt-in mode.
 * The runtime probe must pass on the target host before each dispatch. Passing that probe
 * is not a substitute for adversarial escape testing or platform release acceptance.
 * Resource enforcement is delegated to a verified transient systemd user service; there is no host-shell
 * fallback when bubblewrap, seccomp, user namespaces, or cgroup controls are unavailable.
 */
public class LinuxBubblewrapBackend {
    private static final int CAPTURE_GRACE_SECONDS = 5;
    private static final int CLEANUP_WAIT_SECONDS = 5;
    private static final ThreadLocal<Boolean> INTERRUPTED_DURING_SYSTEMCTL =
            ThreadLocal.withInitial(() -> false);
    private final String osName;
    private final String architecture;
    private final Path bubblewrap;
    private final Path systemdRun;
    private final Path systemctl;

    public record ExecutionResult(int exitCode, String output, boolean outputTruncated,
                                  boolean outputLimitExceeded, boolean timedOut,
                                  boolean cancelled, boolean cleanupConfirmed) {
        public boolean successful() {
            return exitCode == 0 && !outputLimitExceeded && !timedOut && !cancelled && cleanupConfirmed;
        }
    }

    public LinuxBubblewrapBackend() {
        this(System.getProperty("os.name", ""), System.getProperty("os.arch", ""),
                Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/systemd-run"), Path.of("/usr/bin/systemctl"));
    }

    LinuxBubblewrapBackend(String osName, String architecture, Path bubblewrap,
                           Path systemdRun, Path systemctl) {
        this.osName = osName == null ? "" : osName;
        this.architecture = architecture == null ? "" : architecture;
        this.bubblewrap = bubblewrap;
        this.systemdRun = systemdRun;
        this.systemctl = systemctl;
    }

    /** Checks platform, trusted executable paths, and bounded resource settings without launching anything. */
    public void validate(SandboxProperties properties) throws IOException {
        requireSupportedPlatform();
        validateProperties(properties);
        requireExecutable(bubblewrap, "bubblewrap");
        requireExecutable(systemdRun, "systemd-run");
        requireExecutable(systemctl, "systemctl");
        requireExecutable(Path.of("/usr/bin/python3"), "Python 3 probe runtime");
        for (Path runtime : runtimeDirectories()) requireDirectory(runtime, "runtime directory");
        requireRegularFile(Path.of("/etc/ld.so.cache"), "dynamic linker cache");
        requireDirectory(Path.of("/etc/alternatives"), "system alternatives directory");
    }

    /**
     * Performs a live, disposable check of namespaces, mounts, seccomp, user-systemd resource
     * properties, and process-group launch. This is a probe, not an adversarial escape test.
     */
    public void probe(SandboxProperties properties) throws IOException {
        validate(properties);
        INTERRUPTED_DURING_SYSTEMCTL.remove();
        Path probeRoot = Files.createTempDirectory(Path.of("/tmp"), "miniagent-bwrap-probe-");
        setOwnerOnly(probeRoot, true);
        Path input = Files.createDirectory(probeRoot.resolve("input"));
        Path control = Files.createDirectory(probeRoot.resolve("control"));
        Path seccomp = probeRoot.resolve("seccomp.bpf");
        String unit = "miniagent-sandbox-probe-" + UUID.randomUUID();
        Captured captured = null;
        try {
            setOwnerOnly(input, true);
            setOwnerOnly(control, true);
            String hostUserNamespace = namespaceIdentity("user");
            String hostPidNamespace = namespaceIdentity("pid");
            String hostNetworkNamespace = namespaceIdentity("net");
            String hostIpcNamespace = namespaceIdentity("ipc");
            String hostUtsNamespace = namespaceIdentity("uts");
            Files.writeString(control.resolve("probe.sh"), probeScript(hostUserNamespace, hostPidNamespace,
                    hostNetworkNamespace, hostIpcNamespace, hostUtsNamespace, properties), StandardOpenOption.CREATE_NEW);
            setOwnerOnly(control.resolve("probe.sh"), false);
            Files.write(seccomp, seccompProgram(), StandardOpenOption.CREATE_NEW);
            setOwnerOnly(seccomp, false);
            List<String> bwrapArgs = buildBubblewrapArguments(input, control, seccomp, "/usr/bin/sh", "/control/probe.sh", properties);
            List<String> command = resourceLimitedCommand(properties, unit.substring("miniagent-sandbox-".length()), bwrapArgs);
            ProcessBuilder builder = new ProcessBuilder(command);
            configureSafeEnvironment(builder, true);
            builder.redirectInput(seccomp.toFile());
            Process process = builder.start();
            captured = runAndCapture(process, unit, Duration.ofSeconds(20), 64 * 1024);
            if (!captured.cleanupConfirmed()) throw new IOException("bubblewrap probe process cleanup is unconfirmed");
            if (captured.timedOut() || captured.outputLimitExceeded() || captured.exitCode() != 0)
                throw new IOException("bubblewrap namespace/resource probe failed closed: " + bounded(captured.output(), 1000));
            requireCgroupProof(captured.output(), properties);
            if (!captured.output().contains("MINIAGENT_BWRAP_PROBE_OK"))
                throw new IOException("bubblewrap probe did not confirm all isolation invariants");
        } catch (IOException | RuntimeException failure) {
            if (!stopAndConfirmUnit(unit))
                throw new IOException("bubblewrap probe failed and its transient service could not be confirmed stopped", failure);
            throw failure;
        } finally {
            boolean restoreInterrupt = (captured != null && captured.cancelled()) || Thread.interrupted();
            try { deleteProbeTree(probeRoot); }
            finally {
                if (Thread.interrupted() || INTERRUPTED_DURING_SYSTEMCTL.get()) restoreInterrupt = true;
                INTERRUPTED_DURING_SYSTEMCTL.remove();
                if (restoreInterrupt) Thread.currentThread().interrupt();
            }
        }
    }

    /** Executes a generated command against a private source snapshot; there is no host-shell fallback. */
    public ExecutionResult execute(WorkspaceSandbox staging, String command, int timeoutSeconds,
                                   SandboxProperties properties, String executionId) throws IOException {
        return execute(staging, command, timeoutSeconds, properties, executionId, () -> { });
    }

    /**
     * Executes after runtime preflight and reports the exact boundary where the
     * systemd-run launcher has been started. Failures before this point have not
     * dispatched generated code and can be cleaned up without an unknown result.
     */
    public ExecutionResult execute(WorkspaceSandbox staging, String command, int timeoutSeconds,
                                   SandboxProperties properties, String executionId,
                                   Runnable markDispatched) throws IOException {
        requireSupportedPlatform();
        if (staging == null) throw new IOException("sandbox staging is required");
        if (command == null || command.isBlank() || command.length() > 16_000 || command.indexOf('\0') >= 0)
            throw new IOException("sandbox command must contain 1-16000 characters without NUL");
        if (timeoutSeconds < 1 || timeoutSeconds > 3600) throw new IOException("sandbox timeout is outside the supported range");
        Objects.requireNonNull(markDispatched, "markDispatched");
        probe(properties);
        staging.writeControlScripts(command);
        Path seccomp = staging.runRoot().resolve("linux-seccomp-" + UUID.randomUUID() + ".bpf");
        Files.write(seccomp, seccompProgram(), StandardOpenOption.CREATE_NEW);
        setOwnerOnly(seccomp, false);
        Process process = null;
        boolean cleanup = false;
        Captured captured = null;
        INTERRUPTED_DURING_SYSTEMCTL.remove();
        try {
            List<String> bwrapArgs = buildBubblewrapArguments(staging.staging(), staging.controlDirectory(), seccomp,
                    "/usr/bin/sh", "/control/entrypoint.sh", properties);
            if (executionId == null || !executionId.matches("[a-f0-9-]{36}"))
                throw new IOException("sandbox execution identity is invalid");
            List<String> commandLine = resourceLimitedCommand(properties, executionId, bwrapArgs);
            ProcessBuilder builder = new ProcessBuilder(commandLine);
            configureSafeEnvironment(builder, true);
            builder.redirectInput(seccomp.toFile());
            process = builder.start();
            markDispatched.run();
            captured = runAndCapture(process, "miniagent-sandbox-" + executionId,
                    Duration.ofSeconds(timeoutSeconds), properties.getHardOutputBytes());
            cleanup = captured.cleanupConfirmed();
            if (!cleanup) throw new IOException("sandbox process group cleanup is unconfirmed; execution result is not trusted");
            return new ExecutionResult(captured.exitCode(), boundedOutput(captured.output(), properties.getMaxOutputBytes()),
                    captured.outputTruncated() || captured.output().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > properties.getMaxOutputBytes(),
                    captured.outputLimitExceeded(), captured.timedOut(), captured.cancelled(), true);
        } finally {
            boolean restoreInterrupt = captured != null && captured.cancelled();
            if (Thread.interrupted()) restoreInterrupt = true;
            try {
                if (process != null) {
                    String unit = "miniagent-sandbox-" + executionId;
                    if (process.isAlive()) {
                        stopAndConfirmUnit(unit);
                        process.destroyForcibly();
                        try { process.waitFor(CLEANUP_WAIT_SECONDS, TimeUnit.SECONDS); }
                        catch (InterruptedException interrupted) { restoreInterrupt = true; }
                    }
                    cleanup = !process.isAlive() && waitForScopeGone(unit);
                    if (!cleanup) throw new IOException("sandbox systemd service cleanup is unconfirmed");
                }
                try { Files.deleteIfExists(seccomp); }
                catch (IOException cleanupFailure) {
                    if (cleanup) throw cleanupFailure;
                }
            } finally {
                if (Thread.interrupted() || INTERRUPTED_DURING_SYSTEMCTL.get()) restoreInterrupt = true;
                INTERRUPTED_DURING_SYSTEMCTL.remove();
                if (restoreInterrupt) Thread.currentThread().interrupt();
            }
        }
    }

    List<String> buildBubblewrapArguments(Path input, Path control, Path seccomp,
                                          String innerExecutable, String innerScript,
                                          SandboxProperties properties) throws IOException {
        requireSupportedPlatform();
        Path inputPath = canonicalDirectory(input, "input snapshot");
        Path controlPath = canonicalDirectory(control, "control directory");
        Path seccompPath = canonicalRegularFile(seccomp, "seccomp filter");
        validateProperties(properties);
        List<String> args = new ArrayList<>(List.of(
                bubblewrap.toString(), "--die-with-parent",
                "--unshare-user", "--unshare-pid", "--unshare-net", "--unshare-ipc", "--unshare-uts",
                "--hostname", "miniagent-sandbox", "--cap-drop", "ALL",
                "--size", Long.toString((long) 16 * 1024 * 1024), "--tmpfs", "/",
                "--dir", "/usr"));
        List<Path> visibleRuntime = new ArrayList<>(runtimeDirectories());
        Path share = Path.of("/usr/share");
        if (Files.isDirectory(share, LinkOption.NOFOLLOW_LINKS)) visibleRuntime.add(share);
        for (Path runtime : visibleRuntime) {
            String target = runtime.toString();
            String parent = runtime.getParent().toString();
            if (!"/usr".equals(parent)) args.addAll(List.of("--dir", parent));
            args.addAll(List.of("--ro-bind", runtime.toString(), target));
        }
        args.addAll(List.of("--dir", "/etc", "--ro-bind", "/etc/alternatives", "/etc/alternatives",
                "--ro-bind", "/etc/ld.so.cache", "/etc/ld.so.cache",
                "--dir", "/bin", "--ro-bind", "/bin", "/bin",
                "--dir", "/sbin", "--ro-bind", "/sbin", "/sbin",
                "--dir", "/lib", "--ro-bind", "/lib", "/lib"));
        if (Files.isDirectory(Path.of("/lib64")))
            args.addAll(List.of("--dir", "/lib64", "--ro-bind", "/lib64", "/lib64"));
        args.addAll(List.of("--dev", "/dev", "--proc", "/proc",
                "--dir", "/input", "--ro-bind", inputPath.toString(), "/input",
                "--dir", "/control", "--ro-bind", controlPath.toString(), "/control",
                "--size", Long.toString((long) properties.getWorkspaceMib() * 1024 * 1024),
                "--perms", "0777", "--tmpfs", "/workspace",
                "--size", Long.toString((long) properties.getTmpMib() * 1024 * 1024),
                "--perms", "01777", "--tmpfs", "/tmp",
                "--perms", "0777", "--dir", "/tmp/home",
                "--seccomp", "0", "--clearenv",
                "--setenv", "PATH", "/usr/bin:/usr/sbin:/bin:/sbin",
                "--setenv", "HOME", "/tmp/home", "--setenv", "TMPDIR", "/tmp",
                "--setenv", "LANG", "C.UTF-8", "--setenv", "LC_ALL", "C", "--setenv", "TZ", "UTC",
                "--remount-ro", "/", "--chdir", "/workspace", "--", innerExecutable, innerScript));
        // Keep the seccomp file path as a validated private input even though fd 0 supplies its bytes.
        if (!Files.isRegularFile(seccompPath, LinkOption.NOFOLLOW_LINKS)) throw new IOException("seccomp filter disappeared");
        return List.copyOf(args);
    }

    List<String> resourceLimitedCommand(SandboxProperties properties, String unitSuffix,
                                        List<String> sandboxCommand) throws IOException {
        validateProperties(properties);
        if (!unitSuffix.matches("(?:probe-)?[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
            throw new IOException("invalid sandbox systemd unit suffix");
        long memoryBytes = Math.multiplyExact((long) properties.getMemoryMib(), 1024L * 1024L);
        String cpuQuota = String.format(Locale.ROOT, "%.0f%%", properties.getCpus() * 100.0);
        String cgroupProof = "cg=$(awk -F: '$1 == \"0\" { print $3 }' /proc/self/cgroup) || exit 121; "
                + "base=/sys/fs/cgroup$cg; "
                + "printf 'MINIAGENT_CGROUP %s %s %s %s\\n' "
                + "\"$(cat \"$base/memory.max\" 2>/dev/null)\" "
                + "\"$(cat \"$base/pids.max\" 2>/dev/null)\" "
                + "\"$(cat \"$base/cpu.max\" 2>/dev/null)\" "
                + "\"$(cat \"$base/memory.swap.max\" 2>/dev/null)\" || exit 122; exec \"$@\"";
        List<String> args = new ArrayList<>(List.of(systemdRun.toString(),
                "--user", "--pipe", "--quiet", "--wait", "--collect",
                "--unit=miniagent-sandbox-" + unitSuffix,
                "--description=MiniAgent sandbox " + unitSuffix,
                "--property=MemoryAccounting=yes", "--property=MemoryMax=" + memoryBytes,
                "--property=MemorySwapMax=0", "--property=TasksMax=" + properties.getPidsLimit(),
                "--property=CPUAccounting=yes", "--property=CPUQuota=" + cpuQuota,
                "--property=LimitAS=" + memoryBytes, "--property=LimitNPROC=" + properties.getPidsLimit(),
                "--property=LimitNOFILE=256", "--property=LimitCORE=0", "--",
                "/bin/sh", "-c", cgroupProof, "miniagent-resource-service"));
        args.addAll(sandboxCommand);
        return List.copyOf(args);
    }

    private List<Path> runtimeDirectories() {
        List<Path> result = new ArrayList<>(List.of(Path.of("/usr/bin"), Path.of("/usr/lib")));
        for (String optional : List.of("/usr/sbin", "/usr/lib64", "/usr/libexec")) {
            Path path = Path.of(optional);
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) result.add(path);
        }
        return result;
    }

    private void requireSupportedPlatform() throws IOException {
        if (!osName.toLowerCase(Locale.ROOT).contains("linux"))
            throw new IOException("Linux bubblewrap backend is unsupported on this operating system; execution refused");
        String arch = architecture.toLowerCase(Locale.ROOT);
        if (!List.of("amd64", "x86_64", "aarch64", "arm64").contains(arch)
                || ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN)
            throw new IOException("Linux bubblewrap backend does not support this CPU architecture; execution refused");
    }

    private static void validateProperties(SandboxProperties properties) throws IOException {
        if (properties == null) throw new IOException("sandbox resource properties are required");
        if (!Double.isFinite(properties.getCpus()) || properties.getCpus() < 0.1 || properties.getCpus() > 4
                || properties.getMemoryMib() < 64 || properties.getMemoryMib() > 4096
                || properties.getWorkspaceMib() < 16 || properties.getWorkspaceMib() > 2048
                || properties.getTmpMib() < 4 || properties.getTmpMib() > 256
                || (long) properties.getWorkspaceMib() + properties.getTmpMib() + 64 > properties.getMemoryMib()
                || properties.getPidsLimit() < 16 || properties.getPidsLimit() > 512
                || properties.getMaxOutputBytes() < 1024 || properties.getHardOutputBytes() < properties.getMaxOutputBytes()
                || properties.getHardOutputBytes() > 16 * 1024 * 1024)
            throw new IOException("sandbox resource limits are invalid; execution refused");
    }

    private static void requireExecutable(Path path, String label) throws IOException {
        if (path == null || !path.isAbsolute() || !Files.isRegularFile(path) || !Files.isExecutable(path))
            throw new IOException(label + " is absent or not executable at its configured absolute path");
        Path real = path.toRealPath();
        if (!real.isAbsolute() || !Files.isRegularFile(real)) throw new IOException(label + " path is not a trusted regular file");
    }

    private static void requireDirectory(Path path, String label) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath()))
            throw new IOException(label + " is absent, linked, or not a directory: " + path);
    }

    private static void requireRegularFile(Path path, String label) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath()))
            throw new IOException(label + " is absent, linked, or not a regular file: " + path);
    }

    private static String namespaceIdentity(String name) throws IOException {
        if (!Set.of("user", "pid", "net", "ipc", "uts").contains(name))
            throw new IOException("invalid namespace probe name");
        String identity = Files.readSymbolicLink(Path.of("/proc/self/ns", name)).toString();
        if (!identity.matches(name + ":\\[[0-9]+\\]"))
            throw new IOException("host namespace identity is invalid: " + name);
        return identity;
    }

    private static Path canonicalDirectory(Path path, String label) throws IOException {
        if (path == null || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || containsLink(path)
                || !sameCanonicalPath(path, path.toRealPath()))
            throw new IOException(label + " is absent or linked");
        return path;
    }

    private static Path canonicalRegularFile(Path path, String label) throws IOException {
        if (path == null || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || containsLink(path)
                || !sameCanonicalPath(path, path.toRealPath()))
            throw new IOException(label + " is absent or linked");
        return path;
    }

    private static boolean containsLink(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        for (Path cursor = absolute; cursor != null; cursor = cursor.getParent())
            if (Files.isSymbolicLink(cursor)) return true;
        return false;
    }

    private static boolean sameCanonicalPath(Path requested, Path real) {
        String left = requested.toAbsolutePath().normalize().toString();
        String right = real.toAbsolutePath().normalize().toString();
        if (left.startsWith("\\\\?\\")) left = left.substring(4);
        if (right.startsWith("\\\\?\\")) right = right.substring(4);
        return requested.getFileSystem().getSeparator().equals("\\")
                ? left.equalsIgnoreCase(right) : left.equals(right);
    }

    private static void configureSafeEnvironment(ProcessBuilder builder, boolean requireUserSystemd) throws IOException {
        var env = builder.environment();
        String runtimeDir = System.getenv("XDG_RUNTIME_DIR");
        String bus = System.getenv("DBUS_SESSION_BUS_ADDRESS");
        String home = System.getenv("HOME");
        if (requireUserSystemd && (runtimeDir == null || runtimeDir.isBlank() || bus == null || bus.isBlank()))
            throw new IOException("a user systemd session is unavailable; resource isolation cannot be guaranteed");
        env.clear();
        if (runtimeDir != null) env.put("XDG_RUNTIME_DIR", runtimeDir);
        if (bus != null) env.put("DBUS_SESSION_BUS_ADDRESS", bus);
        if (home != null) env.put("HOME", home);
        env.put("PATH", "/usr/bin:/bin");
        env.put("LANG", "C");
        env.put("LC_ALL", "C");
    }

    private Captured runAndCapture(Process process, String unit, Duration timeout, int hardBytes) throws IOException {
        AtomicLong capturedBytes = new AtomicLong();
        AtomicBoolean overflow = new AtomicBoolean();
        AtomicBoolean killing = new AtomicBoolean();
        CompletableFuture<String> stdout = CompletableFuture.supplyAsync(() -> readBounded(process.getInputStream(), capturedBytes, hardBytes, overflow, killing, unit));
        CompletableFuture<String> stderr = CompletableFuture.supplyAsync(() -> readBounded(process.getErrorStream(), capturedBytes, hardBytes, overflow, killing, unit));
        boolean timedOut = false;
        boolean cancelled = false;
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                timedOut = true;
                stopAndConfirmUnit(unit);
            }
            if (!process.waitFor(CLEANUP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                stopAndConfirmUnit(unit);
                process.destroyForcibly();
                process.waitFor(CLEANUP_WAIT_SECONDS, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ignored) {
            // InterruptedException clears the flag. Keep it clear until we have stopped the
            // systemd scope, drained its pipes, and verified the cgroup is empty; restoring it
            // here would make every cleanup wait immediately abort and strand staging data.
            cancelled = true;
            stopAndConfirmUnit(unit);
            if (process.isAlive()) {
                process.destroyForcibly();
                try { process.waitFor(CLEANUP_WAIT_SECONDS, TimeUnit.SECONDS); }
                catch (InterruptedException repeatedCancellation) { cancelled = true; }
            }
        }
        boolean launcherExited = !process.isAlive();
        boolean scopeGone = waitForScopeGone(unit);
        if (!launcherExited || !scopeGone) {
            stopAndConfirmUnit(unit);
            if (process.isAlive()) {
                process.destroyForcibly();
                try { process.waitFor(CLEANUP_WAIT_SECONDS, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            launcherExited = !process.isAlive();
            scopeGone = waitForScopeGone(unit);
        }
        int exitCode = launcherExited ? process.exitValue() : -1;
        if ((!launcherExited || !scopeGone) && exitCode == 0) exitCode = 143;
        String out = join(stdout);
        String err = join(stderr);
        String combined = out.isBlank() ? err : err.isBlank() ? out : out + "\n[stderr]\n" + err;
        return new Captured(exitCode, combined, timedOut, cancelled, overflow.get(), cleanupConfirmed(launcherExited, scopeGone),
                combined.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > Math.max(0, hardBytes - 1024));
    }

    static boolean cleanupConfirmed(boolean launcherExited, boolean scopeEmpty) {
        return launcherExited && scopeEmpty;
    }

    private static String readBounded(InputStream stream, AtomicLong total, int hardBytes,
                                     AtomicBoolean overflow, AtomicBoolean killing, String unit) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(hardBytes, 8192));
        byte[] buffer = new byte[4096];
        try (stream) {
            int count;
            while ((count = stream.read(buffer)) >= 0) {
                long before = total.getAndAdd(count);
                int keep = (int) Math.max(0, Math.min(count, hardBytes - before));
                if (keep > 0) out.write(buffer, 0, keep);
                if (before + count > hardBytes && overflow.compareAndSet(false, true) && killing.compareAndSet(false, true))
                    stopAndConfirmUnit(unit);
            }
        } catch (IOException ignored) { }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String join(CompletableFuture<String> future) throws IOException {
        try { return future.get(CAPTURE_GRACE_SECONDS, TimeUnit.SECONDS); }
        catch (Exception failure) { throw new IOException("sandbox output capture or process drain is unconfirmed", failure); }
    }

    private boolean waitForScopeGone(String unit) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLEANUP_WAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (scopeGone(systemctl, unit)) return true;
            try { Thread.sleep(50); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
        }
        return scopeGone(systemctl, unit);
    }

    public static boolean stopAndConfirmUnit(String unitStem) {
        return stopAndConfirmUnit(Path.of("/usr/bin/systemctl"), unitStem);
    }

    private static boolean stopAndConfirmUnit(Path systemctl, String unitStem) {
        if (!validUnitStem(unitStem)) return false;
        String unit = unitStem + ".service";
        UnitListing initial = listScope(systemctl, unit);
        if (initial == null) return false;
        if (!initial.present()) return true;
        String suffix = unitStem.substring("miniagent-sandbox-".length());
        ControlReply description = systemctl(systemctl, "show", "--property=Description", "--value", unit);
        if (!description.ok() || !description.output().trim().equals("MiniAgent sandbox " + suffix)) return false;
        ControlReply kill = systemctl(systemctl, "kill", "--kill-whom=all", "--signal=SIGKILL", unit);
        if (!kill.ok() && !scopeGone(systemctl, unit)) return false;
        ControlReply stop = systemctl(systemctl, "stop", unit);
        if (!stop.ok() && !scopeGone(systemctl, unit)) return false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLEANUP_WAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (scopeGone(systemctl, unit)) return true;
            try { Thread.sleep(50); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
        }
        return scopeGone(systemctl, unit);
    }

    private static boolean scopeGone(Path systemctl, String unit) {
        UnitListing listing = listScope(systemctl, unit);
        if (listing == null) return false;
        if (!listing.present()) return true;
        ControlReply state = systemctl(systemctl, "show", "--property=ActiveState", "--value", unit);
        if (!state.ok() || !Set.of("inactive", "failed").contains(state.output().trim())) return false;
        ControlReply group = systemctl(systemctl, "show", "--property=ControlGroup", "--value", unit);
        if (!group.ok()) return false;
        String relative = group.output().trim();
        if (relative.isEmpty()) return true;
        if (!relative.matches("/[A-Za-z0-9_./@-]{1,500}") || relative.contains("..")) return false;
        try {
            Path cgroupRoot = Path.of("/sys/fs/cgroup").toRealPath();
            Path directory = cgroupRoot.resolve(relative.substring(1)).normalize();
            if (!directory.startsWith(cgroupRoot)) return false;
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return true;
            if (!directory.equals(directory.toRealPath(LinkOption.NOFOLLOW_LINKS))) return false;
            String events = Files.readString(directory.resolve("cgroup.events"));
            String processes = Files.readString(directory.resolve("cgroup.procs"));
            return events.lines().anyMatch(line -> line.trim().equals("populated 0")) && processes.isBlank();
        } catch (IOException failure) { return false; }
    }

    private static boolean validUnitStem(String unitStem) {
        return unitStem != null && unitStem.matches("miniagent-sandbox-(?:probe-)?[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}");
    }

    private record UnitListing(boolean present) { }
    private record ControlReply(int exitCode, String output) { boolean ok() { return exitCode == 0; } }

    private static UnitListing listScope(Path systemctl, String unit) {
        ControlReply listing = systemctl(systemctl, "list-units", "--all", "--type=service", "--no-legend", "--plain", "--full", unit);
        if (!listing.ok()) return null;
        boolean present = listing.output().lines().map(String::strip).anyMatch(line -> line.startsWith(unit + " ") || line.equals(unit));
        return new UnitListing(present);
    }

    private static ControlReply systemctl(Path executable, String... args) {
        if (executable == null || !executable.isAbsolute()) return new ControlReply(-1, "invalid systemctl path");
        List<String> command = new ArrayList<>(List.of(executable.toString(), "--user", "--no-pager", "--no-ask-password"));
        command.addAll(List.of(args));
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(1, TimeUnit.SECONDS);
                return new ControlReply(-1, "systemctl timed out");
            }
            byte[] bytes = process.getInputStream().readNBytes(16 * 1024);
            return new ControlReply(process.exitValue(), new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
        } catch (InterruptedException interrupted) {
            INTERRUPTED_DURING_SYSTEMCTL.set(true);
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                try { process.waitFor(1, TimeUnit.SECONDS); }
                catch (InterruptedException repeated) { INTERRUPTED_DURING_SYSTEMCTL.set(true); }
            }
            return new ControlReply(-1, "systemctl interrupted");
        } catch (Exception unavailable) { return new ControlReply(-1, "systemctl unavailable"); }
    }

    private static void requireCgroupProof(String output, SandboxProperties properties) throws IOException {
        String marker = Arrays.stream(output.split("\\R"))
                .filter(line -> line.startsWith("MINIAGENT_CGROUP ")).findFirst()
                .orElseThrow(() -> new IOException("systemd service did not report enforced cgroup limits"));
        String[] fields = marker.split("\\s+");
        if (fields.length != 6) throw new IOException("invalid cgroup proof from sandbox probe");
        long expectedMemory = (long) properties.getMemoryMib() * 1024 * 1024;
        long actualMemory = parsePositive(fields[1], "memory.max");
        long actualPids = parsePositive(fields[2], "pids.max");
        long quota = parsePositive(fields[3], "cpu.max quota");
        long period = parsePositive(fields[4], "cpu.max period");
        if (!fields[5].equals("0")) throw new IOException("swap limit is not enforced by the cgroup");
        if (actualMemory > expectedMemory || actualPids > properties.getPidsLimit()
                || quota / (double) period > properties.getCpus() + 0.02)
            throw new IOException("effective cgroup limits exceed the configured sandbox budget");
    }

    private static long parsePositive(String value, String field) throws IOException {
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException invalid) { throw new IOException("invalid or unlimited " + field, invalid); }
    }

    private static String probeScript(String hostUserNamespace, String hostPidNamespace,
                                      String hostNetworkNamespace, String hostIpcNamespace,
                                      String hostUtsNamespace, SandboxProperties properties) {
        return "set -eu\n"
                + "test \"$(stat -f -c %T /)\" = tmpfs\n"
                + "awk '$5 == \"/\" && index(\",\" $6 \",\", \",ro,\") { found=1 } END { exit !found }' /proc/self/mountinfo\n"
                + "awk '$5 == \"/usr/bin\" && index(\",\" $6 \",\", \",ro,\") { found=1 } END { exit !found }' /proc/self/mountinfo\n"
                + "awk '$5 == \"/usr/lib\" && index(\",\" $6 \",\", \",ro,\") { found=1 } END { exit !found }' /proc/self/mountinfo\n"
                + "awk '$5 == \"/input\" && index(\",\" $6 \",\", \",ro,\") { found=1 } END { exit !found }' /proc/self/mountinfo\n"
                + "awk '$5 == \"/control\" && index(\",\" $6 \",\", \",ro,\") { found=1 } END { exit !found }' /proc/self/mountinfo\n"
                + "awk '$5 == \"/workspace\" && $0 ~ / - tmpfs / { found=1 } END { exit !found }' /proc/self/mountinfo\n"
                + "awk '$5 == \"/tmp\" && $0 ~ / - tmpfs / { found=1 } END { exit !found }' /proc/self/mountinfo\n"
                + "if touch /.write-probe 2>/dev/null; then exit 40; fi\n"
                + "test \"$(df -B1 --output=size /workspace | tail -n 1 | tr -d ' ')\" -le "
                + ((long) properties.getWorkspaceMib() * 1024 * 1024) + "\n"
                + "test \"$(df -B1 --output=size /tmp | tail -n 1 | tr -d ' ')\" -le "
                + ((long) properties.getTmpMib() * 1024 * 1024) + "\n"
                + "test \"$(readlink /proc/self/ns/user)\" != '" + hostUserNamespace + "'\n"
                + "test \"$(readlink /proc/self/ns/pid)\" != '" + hostPidNamespace + "'\n"
                + "test \"$(readlink /proc/self/ns/net)\" != '" + hostNetworkNamespace + "'\n"
                + "test \"$(readlink /proc/self/ns/ipc)\" != '" + hostIpcNamespace + "'\n"
                + "test \"$(readlink /proc/self/ns/uts)\" != '" + hostUtsNamespace + "'\n"
                + "if touch /input/.write-probe 2>/dev/null; then exit 41; fi\n"
                + "if touch /control/.write-probe 2>/dev/null; then exit 42; fi\n"
                + "touch /workspace/.write-probe /tmp/.write-probe\n"
                + "grep -q '^Seccomp:[[:space:]]*2$' /proc/self/status\n"
                + "grep -q '^NoNewPrivs:[[:space:]]*1$' /proc/self/status\n"
                + "grep -q '^CapEff:[[:space:]]*0000000000000000$' /proc/self/status\n"
                + "grep -q '^CapPrm:[[:space:]]*0000000000000000$' /proc/self/status\n"
                + "grep -q '^CapBnd:[[:space:]]*0000000000000000$' /proc/self/status\n"
                + "awk 'NR > 1 && $1 != \"lo\" { bad=1 } END { exit bad }' /proc/net/route\n"
                + "awk '$10 != \"lo\" { bad=1 } END { exit bad }' /proc/net/ipv6_route\n"
                + "python3 - <<'PY'\n"
                + "import ctypes, errno, os, socket, sys\n"
                + "for family in (socket.AF_INET, socket.AF_INET6):\n"
                + "    try: socket.socket(family, socket.SOCK_STREAM)\n"
                + "    except OSError as error:\n"
                + "        assert error.errno == errno.EPERM, error\n"
                + "    else: raise AssertionError('seccomp allowed an IP socket')\n"
                + "unix_socket = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); unix_socket.close()\n"
                + "libc = ctypes.CDLL(None, use_errno=True)\n"
                + "for namespace in (0x00020000, 0x10000000):\n"
                + "    ctypes.set_errno(0)\n"
                + "    assert libc.unshare(namespace) == -1 and ctypes.get_errno() == errno.EPERM\n"
                + "child = os.fork()\n"
                + "if child == 0: os._exit(0)\n"
                + "assert os.waitpid(child, 0)[1] == 0\n"
                + "PY\n"
                + "true\n"
                + "test ! -e /etc/shadow\n"
                + "echo MINIAGENT_BWRAP_PROBE_OK\n";
    }

    byte[] seccompProgram() throws IOException {
        requireSupportedPlatform();
        String arch = architecture.toLowerCase(Locale.ROOT);
        boolean amd64 = arch.equals("amd64") || arch.equals("x86_64");
        int auditArch = amd64 ? 0xc000003e : 0xc00000b7;
        int cloneNumber = amd64 ? 56 : 220;
        int socketNumber = amd64 ? 41 : 198;
        int[] denied = amd64
                ? new int[]{101, 103, 155, 161, 163, 164, 165, 166, 167, 168, 169, 172, 173, 175, 176, 179,
                    227, 246, 248, 249, 250, 272, 298, 303, 304, 308, 313, 321, 323, 425, 426, 427}
                : new int[]{39, 40, 41, 97, 217, 218, 219, 224, 225, 241, 264,
                    265, 268, 273, 280, 282, 425, 426, 427};
        List<Insn> program = new ArrayList<>();
        program.add(new Insn(0x20, 0, 0, 4)); // load seccomp_data.arch
        program.add(new Insn(0x15, 1, 0, auditArch)); // reject other syscall ABIs
        program.add(new Insn(0x06, 0, 0, 0x80000000)); // KILL_PROCESS
        program.add(new Insn(0x20, 0, 0, 0)); // load syscall number
        program.add(new Insn(0x45, 0, 1, 0x40000000)); // reject x32 ABI on x86_64
        program.add(new Insn(0x06, 0, 0, 0x80000000));
        // Permit AF_UNIX for tools that use local socketpairs, but do not let
        // a command create an IP, netlink, packet, or other host network socket.
        program.add(new Insn(0x15, 0, 3, socketNumber));
        program.add(new Insn(0x20, 0, 0, 16)); // socket(2) domain
        program.add(new Insn(0x15, 1, 0, 1)); // AF_UNIX is the only permitted family
        program.add(new Insn(0x06, 0, 0, 0x00050001)); // ERRNO(EPERM)
        // Inspect namespace flags only for clone(2); clone3(2) is denied because
        // its flags live behind a pointer that classic seccomp BPF cannot read.
        program.add(new Insn(0x15, 0, 3, cloneNumber)); // if not clone, skip the three-instruction check
        program.add(new Insn(0x20, 0, 0, 16)); // seccomp_data.args[0]
        program.add(new Insn(0x45, 0, 1, 0x7e020080)); // namespace creation flags, including CLONE_NEWTIME
        program.add(new Insn(0x06, 0, 0, 0x00050001)); // ERRNO(EPERM)
        program.add(new Insn(0x15, 0, 1, 435)); // clone3: fail closed on both supported ABIs
        program.add(new Insn(0x06, 0, 0, 0x00050026)); // ENOSYS lets libc safely fall back to clone(2)
        for (int syscall : denied) {
            program.add(new Insn(0x15, 0, 1, syscall));
            program.add(new Insn(0x06, 0, 0, 0x00050001));
        }
        program.add(new Insn(0x06, 0, 0, 0x7fff0000)); // ALLOW
        ByteBuffer bytes = ByteBuffer.allocate(program.size() * 8).order(ByteOrder.nativeOrder());
        for (Insn instruction : program) {
            bytes.putShort((short) instruction.code());
            bytes.put((byte) instruction.jt());
            bytes.put((byte) instruction.jf());
            bytes.putInt(instruction.k());
        }
        return bytes.array();
    }

    private record Insn(int code, int jt, int jf, int k) { }
    private record Captured(int exitCode, String output, boolean timedOut, boolean cancelled,
                            boolean outputLimitExceeded, boolean cleanupConfirmed,
                            boolean outputTruncated) { }

    private static void setOwnerOnly(Path path, boolean directory) throws IOException {
        try {
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString(
                    directory ? "rwx------" : "rw-------"));
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("Linux sandbox staging does not support POSIX permissions", unsupported);
        }
    }

    private static String bounded(String text, int limit) {
        if (text == null || text.length() <= limit) return text == null ? "" : text;
        return text.substring(0, limit);
    }

    private static String boundedOutput(String text, int maxBytes) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return text;
        String marker = "\n[output truncated]\n";
        int keep = Math.max(0, maxBytes - marker.length());
        int head = keep / 2;
        int tail = keep - head;
        String start = new String(bytes, 0, Math.min(head, bytes.length), java.nio.charset.StandardCharsets.UTF_8);
        int from = Math.max(0, bytes.length - tail);
        String end = new String(bytes, from, bytes.length - from, java.nio.charset.StandardCharsets.UTF_8);
        return start + marker + end;
    }

    private static void deleteProbeTree(Path root) throws IOException {
        Path tempRoot = Path.of("/tmp").toRealPath();
        if (root == null || !root.getFileName().toString().startsWith("miniagent-bwrap-probe-")
                || !root.toAbsolutePath().normalize().startsWith(tempRoot)
                || !root.equals(root.toRealPath(LinkOption.NOFOLLOW_LINKS)))
            throw new IOException("invalid bubblewrap probe cleanup target");
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }
}
