# Pinned local Wasmtime runtime

**Latest real-model application acceptance:** `.verify/_wasmtime-acceptance/live-xDEFGQ/report.json` is **PASS**. The real MiMo run observed the initial failing candidate, one graph replan, a corrected candidate with the unchanged harness, a successful retry, independent result `[1,0,-2,7,-120]`, and `DONE/SUCCESS`. The metered proxy settled all 6 dispatched responses before shutdown (`providerUsageComplete=true`, `inFlightRequests=0`); the application process exited and source/JAR provenance remained unchanged. This is a Windows local Wasmtime/WASI acceptance for the fixed task. `releaseEligible=false`; Linux/macOS/Harmony native acceptance and hostile-code operating-system isolation remain outside this result.

**Latest retest:** `.verify/_wasmtime-acceptance/live-EXdN1j/report.json` is FAIL / WAITING. A real initial failure was followed by replan and a successful corrected execution; a mismatched recovery call was denied. The judge returned an invalid response and its retry hit the 12-request limit; the truncated log does not identify the particular protocol defect. The report also contains `SANDBOX_RECEIPT_INVALID`. The complete loop has not passed. Offline recovery, acceptance and journal tests passed 20, 23 and 14 cases respectively. The live run recorded 78,796 tokens; its USD cost is unverified.

**Previous application acceptance (2026-12-01): FAIL.** The report at `.verify/_wasmtime-acceptance/live-iTgdZA/report.json` records a real initial sandbox assertion failure followed by `WAITING / RECOVERY_ANALYSIS_BLOCKED`: the recovery model call raised `InternalServerException`, and no replan or retry execution occurred. Available diagnostics do not establish whether the provider or the network caused the error. The latest targeted Java run passed 110 tests and skipped 2; the Node acceptance contract passed 15 tests. These checks do not establish a production loop. The Windows worker still uses the application OS account; native execution on Linux, macOS and Harmony has not been accepted on those systems, and the `prod` gate remains closed. The operation and effect journal histories are read separately and rechecked, not as an atomic snapshot, leaving a concurrency window.

The metering proxy now blocks later paid calls when a dispatched request has no reliable usage; 17 offline Node tests pass. The historical report cannot establish usage completeness for failed requests, and the fix was enabled for the bounded retest above.

Run from the repository with Node.js 22 or later:

```powershell
node scripts/setup-wasmtime-runtime.mjs
```

On a network that requires the existing HTTPS proxy environment, Node.js 24 supports `node --use-env-proxy scripts/setup-wasmtime-runtime.mjs`. The script never prints proxy values or disables TLS certificate verification. Direct download failure is reported as `WASMTIME_DOWNLOAD_NETWORK_FAILED`.

The default destination is a new versioned directory under `.tools/wasmtime/`, which is ignored by Git. `--parent <directory>` changes the parent. Existing target directories are rejected before downloading; the script does not update, overwrite or remove an existing installation. Failed staging files are only removed by known names; unexpected entries are preserved for inspection. The script does not install system software, use Docker, start Wasmtime, or execute downloaded code.

Artifacts are selected by the reviewed constants in `scripts/lib/wasmtime-runtime-manifest.mjs`. Downloads are HTTPS-only, bounded in size and time, and checked with fixed SHA-256 values. Redirects are restricted to the upstream GitHub asset hosts. The Windows ZIP reader rejects traversal, links, unsupported entry types and ambiguous paths, and extracts only the reviewed DLL and license. The Python WASI module is stored as bytecode. Archive and selected-file hashes are independently checked before publishing a runtime.

The installer emits the absolute paths and pins consumed by the application:

```text
MINI_AGENT_WASMTIME_ENABLED=true
MINI_AGENT_WASMTIME_LIBRARY=<absolute path to wasmtime.dll>
MINI_AGENT_WASMTIME_LIBRARY_SHA256=<pinned DLL SHA-256>
MINI_AGENT_WASI_PYTHON_MODULE=<absolute path to python-3.12.0.wasm>
MINI_AGENT_WASI_PYTHON_SHA256=<pinned module SHA-256>
```

It also prints a PowerShell assignment example. No model keys, user configuration or personal data are read. `runtime-manifest.json` records the installed version, paths and digests; `releaseEligible` remains false. Runtime installation is not production execution or platform acceptance.

| Platform | Upstream Wasmtime C API artifact | Current installer state |
| --- | --- | --- |
| Windows x64 | `wasmtime-v51.0.0-x86_64-windows-c-api.zip` | Archive, DLL and license pins reviewed; local installation and execution probes available |
| Linux x64/arm64 | `wasmtime-v51.0.0-{x86_64,aarch64}-linux-c-api.tar.xz` | Fixed archive and library hashes; restricted tar inventory and selected-member extraction implemented; the local host is Windows, so native load/runtime remains unverified |
| macOS x64/arm64 | `wasmtime-v51.0.0-{x86_64,aarch64}-macos-c-api.tar.xz` | Fixed archive and library hashes; restricted tar inventory and selected-member extraction implemented; macOS host load/runtime remains unverified |

The upstream release page did not expose a release checksum file during this work. Fixed archive hashes were captured from the official Wasmtime 51.0.0 GitHub release; library hashes were calculated from the named DLL/shared-library member in those exact archives. The Windows CLI and C API DLL were loaded/executed locally. Linux and macOS archives were downloaded and hash-checked, their complete tar inventories passed link/path validation, and the selected library members were extracted in a byte-only probe for hash calculation. **They were not loaded or executed on Linux/macOS hosts.** The installer never trusts a checksum fetched beside an arbitrary payload or permits a CLI hash override.

The WASI Python artifact is **VMware Labs' third-party CPython 3.12.0 build**, not a release produced by the Python project. Its fixed release tag is `python/3.12.0+20231211-040d5a6`; its embedded standard library allows basic Python execution without preopening host directories. The module hash also matches the upstream adjacent `.sha256sum`. The CPython license is included. This older build still requires dependency/security review before production distribution. Replacing it requires a reviewed module pin and rerunning the sandbox contracts.

For `.tar.xz` artifacts the script writes only the already-hash-verified archive bytes to a unique private staging file, invokes the platform's fixed system `tar` executable using a literal argument array (`shell:false`), compares full name and verbose type listings, rejects links/special files/path aliases/duplicates, and requests only the two reviewed regular-file members to stdout. It never asks `tar` to extract archive paths into a directory. This inventory/extraction logic was exercised against the four official cross-platform release archives from this Windows host; it does not prove the shared libraries load on their target operating systems.

Sources:

- [Wasmtime 51.0.0](https://github.com/bytecodealliance/wasmtime/releases/tag/v51.0.0)
- [Pinned Python WASI build](https://github.com/vmware-labs/webassembly-language-runtimes/releases/tag/python%2F3.12.0%2B20231211-040d5a6)
- [CPython license](https://github.com/python/cpython/blob/v3.12.0/LICENSE)

Run the installer boundary tests without network or native execution:

```powershell
node --test scripts/test-setup-wasmtime-runtime.mjs
```

The real-application acceptance runner uses a fresh disposable desktop/H2 database, the pinned local Wasmtime artifacts, and the application's real conversation stream. Its fixed `sandbox_exec.command` calls `candidate.product` for five vectors and asserts their complete result array. The initial candidate contains a faulty product implementation; the runner requires its actual assertion failure, then checks that the agent changes only the candidate, replans, and reexecutes the same frozen harness. Business acceptance compares the actual tool JSON array with independently calculated host products; the final prose must mention the actual product -120. It rejects answer text as proof of execution and reports a missing graph recovery event as an acceptance failure.

```powershell
node --test scripts/agent-eval/wasmtime-acceptance.test.mjs
node --use-env-proxy scripts/agent-eval/run-wasmtime-acceptance.mjs --allow-paid --java '<absolute Java 21 executable>'
```

The paid runner reads only the fixed top-level `MIMO_API_KEY`, `LLM_API_KEY`, `LLM_BASE_URL` and `LLM_MODEL` scalars from the local configuration when required. Set all three `MINI_AGENT_EVAL_MODEL_API_KEY`, `MINI_AGENT_EVAL_MODEL_BASE_URL` and `MINI_AGENT_EVAL_MODEL` values to avoid reading it. Only HTTPS MiMo endpoints are permitted. The disposable app receives a random dummy credential and a loopback proxy; the actual provider credential stays in the proxy. Reports contain hashes, counters and fixed failure codes, with no prompts, model response bodies, endpoint URLs or credentials. The runner does not enable host execution, desktop control, MCP, file access, or Docker.

The recorded `live-labC7P` run permitted at most twelve upstream model requests and 2048 requested output tokens per request. `maxObservedTokens` was 120000, checked against provider-reported cumulative usage **after each response**; one in-flight request can exceed it before further requests are blocked. It is not a hard aggregate input-token limit, and no total USD/cost cap is verified. Missing or inconsistent usage blocks further requests. See the runner and each report for the actual limits used.

The MiMo report `.verify/_wasmtime-acceptance/live-labC7P/report.json` is **FAIL**: the real initial WASI assertion failed, the graph was replanned, the candidate was corrected while the frozen command remained unchanged, and a second sandbox execution returned `[1,0,-2,7,-120]`. The final task status was `WAITING`, so this is not an accepted end-to-end closure. The then-current evaluator incorrectly reported legitimate `todo` bookkeeping as an unexpected tool and combined the independent output and final-answer diagnostics; it has since been updated to check them separately while retaining all completion requirements. The updated evaluator requires another real-model run. The cause of `WAITING` remains under investigation.

Reports remain `releaseEligible:false`; this calculation does not establish universal task coverage or Linux/macOS native acceptance. Windows execution has been tested locally, but the worker JVM runs as the app's operating-system user, so hostile-code OS isolation is not production-validated. Linux and macOS execution have not been tested on those hosts, and no HarmonyOS runtime acceptance has been performed. The `prod` startup gate remains closed.
