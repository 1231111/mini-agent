package com.miniagent.agent.sandbox;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LinuxBubblewrapBackendTest {
    private static final int ALLOW = 0x7fff0000;
    private static final int ERRNO_EPERM = 0x00050001;
    private static final int ERRNO_ENOSYS = 0x00050026;
    private static final int KILL_PROCESS = 0x80000000;

    @TempDir Path temp;

    @Test
    void refusesToProbeOutsideLinuxBeforeTouchingHostRuntime() {
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend("Windows 11", "amd64",
                Path.of("C:/missing/bwrap.exe"), Path.of("C:/missing/systemd-run.exe"), Path.of("C:/missing/systemctl.exe"));

        assertThatThrownBy(() -> backend.validate(new SandboxProperties()))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("unsupported on this operating system");
    }

    @Test
    void bubblewrapPlanUsesSeparateNetworkAndPidNamespacesAndOnlyBindsStagedInputs() throws Exception {
        Path input = Files.createDirectory(temp.resolve("input"));
        Path control = Files.createDirectory(temp.resolve("control"));
        Path seccomp = Files.write(temp.resolve("seccomp.bpf"), new byte[]{0});
        SandboxProperties limits = new SandboxProperties();
        limits.setWorkspaceMib(96);
        limits.setTmpMib(16);
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend("Linux", "amd64",
                Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/systemd-run"), Path.of("/usr/bin/systemctl"));

        // @TempDir can be returned through a Windows 8.3 alias. Exercise the production
        // canonical-path contract with the resolved paths instead of weakening that contract.
        input = input.toRealPath();
        control = control.toRealPath();
        seccomp = seccomp.toRealPath();
        List<String> args = backend.buildBubblewrapArguments(input, control, seccomp,
                "/usr/bin/sh", "/control/entrypoint.sh", limits);

        assertThat(args).contains("--unshare-user", "--unshare-pid", "--unshare-net", "--unshare-ipc", "--unshare-uts",
                "--die-with-parent", "--cap-drop", "ALL", "--seccomp", "0");
        assertThat(args).contains("--ro-bind", input.toRealPath().toString(), "/input");
        assertThat(args).contains("--ro-bind", control.toRealPath().toString(), "/control");
        assertThat(args).containsSubsequence("100663296", "--perms", "0777", "--tmpfs", "/workspace",
                "16777216", "--perms", "01777", "--tmpfs", "/tmp",
                "--perms", "0777", "--dir", "/tmp/home", "--remount-ro", "/");
        for (int index = 0; index < args.size(); index++) {
            if (args.get(index).equals("--ro-bind")) {
                assertThat(args.get(index + 1)).isNotEqualTo("/");
                assertThat(args.get(index + 2)).isNotEqualTo("/");
            }
        }
        assertThat(args).containsSubsequence("--", "/usr/bin/sh", "/control/entrypoint.sh");
    }

    @Test
    void cleanupIsNotConfirmedUntilBothLauncherAndScopeAreGone() {
        assertThat(LinuxBubblewrapBackend.cleanupConfirmed(false, true)).isFalse();
        assertThat(LinuxBubblewrapBackend.cleanupConfirmed(true, false)).isFalse();
        assertThat(LinuxBubblewrapBackend.cleanupConfirmed(true, true)).isTrue();
    }

    @Test
    void systemdUsesATransientServiceForPipesAndExecutionResourceLimits() throws Exception {
        SandboxProperties limits = new SandboxProperties();
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend("Linux", "amd64",
                Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/systemd-run"), Path.of("/usr/bin/systemctl"));

        List<String> command = backend.resourceLimitedCommand(limits, "00000000-0000-0000-0000-000000000000",
                List.of("/usr/bin/bwrap", "--", "/usr/bin/true"));

        assertThat(command).contains("--user", "--pipe", "--wait", "--collect", "--property=MemoryMax=536870912",
                "--property=MemorySwapMax=0", "--property=TasksMax=128", "--property=CPUQuota=100%",
                "--property=LimitAS=536870912", "--property=LimitNPROC=128")
                .doesNotContain("--scope");
    }

    @Test
    void x86SeccompFilterBlocksNewNamespacesAndInternetSocketsButKeepsOrdinaryForkAndUnixSockets() throws Exception {
        byte[] filter = new LinuxBubblewrapBackend("Linux", "amd64", Path.of("/usr/bin/bwrap"),
                Path.of("/usr/bin/systemd-run"), Path.of("/usr/bin/systemctl")).seccompProgram();

        assertThat(evaluate(filter, 0xc000003e, 57, 0)).isEqualTo(ALLOW); // fork
        assertThat(evaluate(filter, 0xc000003e, 56, 17)).isEqualTo(ALLOW); // clone without namespace flags
        assertThat(evaluate(filter, 0xc000003e, 56, 0x10000000)).isEqualTo(ERRNO_EPERM); // CLONE_NEWUSER
        assertThat(evaluate(filter, 0xc000003e, 56, 0x80)).isEqualTo(ERRNO_EPERM); // CLONE_NEWTIME
        assertThat(evaluate(filter, 0xc000003e, 272, 0)).isEqualTo(ERRNO_EPERM); // unshare
        assertThat(evaluate(filter, 0xc000003e, 308, 0)).isEqualTo(ERRNO_EPERM); // setns
        assertThat(evaluate(filter, 0xc000003e, 435, 0)).isEqualTo(ERRNO_ENOSYS); // clone3 fallback
        assertThat(evaluate(filter, 0xc000003e, 41, 2)).isEqualTo(ERRNO_EPERM); // AF_INET socket
        assertThat(evaluate(filter, 0xc000003e, 41, 1)).isEqualTo(ALLOW); // AF_UNIX socket
        assertThat(evaluate(filter, 0x40000003, 1, 0)).isEqualTo(KILL_PROCESS); // non-native ABI
        assertThat(evaluate(filter, 0xc000003e, 0x40000001, 0)).isEqualTo(KILL_PROCESS); // x32 ABI
    }

    @Test
    void arm64SeccompFilterUsesItsOwnSyscallTable() throws Exception {
        byte[] filter = new LinuxBubblewrapBackend("Linux", "aarch64", Path.of("/usr/bin/bwrap"),
                Path.of("/usr/bin/systemd-run"), Path.of("/usr/bin/systemctl")).seccompProgram();

        assertThat(evaluate(filter, 0xc00000b7, 220, 17)).isEqualTo(ALLOW); // clone without namespace flags
        assertThat(evaluate(filter, 0xc00000b7, 220, 0x10000000)).isEqualTo(ERRNO_EPERM); // CLONE_NEWUSER
        assertThat(evaluate(filter, 0xc00000b7, 220, 0x80)).isEqualTo(ERRNO_EPERM); // CLONE_NEWTIME
        assertThat(evaluate(filter, 0xc00000b7, 97, 0)).isEqualTo(ERRNO_EPERM); // unshare
        assertThat(evaluate(filter, 0xc00000b7, 268, 0)).isEqualTo(ERRNO_EPERM); // setns
        assertThat(evaluate(filter, 0xc00000b7, 198, 2)).isEqualTo(ERRNO_EPERM); // AF_INET socket
        assertThat(evaluate(filter, 0xc00000b7, 214, 0)).isEqualTo(ALLOW); // munmap, not a network syscall
    }

    private static int evaluate(byte[] filter, int arch, int syscall, int firstArgument) {
        ByteBuffer instructions = ByteBuffer.wrap(filter).order(ByteOrder.LITTLE_ENDIAN);
        int accumulator = 0;
        int pc = 0;
        while (pc * 8 < filter.length) {
            int offset = pc * 8;
            int code = Short.toUnsignedInt(instructions.getShort(offset));
            int trueJump = Byte.toUnsignedInt(filter[offset + 2]);
            int falseJump = Byte.toUnsignedInt(filter[offset + 3]);
            int value = instructions.getInt(offset + 4);
            switch (code) {
                case 0x20 -> accumulator = switch (value) {
                    case 0 -> syscall;
                    case 4 -> arch;
                    case 16 -> firstArgument;
                    default -> throw new AssertionError("unexpected seccomp data offset: " + value);
                };
                case 0x15 -> pc += accumulator == value ? trueJump : falseJump;
                case 0x45 -> pc += (accumulator & value) != 0 ? trueJump : falseJump;
                case 0x06 -> { return value; }
                default -> throw new AssertionError("unexpected BPF instruction: 0x" + Integer.toHexString(code));
            }
            pc++;
        }
        throw new AssertionError("seccomp filter fell through without a return");
    }
}
