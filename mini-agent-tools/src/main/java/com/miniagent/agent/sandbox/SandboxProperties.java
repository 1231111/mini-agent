package com.miniagent.agent.sandbox;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Sandbox policy and resource limits. Docker is retired; production native modes are platform-specific. */
@Data
@Component
@ConfigurationProperties(prefix = "agent.tools.sandbox")
public class SandboxProperties {
    private String mode = "disabled";
    private String runtimeExecutable = "";
    // Retained only for contract-test compatibility; there is no production runtime.
    private String runtimeEndpoint = "";
    private String image = "";
    private String receiptSigningKey = "";
    private String workerId = "local";
    private double cpus = 1;
    private int memoryMib = 512;
    private int workspaceMib = 128;
    private int tmpMib = 32;
    private int pidsLimit = 128;
    private int maxConcurrent = 2;
    private long maxInputBytes = 64L * 1024 * 1024;
    private int maxInputFiles = 10_000;
    private int maxOutputBytes = 64 * 1024;
    private int hardOutputBytes = 4 * 1024 * 1024;

    public boolean enabled() { return isTestOnlyMode() || isLinuxBubblewrapMode(); }
    public boolean isTestOnlyMode() { return "test".equals(mode); }
    public boolean isLinuxBubblewrapMode() { return "linux-bwrap".equals(mode); }

    public List<String> validationErrors() {
        List<String> errors = new ArrayList<>();
        if ("docker".equalsIgnoreCase(mode)) {
            errors.add("Docker sandbox mode is retired and unsupported; sandbox_exec remains disabled");
            return List.copyOf(errors);
        }
        if (!"disabled".equals(mode) && !isTestOnlyMode() && !isLinuxBubblewrapMode())
            errors.add("sandbox mode must be disabled, test, or linux-bwrap");
        if (workerId == null || !workerId.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}")) errors.add("sandbox worker-id must be a stable local worker identifier");
        if (isLinuxBubblewrapMode()) {
            if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux"))
                errors.add("linux-bwrap sandbox mode is supported only on Linux; execution remains disabled on this host");
            if (receiptSigningKey == null || receiptSigningKey.isBlank() || receiptSigningKey.length() < 32)
                errors.add("linux-bwrap mode requires a stable receipt-signing-key of at least 32 characters");
            validateResourceLimits(errors);
            return List.copyOf(errors);
        }
        if (!isTestOnlyMode()) return List.copyOf(errors);
        try {
            if (runtimeExecutable == null || !Path.of(runtimeExecutable).isAbsolute())
                errors.add("sandbox runtime-executable must be an absolute operator-owned Docker CLI path");
        } catch (RuntimeException invalid) { errors.add("sandbox runtime-executable is invalid"); }
        if (runtimeEndpoint == null || runtimeEndpoint.length() > 1000 || !(runtimeEndpoint.matches("unix:///[A-Za-z0-9_./-]+")
                || runtimeEndpoint.matches("npipe:////\\./pipe/[A-Za-z0-9_.-]+")))
            errors.add("sandbox runtime-endpoint must be an explicit local unix socket or Windows named pipe");
        if (image == null || image.length() > 500 || !image.matches("[A-Za-z0-9][A-Za-z0-9._:/-]*@sha256:[a-f0-9]{64}"))
            errors.add("sandbox image must be a locally cached repository@sha256 digest");
        if (receiptSigningKey != null && !receiptSigningKey.isBlank() && receiptSigningKey.length() < 32)
            errors.add("sandbox receipt-signing-key must contain at least 32 characters when configured");
        validateResourceLimits(errors);
        return List.copyOf(errors);
    }

    private void validateResourceLimits(List<String> errors) {
        if (!Double.isFinite(cpus) || cpus < 0.1 || cpus > 4) errors.add("sandbox cpus must be between 0.1 and 4");
        if (memoryMib < 64 || memoryMib > 4096) errors.add("sandbox memory-mib must be between 64 and 4096");
        if (workspaceMib < 16 || workspaceMib > 2048 || tmpMib < 4 || tmpMib > 256
                || (long) workspaceMib + tmpMib + 64 > memoryMib)
            errors.add("sandbox tmpfs limits must leave at least 64 MiB of the memory limit for processes");
        if (pidsLimit < 16 || pidsLimit > 512) errors.add("sandbox pids-limit must be between 16 and 512");
        if (maxConcurrent < 1 || maxConcurrent > 8) errors.add("sandbox max-concurrent must be between 1 and 8");
        if (maxInputBytes < 1 || maxInputBytes > (long) workspaceMib * 1024 * 1024 / 2)
            errors.add("sandbox max-input-bytes must use at most half the bounded workspace tmpfs");
        if (maxInputFiles < 1 || maxInputFiles > 50_000) errors.add("sandbox max-input-files must be between 1 and 50000");
        if (maxOutputBytes < 1024 || maxOutputBytes > 1024 * 1024
                || hardOutputBytes < maxOutputBytes || hardOutputBytes > 16 * 1024 * 1024)
            errors.add("sandbox output capture limits are invalid");
    }

    public void requireValid() {
        List<String> errors = validationErrors();
        if (!errors.isEmpty()) throw new IllegalStateException(String.join("; ", errors));
    }
}
