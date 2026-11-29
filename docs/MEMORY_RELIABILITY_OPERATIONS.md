# Memory reliability operations

The relational database is the authoritative memory store. Milvus is an asynchronously rebuilt projection. A successful memory write does not imply that vector indexing has finished.

## Schema rollout

- V45 adds a stable, case-sensitive SHA-256 identity for `(tenant, scope type, scope id, subject, predicate)`, a unique current-version slot, source references, and persistent identity lock rows. Conflicting historical active versions are retained; the row with the highest id stays current and earlier rows are superseded.
- V46 adds index delivery claim tokens and lease expiration. Existing unowned `PROCESSING` rows become `PENDING`.
- V50 persists single-invocation approval decisions. Existing in-memory approvals are intentionally not imported. A new approval is required after an old execution disappears.

Take a database backup before deploying schema changes. Deploy the migrations before starting writers on the new version. Do not run an older writer alongside the new version: an older writer does not maintain the new current-version identity slot. Check desktop startup migration tests as well as the target MySQL version before a production rollout.

## Index monitoring and recovery

The Micrometer gauge `miniagent.memory.index.queue` has a `status` tag with `PENDING`, `PROCESSING`, `FAILED`, and `DONE`. Alert on nonzero `FAILED` and on sustained growth in `PENDING` or `PROCESSING`. A transient delivery retries with backoff; ten unsuccessful attempts move the row to `FAILED`. Expired processing claims are reclaimed by the next scheduler pass.

The following routes require a signed-in `SYSTEM_ADMIN`; tenant administrators cannot invoke them:

| Route | Purpose |
| --- | --- |
| `GET /v1/memory/admin/index` | Queue counts by status |
| `GET /v1/memory/admin/index/failed` | Oldest 50 failed items and diagnostic errors |
| `POST /v1/memory/admin/index/replay-failed` | Reset up to 500 failed records for another delivery attempt |
| `POST /v1/memory/admin/index/rebuild?afterId=0` | Queue reconciliation for up to 500 canonical memory rows |

For a full rebuild, continue with the returned `nextAfterId` while `hasMore` is true. Rebuilds include archived/deleted rows to remove obsolete vectors. Correct the underlying vector service or embedding failure before replaying failed items. Recovery endpoints reject indexing operations when Milvus is not configured. Replay and rebuild actions record the administrator and batch/cursor in the application log.

Each delivery reloads current canonical memory, including when the original outbox event was a delete. This prevents a historical delete replay from deleting a subsequently restored memory. Claims commit before remote index calls; completion requires the same unexpired claim token. Uncertain completions queue a new canonical reconciliation.

Milvus cannot atomically fence an already in-flight RPC using the database claim token. Delivery is at least once. If a remote request finishes late and the application crashes before queueing reconciliation, use the bounded rebuild endpoint. The read path still reloads database rows and checks tenant, scope, and active status before returning vector matches.

## Provenance and trust

Public memory APIs stamp the authenticated user as the assertion source and mark supplied metadata unverified. Callers cannot label their own input as a system configuration, observed tool receipt, or verified confidence. Semantic facts expose a `sourceRef`: user assertions carry a generated assertion reference; event-derived memory points to the persisted event; consolidated facts reference the persisted episode. Model-derived facts default to confidence 0.5. A confidence value is a ranking hint, not factual verification.

Cloud imports carry a cloud-user/revision reference and conservative confidence. The current cloud fact contract does not transmit original tool receipts or source-document hashes; do not treat a cloud revision as proof of the claim. Local sync acknowledgements retain original local assertion/episode provenance.

## Worker leases and approvals

In Redis replica mode, memory background tasks fail closed when Redis is unavailable. Owner-token leases renew periodically; loss is irreversible for that token. Durable memory transactions enlist the held tokens and check them again before commit. Do not substitute JVM-local locking for a failed Redis authority.

Shared approvals bind an opaque request token to the exact tool and arguments digest. A waiter has a 15-second renewable lease. Approvals may arrive at a different node, but only the original in-process waiter may consume the decision once. A restarted node never adopts a historical waiter. Timeout, cancellation, expired observation/approval deadlines, and expired waiter leases require a new approval.

Keep automatic memory evolution OFF in production until its separate evaluation and rollout requirements are satisfied. These changes do not enable automatic evolution.
