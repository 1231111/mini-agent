package com.miniagent.agent.sandbox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Child JVM fixture used by the gated live test to model abrupt worker loss. */
public final class LinuxSandboxCrashWorker {
    private LinuxSandboxCrashWorker() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("expected data root, workspace, execution id, and ready marker");
        Path data = Path.of(args[0]).toRealPath();
        Path workspace = Path.of(args[1]).toRealPath();
        String executionId = args[2];
        Path ready = Path.of(args[3]);
        System.setProperty("miniagent.data.dir", data.toString());

        SandboxProperties properties = new SandboxProperties();
        properties.setMode("linux-bwrap");
        properties.setReceiptSigningKey("linux-live-acceptance-signing-key-0123456789abcdef");
        String unit = "miniagent-sandbox-" + executionId;
        SandboxRunJournal journal = new SandboxRunJournal(properties);
        journal.reserve(executionId, unit, 42_198, "linux-sandbox-acceptance", workspace, 20);
        Files.createDirectories(data.resolve("sandbox-staging/run-" + executionId));
        journal.sourceStaged(executionId, "a".repeat(64));

        Process service = new ProcessBuilder("/usr/bin/systemd-run", "--user", "--quiet",
                "--unit=" + unit, "--description=MiniAgent sandbox " + executionId,
                "--property=MemoryAccounting=yes", "--property=MemoryMax=536870912",
                "--property=MemorySwapMax=0", "--property=TasksMax=128",
                "--property=CPUAccounting=yes", "--property=CPUQuota=100%",
                "--", "/bin/sh", "-c", "sleep 60").redirectErrorStream(true).start();
        if (!service.waitFor(10, TimeUnit.SECONDS) || service.exitValue() != 0)
            throw new IllegalStateException("failed to start the crash-test systemd service: "
                    + new String(service.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));

        Files.writeString(ready, "ready");
        while (true) Thread.sleep(1000);
    }
}
