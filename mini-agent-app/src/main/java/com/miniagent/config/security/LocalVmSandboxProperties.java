package com.miniagent.config.security;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Operator configuration only. No private key, task command, host workspace or credential is accepted here. */
@Data
@ConfigurationProperties(prefix = "agent.tools.local-vm")
public class LocalVmSandboxProperties {
    private boolean enabled;
    private String helperExecutable = "";
    private String helperSha256 = "";
    private List<String> helperArguments = List.of();
    private String descriptorFile = "";
    private String descriptorSha256 = "";
    private String platformEvidenceFile = "";
    private String platformEvidenceFileSha256 = "";
    private long controlTimeoutMs = 5_000;
    private long receiptMaxAgeMs = 300_000;
    private long evidenceMaxAgeMs = 86_400_000;
    private long allowedClockSkewMs = 2_000;
    private Map<String, String> receiptPublicKeys = Map.of();
    private Set<String> revokedReceiptKeyIds = Set.of();
    private Map<String, String> evidencePublicKeys = Map.of();
    private Set<String> revokedEvidenceKeyIds = Set.of();
}
