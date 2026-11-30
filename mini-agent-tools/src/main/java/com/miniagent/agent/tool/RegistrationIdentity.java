package com.miniagent.agent.tool;

import java.util.UUID;

/** Opaque server-issued identity of one registration within one registry lifetime. */
public record RegistrationIdentity(String instanceId, String registrationId) {
    public RegistrationIdentity {
        instanceId = canonical(instanceId);
        registrationId = canonical(registrationId);
    }

    private static String canonical(String value) {
        if (value == null) throw new IllegalArgumentException("registration identity is required");
        UUID parsed = UUID.fromString(value);
        if (!parsed.toString().equals(value)) throw new IllegalArgumentException("invalid registration identity");
        return value;
    }
}
