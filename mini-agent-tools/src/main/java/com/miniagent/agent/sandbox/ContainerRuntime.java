package com.miniagent.agent.sandbox;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

/** Legacy fakeable engine protocol retained only for isolated contract tests; production has no implementation. */
public interface ContainerRuntime {
    record Reply(int exitCode, String output, long outputBytes, boolean truncated,
                 boolean timedOut, boolean cancelled, boolean outputOverflow) {
        public boolean ok() { return exitCode == 0 && !timedOut && !cancelled && !outputOverflow; }
    }
    Reply call(List<String> arguments, Duration timeout, int captureBytes, int hardBytes) throws IOException;
}
