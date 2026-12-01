package com.miniagent.config.security;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Fixed install paths and digests; none are accepted from a task or model. */
@Data
@ConfigurationProperties(prefix = "agent.tools.wasmtime")
public class WasmtimeSandboxProperties {
    private boolean enabled;
    private String library = "";
    private String librarySha256 = "";
    private String pythonModule = "";
    private String pythonModuleSha256 = "";
}
