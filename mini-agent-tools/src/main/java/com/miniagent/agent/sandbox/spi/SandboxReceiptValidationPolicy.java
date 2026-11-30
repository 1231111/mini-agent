package com.miniagent.agent.sandbox.spi;

import java.time.Duration;
import java.util.Set;

/** Deployment-owned freshness and schema policy. No implicit freshness window is embedded in the validator. */
public record SandboxReceiptValidationPolicy(Set<Integer> supportedSchemaVersions,
                                             Duration maximumAge, Duration allowedClockSkew,
                                             Duration platformEvidenceMaximumAge) {
    public SandboxReceiptValidationPolicy {
        supportedSchemaVersions = Set.copyOf(supportedSchemaVersions == null ? Set.of() : supportedSchemaVersions);
        if (supportedSchemaVersions.isEmpty() || supportedSchemaVersions.stream().anyMatch(version -> version == null || version <= 0)
                || maximumAge == null || maximumAge.isZero() || maximumAge.isNegative()
                || allowedClockSkew == null || allowedClockSkew.isNegative()
                || platformEvidenceMaximumAge == null || platformEvidenceMaximumAge.isZero()
                || platformEvidenceMaximumAge.isNegative())
            throw new IllegalArgumentException("receipt validation policy is incomplete");
    }
}
