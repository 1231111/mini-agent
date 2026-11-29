package com.miniagent.agent.memory.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** A persistent row exists even before the first version of a semantic fact. */
@Entity
@Table(name = "agent_memory_fact_locks")
public class MemoryFactLockEntity {
    @Id
    @Column(name = "identity_key", length = 64)
    private String identityKey;
}
