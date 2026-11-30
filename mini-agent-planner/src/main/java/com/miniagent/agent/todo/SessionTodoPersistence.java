package com.miniagent.agent.todo;

import com.miniagent.common.context.OwnerContext;

/**
 * 会话 todo 持久化端口。DB 实现供多副本；文件实现供测试/单机回退。
 */
public interface SessionTodoPersistence {

    record State(String activeJson, String suspendedJson) {
        public State {
            activeJson = activeJson == null || activeJson.isBlank() ? "[]" : activeJson;
            suspendedJson = suspendedJson == null || suspendedJson.isBlank() ? null : suspendedJson;
        }
    }

    State load(String sessionId);

    /** True only when load reads the committed authoritative store, not a cache or local fallback. */
    default boolean authoritativeReadback() { return false; }

    record AuthoritativeSnapshot(String sessionId, long taskId, long version, String activeJson) { }

    /** Fresh owner-checked database read, independent of any caller transaction/cache. */
    default AuthoritativeSnapshot loadAuthoritative(String sessionId, OwnerContext owner) {
        throw new UnsupportedOperationException("AUTHORITATIVE_TODO_READBACK_REQUIRED");
    }

    /** Written atomically with the exact task partition; admissionId is a one-shot nonce. */
    record SubmissionProof(String admissionId, String sessionId, long userId, String tenantId, long taskId,
                           int itemId, String argumentsDigest, String evidenceDigest,
                           String registrationInstanceId, String registrationId) { }

    default void saveTaskPartitionWithProof(String sessionId, long taskId, String partitionJson,
                                            String fullSnapshotJson, SubmissionProof proof) {
        throw new UnsupportedOperationException("ATOMIC_TODO_SUBMISSION_PROOF_REQUIRED");
    }

    default boolean hasSubmissionProof(SubmissionProof proof, OwnerContext owner) {
        throw new UnsupportedOperationException("AUTHORITATIVE_TODO_READBACK_REQUIRED");
    }

    void save(String sessionId, String activeJson, String suspendedJson);

    /**
     * Replace one task partition without overwriting partitions changed by another replica.
     * Shared-store implementations should merge the partition atomically. The complete
     * snapshot is provided only as a compatibility fallback for simple stores. A null
     * partition removes that task's partition.
     */
    default void saveTaskPartition(
            String sessionId, long taskId, String partitionJson, String fullSnapshotJson) {
        save(sessionId, fullSnapshotJson, null);
    }

    void delete(String sessionId);
}
