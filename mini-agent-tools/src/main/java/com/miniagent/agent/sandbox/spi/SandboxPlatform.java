package com.miniagent.agent.sandbox.spi;

import java.util.Locale;

/** Client operating-system families used by externally attested provider compatibility evidence. */
public enum SandboxPlatform {
    WINDOWS, MACOS, LINUX;

    /** Detects the client host; an unknown platform never receives a default backend. */
    public static SandboxPlatform detectCurrent() {
        String name = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (name.startsWith("windows")) return WINDOWS;
        if (name.startsWith("mac") || name.startsWith("darwin")) return MACOS;
        if (name.startsWith("linux")) return LINUX;
        throw new IllegalStateException("unsupported sandbox client platform");
    }
}
