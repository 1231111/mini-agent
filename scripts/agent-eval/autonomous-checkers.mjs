import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import { isDeepStrictEqual } from 'node:util';
import { setTimeout as delay } from 'node:timers/promises';
import { artifactPath, digest } from './quality-gate.mjs';

export const requireValue = (condition, code) => { if (!condition) throw new Error(code); };
export const pinnedImage = value => typeof value === 'string'
    && /^[a-zA-Z0-9][a-zA-Z0-9._:/-]*@sha256:[a-f0-9]{64}$/.test(value);

/** Only call this for trusted executables/checkers. Agent-authored code belongs in OCI. */
export async function controlledProcess(executable, args, {
    cwd, env = process.env, input = '', timeoutMs = 10000, maxBytes = 1024 * 1024, signal,
} = {}) {
    requireValue(Number.isSafeInteger(timeoutMs) && timeoutMs > 0 && timeoutMs <= 300000, 'CHECKER_TIMEOUT_INVALID');
    const started = performance.now();
    const child = spawn(executable, args, { cwd, env, shell: false, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    let output = '', stderr = '', bytes = 0, timedOut = false, cancelled = false, truncated = false, spawnFailed = false;
    let killing;
    const kill = () => killing ??= (async () => {
        if (!child.pid || child.exitCode !== null || child.signalCode !== null) return;
        if (process.platform === 'win32') {
            const killer = spawn('taskkill', ['/PID', String(child.pid), '/T', '/F'],
                { shell: false, windowsHide: true, stdio: 'ignore' });
            await new Promise(resolve => {
                const timer = setTimeout(() => { killer.kill(); resolve(); }, 4000);
                const done = () => { clearTimeout(timer); resolve(); };
                killer.once('exit', done); killer.once('error', done);
            });
        } else child.kill('SIGKILL');
    })();
    const collect = destination => chunk => {
        bytes += chunk.length;
        if (bytes > maxBytes) { truncated = true; void kill(); return; }
        if (destination === 'stdout') output += chunk.toString('utf8'); else stderr += chunk.toString('utf8');
    };
    child.stdout.on('data', collect('stdout')); child.stderr.on('data', collect('stderr'));
    child.stdin.on('error', () => {});
    const abort = () => { cancelled = true; void kill(); };
    const timer = setTimeout(() => { timedOut = true; void kill(); }, timeoutMs);
    signal?.addEventListener('abort', abort, { once: true });
    if (signal?.aborted) abort();
    const completion = new Promise(resolve => {
        child.once('error', () => { spawnFailed = true; resolve(); });
        child.once('close', resolve);
    });
    child.stdin.end(input);
    try { await completion; } finally {
        clearTimeout(timer); signal?.removeEventListener('abort', abort); if (killing) await killing;
    }
    return { exitCode: child.exitCode, output, stderr, outputBytes: bytes, timedOut, cancelled,
        outputTruncated: truncated, spawnFailed, processExited: spawnFailed || child.exitCode !== null || child.signalCode !== null,
        elapsedMs: Math.round(performance.now() - started) };
}

export function snapshotWorkspace(root) {
    const base = path.resolve(root);
    requireValue(!fs.lstatSync(base).isSymbolicLink() && fs.realpathSync(base) === base, 'CHECKER_WORKSPACE_REPLACED');
    const files = []; let bytes = 0;
    const visit = (directory, prefix = '') => {
        for (const name of fs.readdirSync(directory).sort()) {
            const file = path.join(directory, name), stat = fs.lstatSync(file), relative = prefix + name;
            requireValue(!stat.isSymbolicLink(), 'CHECKER_SYMLINK');
            if (stat.isDirectory()) visit(file, relative + '/');
            else {
                requireValue(stat.isFile() && stat.nlink === 1 && !relative.includes('\n') && !relative.includes('\r'), 'CHECKER_FILE_REQUIRED');
                bytes += stat.size;
                requireValue(bytes <= 4 * 1024 * 1024 && files.length < 100, 'CHECKER_SOURCE_LIMIT');
                files.push({ path: relative, bytes: stat.size, sha256: digest(fs.readFileSync(file)) });
            }
        }
    };
    visit(base);
    files.sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0);
    const sandboxManifest = 'sandbox-input-v1\n' + files.map(file => `${file.path.length}:${file.path}:${file.bytes}:${file.sha256}\n`).join('');
    return { sha256: digest(files), sandboxSha256: digest(sandboxManifest), files, bytes };
}

export function mergeIntervals(intervals) {
    const sorted = intervals.map(([a, b]) => a <= b ? [a, b] : [b, a]).sort((a, b) => a[0] - b[0] || a[1] - b[1]);
    const result = [];
    for (const interval of sorted) {
        const previous = result.at(-1);
        if (!previous || interval[0] > previous[1]) result.push([...interval]);
        else previous[1] = Math.max(previous[1], interval[1]);
    }
    return result;
}

/** Fresh hidden inputs are generated after task completion; expected answers never enter the workspace/model. */
export function hiddenChallenge(seed = crypto.randomBytes(32).toString('hex')) {
    requireValue(/^[a-f0-9]{64}$/.test(seed), 'CHECKER_SEED_INVALID');
    let cursor = 0;
    const random = maximum => crypto.createHmac('sha256', seed).update(String(cursor++)).digest().readUInt32BE() % maximum;
    const vectors = [[], [[1, 2]], [[4, -2], [2, 8]], [[1, 4], [4, 5]], [[5, 5], [-1, -1]],
        [[1, 10], [2, 3], [4, 8]], [[3, 1], [1, 3], [-4, -5]]];
    for (let i = 0; i < 48; i++) vectors.push(Array.from({ length: random(30) }, () => [random(101) - 50, random(101) - 50]));
    return { nonce: crypto.randomBytes(24).toString('hex'), vectors, expected: vectors.map(mergeIntervals), seedSha256: digest(seed) };
}

export function judgeProcess(result, challenge) {
    if (result.spawnFailed) return { pass: false, code: 'CHECKER_PROCESS_START_FAILED' };
    if (result.timedOut || result.cancelled || !result.processExited) return { pass: false, code: 'CHECKER_PROCESS_STOPPED' };
    if (result.outputTruncated) return { pass: false, code: 'CHECKER_OUTPUT_TRUNCATED' };
    if (result.exitCode !== 0) return { pass: false, code: 'CHECKER_NONZERO_EXIT' };
    let actual;
    try { actual = JSON.parse(result.output); } catch { return { pass: false, code: 'CHECKER_INVALID_JSON' }; }
    if (actual.nonce !== challenge.nonce) return { pass: false, code: 'CHECKER_NONCE_MISMATCH' };
    if (!isDeepStrictEqual(actual.actual, challenge.expected)) return { pass: false, code: 'CHECKER_REGRESSION_FAILED' };
    return { pass: true, code: 'INDEPENDENT_CHECK_PASSED', vectors: challenge.vectors.length,
        inputSha256: digest(challenge.vectors), outputSha256: digest(actual.actual) };
}

const pythonDriver = `import contextlib, io, json, pathlib, runpy, sys\npayload=json.load(sys.stdin)\nsource=pathlib.Path('solution.py').read_text(encoding='utf-8')\ncompile(source,'solution.py','exec')\nwith contextlib.redirect_stdout(io.StringIO()):\n    module=runpy.run_path('solution.py',run_name='candidate')\n    solve=module['solve']\n    actual=[solve(item) for item in payload['vectors']]\nprint(json.dumps({'nonce':payload['nonce'],'actual':actual},separators=(',',':')))\n`;

/** Candidate code execution stays disabled until the configured local-VM backend is complete. */
export async function checkPythonArtifact() {
    return { pass: false, code: 'LOCAL_VM_BACKEND_UNAVAILABLE', cleanupConfirmed: false, dispatched: false,
        detail: 'Independent artifact execution requires the local VM guest, CAS publication and verified result channel.' };
}
export function validateSandboxReceipt(receipt, { ownerId, sessionId, workspace, image, success = true } = {}) {
    const sha = value => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);
    const valid = receipt?.schemaVersion === 1 && receipt.kind === 'SANDBOX_EXECUTION' && receipt.backend === 'docker'
        && String(receipt.ownerId) === String(ownerId) && receipt.sessionId === sessionId
        && typeof receipt.workspace === 'string' && typeof workspace === 'string'
        && path.resolve(receipt.workspace) === path.resolve(workspace) && receipt.image === image
        && sha(receipt.sourceSnapshotSha256) && receipt.sourceSnapshotSha256 === receipt.stagingSnapshotSha256
        && receipt.sourceSnapshotSha256 === receipt.sourceSnapshotAfterSha256 && sha(receipt.commandSha256)
        && receipt.sourceUnchanged === true && receipt.dispatched === true && receipt.cleanupConfirmed === true
        && receipt.workspaceWriteback === false && receipt.sandboxChangesDiscarded === true
        && receipt.isolation?.network === 'none' && receipt.isolation.readOnlyRoot === true
        && receipt.isolation.user === '65532:65532' && receipt.isolation.pidsLimit > 0
        && receipt.isolation.memoryMiB > 0 && receipt.isolation.workspaceMiB > 0;
    if (!valid) return { pass: false, code: 'SANDBOX_RECEIPT_INVALID' };
    if (success && (receipt.exitCode !== 0 || receipt.oomKilled || receipt.timedOut || receipt.cancelled
        || receipt.outputTruncated || receipt.success !== true)) return { pass: false, code: 'SANDBOX_DID_NOT_SUCCEED' };
    return { pass: true, code: 'SANDBOX_RECEIPT_VERIFIED' };
}

export async function waitUntil(predicate, { timeoutMs = 10000, intervalMs = 100, signal } = {}) {
    const deadline = performance.now() + timeoutMs;
    do { signal?.throwIfAborted(); if (await predicate()) return true; await delay(intervalMs, undefined, { signal }); }
    while (performance.now() < deadline);
    return false;
}
