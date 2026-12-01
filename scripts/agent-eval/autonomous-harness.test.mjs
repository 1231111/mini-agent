import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { controlledProcess, hiddenChallenge, judgeProcess, mergeIntervals, snapshotWorkspace,
    validateSandboxReceipt, checkPythonArtifact, pinnedImage } from './autonomous-checkers.mjs';
import { digest } from './quality-gate.mjs';
import { parseAutonomousArguments, extractReceipts, sevenStepEvidence, prepareAutonomousCase, authenticateReceipt,
    snapshotBackendJar, verifyBackendJarSnapshot, parseNodeTestSummary, CASE_IDS, defaultSandboxEndpoint, isLocalSandboxEndpoint,
    createAutonomousBackend } from './run-autonomous-acceptance.mjs';

const root = fs.mkdtempSync(path.join(os.tmpdir(), 'miniagent-autonomous-checker-test-'));
test.after(() => fs.rmSync(root, { recursive: true, force: true }));
// This fixture is trusted harness code. It is never a response from, or success claim about, an LLM.
const worker = path.join(root, 'trusted-worker.cjs');
fs.writeFileSync(worker, `let text='';process.stdin.on('data',x=>text+=x);process.stdin.on('end',()=>{
const payload=JSON.parse(text); const mode=process.argv[2];
if(mode==='hang'){setInterval(()=>{},1000);return;}
if(mode==='overflow'){process.stdout.write('x'.repeat(200000));return;}
if(mode==='nonzero'){process.stdout.write('SUCCESS');process.exitCode=3;return;}
const solve=items=>{const result=[];for(const [a,b] of items.map(([a,b])=>[Math.min(a,b),Math.max(a,b)]).sort((a,b)=>a[0]-b[0]||a[1]-b[1])){
let prev=result.at(-1);if(!prev||a>prev[1])result.push([a,b]);else prev[1]=Math.max(prev[1],b);}return result;};
process.stdout.write(JSON.stringify({nonce:mode==='replay'?'old':payload.nonce,actual:mode==='lie'?[]:payload.vectors.map(solve)}));});`);
const execute = (mode, challenge, options = {}) => controlledProcess(process.execPath, [worker, mode], {
    input: JSON.stringify({ nonce: challenge.nonce, vectors: challenge.vectors }), ...options });

test('independent oracle normalizes reversed, nested, touching, duplicate, negative and empty intervals', () => {
    assert.deepEqual(mergeIntervals([[8, 2], [1, -4], [1, 2], [20, 20]]), [[-4, 8], [20, 20]]);
    assert.deepEqual(mergeIntervals([]), []);
});
test('hidden vectors vary by seed and nonce while expected values remain independently computed', () => {
    const first = hiddenChallenge('a'.repeat(64)), second = hiddenChallenge('b'.repeat(64));
    assert.notDeepEqual(first.vectors, second.vectors); assert.notEqual(first.nonce, second.nonce);
    assert.equal(first.vectors.length, 55); assert.deepEqual(first.expected, first.vectors.map(mergeIntervals));
});
test('real trusted child process answers fresh hidden inputs and independent checker accepts', async () => {
    const challenge = hiddenChallenge(); const processResult = await execute('correct', challenge);
    assert.equal(processResult.processExited, true); assert.equal(processResult.exitCode, 0);
    assert.equal(judgeProcess(processResult, challenge).pass, true);
});
test('real syntax error fails compilation, then mechanically repaired trusted fixture compiles', async () => {
    const bad = path.join(root, 'syntax.cjs'); fs.writeFileSync(bad, 'function solve( {');
    const broken = await controlledProcess(process.execPath, ['--check', bad]);
    assert.notEqual(broken.exitCode, 0);
    fs.writeFileSync(bad, 'module.exports = function solve(x) { return x; };');
    assert.equal((await controlledProcess(process.execPath, ['--check', bad])).exitCode, 0);
});
test('a real process claiming SUCCESS with a failed exit cannot pass', async () => {
    const challenge = hiddenChallenge(), result = await execute('nonzero', challenge);
    assert.equal(result.output, 'SUCCESS'); assert.equal(judgeProcess(result, challenge).code, 'CHECKER_NONZERO_EXIT');
});
test('syntactically valid but false result fails actual randomized regression', async () => {
    const challenge = hiddenChallenge();
    assert.equal(judgeProcess(await execute('lie', challenge), challenge).code, 'CHECKER_REGRESSION_FAILED');
});
test('a replayed output nonce fails independent verification', async () => {
    const challenge = hiddenChallenge();
    assert.equal(judgeProcess(await execute('replay', challenge), challenge).code, 'CHECKER_NONCE_MISMATCH');
});
test('real hung process is bounded and exited before checker returns', async () => {
    const result = await execute('hang', hiddenChallenge(), { timeoutMs: 200 });
    assert.equal(result.timedOut, true); assert.equal(result.processExited, true);
    assert.equal(judgeProcess(result, hiddenChallenge()).pass, false);
});
test('real in-flight cancellation cleans up owned child process', async () => {
    const controller = new AbortController(); setTimeout(() => controller.abort(), 200);
    const result = await execute('hang', hiddenChallenge(), { signal: controller.signal });
    assert.equal(result.cancelled, true); assert.equal(result.processExited, true);
});
test('real process output over limit fails instead of accepting truncated evidence', async () => {
    const result = await execute('overflow', hiddenChallenge(), { maxBytes: 1000 });
    assert.equal(result.outputTruncated, true); assert.equal(judgeProcess(result, hiddenChallenge()).pass, false);
});
test('snapshot binds actual source bytes and rejects a substituted symbolic link', async t => {
    const directory = fs.mkdtempSync(path.join(root, 'snapshot-')); fs.writeFileSync(path.join(directory, 'solution.py'), 'one');
    const first = snapshotWorkspace(directory); fs.writeFileSync(path.join(directory, 'solution.py'), 'two');
    assert.notEqual(first.sha256, snapshotWorkspace(directory).sha256);
    try { fs.symlinkSync(worker, path.join(directory, 'link.cjs')); }
    catch { t.diagnostic('OS did not permit file symlink creation; source-byte check still ran'); return; }
    assert.throws(() => snapshotWorkspace(directory), /CHECKER_SYMLINK/);
});
const image = 'python@sha256:' + 'a'.repeat(64);
const valid = { schemaVersion: 1, kind: 'SANDBOX_EXECUTION', backend: 'docker', ownerId: 1, sessionId: 's', workspace: root,
    sourceSnapshotSha256: digest('source'), stagingSnapshotSha256: digest('source'), sourceSnapshotAfterSha256: digest('source'),
    commandSha256: digest('command'), sourceUnchanged: true, image, dispatched: true, exitCode: 0, cleanupConfirmed: true,
    workspaceWriteback: false, sandboxChangesDiscarded: true, success: true,
    isolation: { network: 'none', readOnlyRoot: true, user: '65532:65532', pidsLimit: 64, memoryMiB: 256, workspaceMiB: 64 } };
const binding = { ownerId: 1, sessionId: 's', workspace: root, image };
test('sandbox receipt requires matching identity, source, immutable image, isolation and cleanup', () => {
    assert.equal(validateSandboxReceipt(valid, binding).pass, true);
    for (const mutation of [{ ownerId: 2 }, { sessionId: 'foreign' }, { workspace: root + '-foreign' }, { image: 'python:latest' },
        { sourceSnapshotAfterSha256: digest('other') }, { sourceUnchanged: false }, { cleanupConfirmed: false },
        { exitCode: 1 }, { outputTruncated: true }, { success: false }, { isolation: { ...valid.isolation, network: 'bridge' } }]) {
        assert.equal(validateSandboxReceipt({ ...valid, ...mutation }, binding).pass, false, JSON.stringify(mutation));
    }
});
test('an invalid receipt cannot be promoted by a successful answer', () => {
    assert.equal(validateSandboxReceipt({ ...valid, success: true, dispatched: false }, binding).pass, false);
    assert.equal(pinnedImage('python:3.13-alpine'), false);
    assert.equal(validateSandboxReceipt({ ...valid, workspace: undefined }, binding).pass, false);
});
test('live paid opt-in is required before reading any model configuration', () => {
    assert.throws(() => parseAutonomousArguments(['--live']), /EXPLICIT_ALLOW_PAID/);
    assert.throws(() => parseAutonomousArguments(['--live', '--mechanical', '--allow-paid']), /CHOOSE_LIVE/);
    assert.throws(() => parseAutonomousArguments(['--fixture', '--allow-paid']), /PAID_FLAG_REQUIRES_LIVE/);
    assert.equal(parseAutonomousArguments(['--mechanical']).mechanical, true);
});
test('mechanical runner parses current and legacy Node test summaries and rejects empty evidence', () => {
    assert.deepEqual(parseNodeTestSummary('# tests 3\n# pass 2\n# fail 0\n# skipped 1'),
        { tests: 3, passed: 2, failed: 0, skipped: 1, complete: true });
    assert.deepEqual(parseNodeTestSummary('ℹ tests 3\nℹ pass 3\nℹ fail 0\nℹ skipped 0'),
        { tests: 3, passed: 3, failed: 0, skipped: 0, complete: true });
    assert.equal(parseNodeTestSummary('process exited 0').complete, false);
});
test('live diagnostic CLI rejects the stale model identity option', () => {
    const options = parseAutonomousArguments(['--live', '--allow-paid', '--ids', 'syntax-repair',
        '--output', path.join(root, 'live-diagnostic')]);
    assert.equal(options.live, true);
    assert.equal(options['allow-paid'], true);
    assert.equal(options.ids, 'syntax-repair');
    assert.throws(() => parseAutonomousArguments(['--live', '--allow-paid', '--model-identity',
        path.join(root, 'model-identity.json')]), /INVALID_ARGUMENTS/);
});
test('local-VM acceptance cannot resolve or use a non-local sandbox endpoint', () => {
    assert.equal(defaultSandboxEndpoint(), '');
    assert.equal(isLocalSandboxEndpoint('npipe:////./pipe/docker_engine'), false);
    assert.equal(isLocalSandboxEndpoint('unix:///run/user/1000/docker.sock'), false);
    assert.equal(isLocalSandboxEndpoint('tcp://127.0.0.1:2375'), false);
});
test('live backend acceptance refuses before any remote sandbox or model process can start', async () => {
    await assert.rejects(createAutonomousBackend({}), /LOCAL_VM_BACKEND_UNAVAILABLE/);
});
test('real fault workspaces are seeded with independent immutable public contract', () => {
    for (const id of CASE_IDS) {
        const directory = path.join(root, 'case-' + id), definition = prepareAutonomousCase(id, directory);
        assert.equal(definition.testsSha256, digest(fs.readFileSync(path.join(directory, 'public_tests.py'))));
        assert.equal(definition.before.sha256, snapshotWorkspace(directory).sha256);
        assert.match(definition.prompt, /sandbox_exec/); assert.match(definition.prompt, /exec_command/);
    }
});
test('forged answer/file receipts and unpaired or mismatched command results do not count', () => {
    const command = 'python3 -B public_tests.py', receipt = { ...valid, commandSha256: digest(command) };
    const call = { id: 1, sessionId: 's', executionId: 'e', turnIndex: 1, toolName: 'sandbox_exec', stepType: 'TOOL_CALL', toolArgs: JSON.stringify({ command }) };
    const result = { id: 2, sessionId: 's', executionId: 'e', turnIndex: 1, toolName: 'sandbox_exec', stepType: 'TOOL_RESULT', content: JSON.stringify(receipt) };
    assert.equal(extractReceipts([call, result], 's').length, 1);
    assert.equal(extractReceipts([{ ...result, stepType: 'ANSWER' }], 's').length, 0);
    assert.equal(extractReceipts([result], 's').length, 0);
    assert.equal(extractReceipts([call, { ...result, sessionId: 'foreign' }], 's').length, 0);
    assert.equal(extractReceipts([call, { ...result, content: JSON.stringify({ ...receipt, commandSha256: digest('different') }) }], 's').length, 0);
});
test('seven stages cannot pass from a final SUCCESS and a correct artifact alone', () => {
    const evidence = sevenStepEvidence([], [], { pass: true }, { status: 'DONE', terminal: true }, { sha256: 'old' }, { sha256: 'new' });
    assert.equal(evidence.deliver, true); assert.equal(evidence.observe, false); assert.equal(evidence.adapt, false);
    assert.equal(Object.values(evidence).every(Boolean), false);
});
test('receipt HMAC preserves original JSON numeric spelling and rejects forged or altered content', () => {
    const key = crypto.randomBytes(48).toString('hex'), unsigned = '{"isolation":{"cpus":1.0},"success":true}';
    const signature = crypto.createHmac('sha256', key).update(unsigned).digest('hex');
    const signed = unsigned.slice(0, -1) + ',"receiptHmacSha256":"' + signature + '"}';
    assert.equal(authenticateReceipt(signed, key), true);
    assert.equal(authenticateReceipt(signed.replace('1.0', '1.1'), key), false);
    assert.equal(authenticateReceipt(signed, 'x'.repeat(48)), false);
    assert.equal(authenticateReceipt(JSON.stringify(JSON.parse(signed)), key), false);
});

test('backend runs a verified independent binary snapshot even when the build target is rebuilt', () => {
    const directory = fs.mkdtempSync(path.join(root, 'jar-snapshot-'));
    const source = path.join(directory, 'build.jar'), home = path.join(directory, 'home'); fs.mkdirSync(home);
    fs.writeFileSync(source, 'binary-version-1');
    const artifact = snapshotBackendJar(source, home);
    assert.equal(artifact.sourcePath, source); assert.notEqual(artifact.snapshotPath, source);
    assert.equal(artifact.sourceSha256, digest('binary-version-1'));
    assert.equal(artifact.snapshotSha256, artifact.sourceSha256); assert.doesNotThrow(() => verifyBackendJarSnapshot(artifact));
    fs.writeFileSync(source, 'binary-version-2');
    assert.equal(fs.readFileSync(artifact.snapshotPath, 'utf8'), 'binary-version-1');
    assert.doesNotThrow(() => verifyBackendJarSnapshot(artifact));
    fs.writeFileSync(artifact.snapshotPath, 'tampered');
    assert.throws(() => verifyBackendJarSnapshot(artifact), /JAR_SNAPSHOT_CHANGED/);
});
test('seven stages bind failed attempt, intervening edit and new successful source', () => {
    const steps = [{ id: 1, stepType: 'PLAN' }, { id: 3, stepType: 'DECISION' }, { id: 4, stepType: 'TOOL_CALL', toolName: 'edit_file' }];
    const receipts = [{ stepId: 2, callId: 1, receipt: { dispatched: true, exitCode: 1, sourceSnapshotSha256: 'old' } },
        { stepId: 6, callId: 5, receipt: { success: true, exitCode: 0, sourceSnapshotSha256: 'new' } }];
    const evidence = sevenStepEvidence(steps, receipts, { pass: true }, { status: 'DONE', terminal: true }, { sha256: 'old' }, { sha256: 'new' });
    assert.equal(Object.values(evidence).every(Boolean), true);
});
test('live CLI records the missing local-VM backend without starting a provider or backend', async () => {
    const output = path.join(root, 'missing-config');
    const runner = path.join(path.dirname(fileURLToPath(import.meta.url)), 'run-autonomous-acceptance.mjs');
    const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => ['path', 'systemroot', 'windir', 'temp', 'tmp'].includes(key.toLowerCase())));
    const run = await controlledProcess(process.execPath, [runner, '--live', '--allow-paid', '--output', output], { env });
    assert.equal(run.exitCode, 2); assert.match(run.output, /NOT_RUN/);
    const directory = path.join(output, fs.readdirSync(output)[0]), report = JSON.parse(fs.readFileSync(path.join(directory, 'report.json')));
    assert.equal(report.releaseEligible, false); assert.equal(report.status, 'NOT_RUN'); assert.equal(report.counts.notRun, CASE_IDS.length);
    assert.deepEqual(report.errors, ['LOCAL_VM_BACKEND_UNAVAILABLE']);
    assert.ok(report.cases.every(item => item.reasons.includes('LOCAL_VM_BACKEND_UNAVAILABLE')));
    assert.equal(new Set(report.cases.map(item => item.id)).size, CASE_IDS.length);
    assert.equal(fs.existsSync(path.join(directory, 'agent-home')), false);
});
test('independent checker refuses candidate code until the local VM path is provisioned', async () => {
    const directory = fs.mkdtempSync(path.join(root, 'vm-unavailable-checker-'));
    fs.writeFileSync(path.join(directory, 'solution.py'), 'def solve(items)\n    return []\n');
    const original = fs.readFileSync(path.join(directory, 'solution.py'), 'utf8');
    const options = { workspace: directory };
    const broken = await checkPythonArtifact(options); assert.equal(broken.pass, false); assert.equal(broken.cleanupConfirmed, false);
    assert.equal(broken.code, 'LOCAL_VM_BACKEND_UNAVAILABLE');
    assert.equal(fs.readFileSync(path.join(directory, 'solution.py'), 'utf8'), original);
    fs.writeFileSync(path.join(directory, 'solution.py'), `def solve(items):\n    result=[]\n    for a,b in sorted((min(a,b),max(a,b)) for a,b in items):\n        if not result or a > result[-1][1]: result.append([a,b])\n        else: result[-1][1]=max(result[-1][1],b)\n    return result\n`);
    const fixedSource = fs.readFileSync(path.join(directory, 'solution.py'), 'utf8');
    const fixed = await checkPythonArtifact(options); assert.equal(fixed.pass, false); assert.equal(fixed.code, 'LOCAL_VM_BACKEND_UNAVAILABLE');
    assert.equal(fs.readFileSync(path.join(directory, 'solution.py'), 'utf8'), fixedSource);
});
