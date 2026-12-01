# Managed sandbox orchestration

`sandbox_exec` is wired to `ManagedSandboxExecutionCoordinator` through the
trusted planner invocation context and `ManagedSandboxRequestFactory`.
Missing provider, native snapshot support or durable state fails closed without
falling back to the legacy executor or a host shell.

The server must provide an explicitly selected registry, durable journal, input
CAS verifier and independent output channel. The request must belong to the
current authenticated tenant, numeric user ID and `WorkspaceContext` session.
The descriptor, acceptance evidence and policy must bind the current platform
and require disposable VM isolation plus bounded resources, immutable inputs,
network isolation, durable status, cancellation/cleanup and signed receipts.
The selected transport must be provisioned locally by deployment wiring. OS
equality alone does not prove physical host locality.

The coordinator verifies actual input content before reservation, commits a
dispatch intent, and submits once. Every recovered reservation only observes
the original request. A crash before submission may therefore leave an unused
identity, which must be reconciled instead of replayed. Cancellation is first
recorded durably and then sent to the original operation.

A verified terminal provider receipt is recorded as a durable fact before
output acceptance. `SUCCEEDED` in the journal means the provider's execution
fact was authenticated; it does not mean the application accepted its output.
Only a private-constructor `CompletedExecution` capability proves that output
and all named artifacts were read independently and matched the signed hashes.
Nonzero exits require a signed failure receipt, confirmed cleanup and independently
verified output before a private `VerifiedFailure` capability permits recovery.
`ToolResult` keeps these capabilities out of JSON. A persisted proof reference is
only a selector: each acceptance pass resumes the same durable operation and
checks exact identity, provider pins, output digests and current source again.
An output mismatch or unavailable storage returns `UNKNOWN`, issues no
capability, and preserves the journal's original provider fact. Recovery may
revalidate the same immutable receipt and outputs; it never submits again.

Observation counts and output reads are bounded. The elapsed-time budget is
cooperative: providers, database access and output channels must enforce their
own I/O deadlines. This synchronous coordinator cannot interrupt arbitrary
blocking implementations. It is not itself proof of isolation or a production
gate. Fixture tests and in-process signing keys do not substitute for external
Windows, macOS and Linux acceptance evidence or a real VM helper.
