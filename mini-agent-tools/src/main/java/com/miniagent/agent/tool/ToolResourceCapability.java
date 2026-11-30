package com.miniagent.agent.tool;

/** Explicitly audited resource authority; unrelated to retry or concurrency policy. */
public enum ToolResourceCapability {
    UNCLASSIFIED, AUDITED_READ_ONLY, FILESYSTEM_MUTATION, EXTERNAL_PROCESS_OR_IO
}
