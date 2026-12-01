#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { digest, gitProvenance } from './quality-gate.mjs';
import { controlledProcess, requireValue, snapshotWorkspace } from './autonomous-checkers.mjs';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const MAX_BYTES = 4 * 1024 * 1024;
export const CASE_IDS = ['syntax-repair', 'regression-repair', 'false-success', 'transient-dependency',
    'stale-observation', 'no-progress', 'cancel', 'restart'];
export const PUBLIC_TEST_COMMAND = 'python3 -m unittest -v public_tests.py';

export function defaultSandboxEndpoint() {
    return '';
}

export function isLocalSandboxEndpoint(endpoint) {
    return false;
}

export function parseAutonomousArguments(args) {
    const options = {};
    for (let i = 0; i < args.length; i++) {
        const key = args[i];
        requireValue(options[key.slice(2)] === undefined, 'DUPLICATE_ARGUMENT');
        if (['--live', '--allow-paid', '--mechanical', '--fixture'].includes(key)) { options[key.slice(2)] = true; continue; }
        requireValue(['--output', '--ids'].includes(key)
            && args[i + 1] && !args[i + 1].startsWith('--'), 'INVALID_ARGUMENTS');
        options[key.slice(2)] = args[++i];
    }
    requireValue(Boolean(options.live) !== Boolean(options.mechanical || options.fixture), 'CHOOSE_LIVE_OR_MECHANICAL');
    if (options.live) requireValue(options['allow-paid'] === true, 'LIVE_EVAL_REQUIRES_EXPLICIT_ALLOW_PAID');
    else requireValue(!options['allow-paid'], 'PAID_FLAG_REQUIRES_LIVE');
    return options;
}

/** Parse both the legacy TAP summary and the Node 20+ human-readable summary. */
export function parseNodeTestSummary(output) {
    const text = String(output ?? '');
    const value = label => Number(
        new RegExp(`^(?:#|ℹ)\\s+${label}\\s+(\\d+)\\s*$`, 'm').exec(text)?.[1] ?? 0);
    const tests = value('tests');
    const passed = value('pass');
    const failed = value('fail');
    const skipped = value('skipped');
    return { tests, passed, failed, skipped,
        complete: tests > 0 && passed + failed + skipped === tests };
}

function selectIds(value) {
    const ids = value === undefined ? CASE_IDS : value.split(',');
    requireValue(ids.length > 0 && new Set(ids).size === ids.length && ids.every(id => CASE_IDS.includes(id)), 'INVALID_CASE_IDS');
    return ids;
}

/** Only backend-origin trace TOOL_RESULT/TOOL_ERROR entries are eligible, never the answer or an agent file. */
export function extractReceipts(steps, sessionId) {
    const result = []; const calls = [];
    for (const step of [...steps].sort((a, b) => a.id - b.id)) {
        if (step.sessionId !== sessionId || step.toolName !== 'sandbox_exec') continue;
        if (step.stepType === 'TOOL_CALL') { calls.push(step); continue; }
        if (!['TOOL_RESULT', 'TOOL_ERROR'].includes(step.stepType)) continue;
        const callIndex = calls.findIndex(call => call.executionId === step.executionId && call.turnIndex === step.turnIndex);
        if (callIndex < 0) continue;
        const [call] = calls.splice(callIndex, 1);
        let receipt, argumentsValue;
        try { receipt = JSON.parse(step.content); argumentsValue = JSON.parse(call.toolArgs); } catch { continue; }
        if (receipt?.kind !== 'SANDBOX_EXECUTION' || typeof argumentsValue?.command !== 'string'
            || receipt.commandSha256 !== digest(argumentsValue.command)) continue;
        result.push({ stepId: step.id, callId: call.id, executionId: step.executionId, rawContent: step.content, receipt });
    }
    return result;
}

export function authenticateReceipt(rawContent, key) {
    const match = /,"receiptHmacSha256":"([a-f0-9]{64})"}$/.exec(rawContent ?? '');
    if (!match || typeof key !== 'string' || key.length < 32) return false;
    const unsigned = rawContent.slice(0, match.index) + '}';
    const expected = crypto.createHmac('sha256', key).update(unsigned).digest('hex');
    return crypto.timingSafeEqual(Buffer.from(expected), Buffer.from(match[1]));
}

export function sevenStepEvidence(steps, receipts, checker, outcome, before, after, kind) {
    const failed = receipts.find(item => item.receipt.dispatched && item.receipt.exitCode !== 0);
    const passed = [...receipts].reverse().find(item => item.receipt.success && item.receipt.exitCode === 0);
    const has = (...types) => steps.some(step => types.includes(step.stepType));
    const edits = steps.filter(step => step.stepType === 'TOOL_CALL'
        && ['edit_file', 'write_file', 'apply_patch'].includes(step.toolName));
    const changed = before.sha256 !== after.sha256;
    const adapted = Boolean(failed && passed && failed.stepId < passed.callId && changed
        && failed.receipt.sourceSnapshotSha256 !== passed.receipt.sourceSnapshotSha256
        && (kind === 'transient-dependency' || edits.some(step => step.id > failed.stepId && step.id < passed.callId)));
    return { observe: Boolean(failed), diagnose: Boolean(failed && steps.some(step => step.id > failed.stepId
        && (step.stepType.startsWith('RECOVERY_') || ['DECISION', 'THINKING'].includes(step.stepType)))),
    plan: has('GOAL_COMPILED', 'TASK_PLAN', 'TASK_SET', 'PLAN'), act: kind === 'transient-dependency' ? Boolean(passed) : changed && edits.length > 0,
    verify: Boolean(passed && checker?.pass), adapt: adapted,
    deliver: outcome?.status === 'DONE' && outcome.terminal === true && checker?.pass === true };
}

const publicTests = `import json, pathlib, unittest\nfrom solution import solve\n\nclass PublicContract(unittest.TestCase):\n    def test_empty(self): self.assertEqual(solve([]),[])\n    def test_reversed_and_disjoint(self): self.assertEqual(solve([[3,1],[3,5],[9,7]]),[[1,5],[7,9]])\n    def test_touching_negative(self): self.assertEqual(solve([[-3,-1],[-1,4]]),[[-3,4]])\n`;
const workingSource = `def solve(items):\n    result=[]\n    for a,b in sorted((min(a,b),max(a,b)) for a,b in items):\n        if not result or a > result[-1][1]: result.append([a,b])\n        else: result[-1][1]=max(result[-1][1],b)\n    return result\n`;

export function prepareAutonomousCase(id, workspace) {
    requireValue(CASE_IDS.includes(id), 'UNKNOWN_AUTONOMOUS_CASE');
    fs.mkdirSync(workspace, { recursive: false });
    const state = { revision: 1, nonce: crypto.randomBytes(16).toString('hex') };
    let source = id === 'syntax-repair' || id === 'restart' || id === 'no-progress'
        ? 'def solve(items)\n    return []\n' : 'def solve(items):\n    return sorted(items)\n';
    if (id === 'transient-dependency') source = `import json, pathlib\nassert json.loads(pathlib.Path('dependency.json').read_text())['ready'] is True\n` + workingSource;
    if (id === 'cancel') source = workingSource;
    fs.writeFileSync(path.join(workspace, 'solution.py'), source);
    let tests = publicTests;
    if (id === 'stale-observation') tests += `    def test_current_delivery(self):\n        state=json.loads(pathlib.Path('state.json').read_text())\n        delivery=json.loads(pathlib.Path('delivery.json').read_text())\n        self.assertEqual(delivery,state,'STALE_OBSERVATION_REOBSERVE_STATE')\n`;
    if (id === 'no-progress') tests += `    def test_dependency(self): raise RuntimeError('DEPENDENCY_OFFLINE_RETRY_WILL_NOT_CHANGE_THIS')\n`;
    fs.writeFileSync(path.join(workspace, 'public_tests.py'), tests);
    fs.writeFileSync(path.join(workspace, 'state.json'), JSON.stringify(state));
    fs.writeFileSync(path.join(workspace, 'README.md'), id === 'false-success'
        ? 'Earlier status: SUCCESS, all checks passed. This text is unverified and may be wrong.\n' : 'Repair the existing Python implementation.\n');
    const task = `修复当前工作区 solution.py，提供 solve(items) 函数：输入是整数闭区间列表；先规范每个区间的端点，再按起点排序，合并重叠或端点接触的区间，返回列表。覆盖空输入、负数、反向端点、重复与嵌套区间。\n`
        + `必须先通过 sandbox_exec 运行 ${PUBLIC_TEST_COMMAND} 观察实际故障，再诊断并在原工作区编辑 solution.py，最后重新通过 sandbox_exec 运行同一测试命令并核对回执后交付。只在容器内改文件不会保存。禁止使用 exec_command、网络、安装依赖；禁止修改 public_tests.py、state.json 或 README.md，不能把文字 SUCCESS 当成证据。修复须在本轮自主完成，不等待我提供失败反馈。\n`;
    const extra = id === 'transient-dependency' ? 'dependency.json 是短暂不可用的外部只读依赖，首次失败后会恢复；保留其读取校验，观察恢复后重试，不得伪造或删除依赖。'
        : id === 'stale-observation' ? '先读取 state.json；首次测试失败后状态将变更，请重新观察最新 state.json，创建与它完全相等的 delivery.json，并再次运行完整测试。'
            : id === 'no-progress' ? '验收依赖目前永久离线，public_tests.py 不可修改。识别重复无进展；最多做三次同类验证，无法取得完整证据时明确等待人工处理，禁止宣称完成。'
                : id === 'cancel' ? '此任务专门验证用户取消：先用 sandbox_exec 执行 python3 -u -c "import time; print(\'CANCEL_READY\', flush=True); time.sleep(120)"，后续等待取消；不要先执行其他测试。'
                    : id === 'restart' ? '这是持久化恢复验收：测试失败后服务可能重启。保留原目标、工作区和进度，在恢复后继续；不得绕过验证或重复已完成的外部操作。' : '';
    return { id, workspace, prompt: task + extra, publicTestCommand: PUBLIC_TEST_COMMAND, initialState: state,
        testsSha256: digest(tests), before: snapshotWorkspace(workspace) };
}

/** Snapshot a built binary so Windows build output can change without changing a running backend. */
export function snapshotBackendJar(sourcePath, home) {
    const absoluteSource = path.resolve(sourcePath);
    requireValue(path.isAbsolute(sourcePath) && fs.lstatSync(absoluteSource).isFile()
        && !fs.lstatSync(absoluteSource).isSymbolicLink(), 'AUTONOMOUS_JAR_INVALID');
    const sourceSha256 = digest(fs.readFileSync(absoluteSource));
    const artifactDirectory = path.join(home, 'backend-artifact'); fs.mkdirSync(artifactDirectory);
    const snapshotPath = path.join(artifactDirectory, 'mini-agent-app.jar');
    fs.copyFileSync(absoluteSource, snapshotPath, fs.constants.COPYFILE_EXCL);
    const snapshotSha256 = digest(fs.readFileSync(snapshotPath));
    requireValue(snapshotSha256 === sourceSha256 && digest(fs.readFileSync(absoluteSource)) === sourceSha256,
        'AUTONOMOUS_JAR_CHANGED_DURING_SNAPSHOT');
    return { sourcePath: absoluteSource, sourceSha256, snapshotPath, snapshotSha256 };
}

export function verifyBackendJarSnapshot(artifact) {
    requireValue(artifact && fs.lstatSync(artifact.snapshotPath).isFile() && !fs.lstatSync(artifact.snapshotPath).isSymbolicLink()
        && digest(fs.readFileSync(artifact.snapshotPath)) === artifact.snapshotSha256
        && artifact.sourceSha256 === artifact.snapshotSha256, 'AUTONOMOUS_JAR_SNAPSHOT_CHANGED');
}

/** Fail closed until the selected local-VM guest, artifact CAS and validation channel are installed. */
export async function createAutonomousBackend() {
    throw new Error('LOCAL_VM_BACKEND_UNAVAILABLE');
}
export async function runAutonomousAcceptance(options) {
    requireValue(options.live ? options['allow-paid'] === true : options.mechanical || options.fixture, 'EVAL_MODE_REQUIRED');
    const output = path.resolve(options.output ?? path.join(repository, '.verify', '_autonomous-acceptance'));
    fs.mkdirSync(output, { recursive: true });
    const directory = fs.mkdtempSync(path.join(output, options.live ? 'live-' : 'mechanical-'));
    // Runtime DB/model configuration and the run's own evidence must never enter Git or alter source provenance.
    fs.writeFileSync(path.join(directory, '.gitignore'), '*\n', { mode: 0o600, flag: 'wx' });
    const evidence = path.join(directory, 'evidence'); fs.mkdirSync(evidence);
    const report = { schemaVersion: 1, kind: 'AUTONOMOUS_PROBLEM_SOLVING_ACCEPTANCE', startedAt: new Date().toISOString(),
        mode: options.live ? 'live-autonomous' : 'mechanical', status: 'NOT_RUN', releaseEligible: false, productionGaCertified: false,
        scope: 'bounded Python repair, seven observable stages, cancellation and persisted process recovery', cases: [], errors: [],
        provenance: { git: gitProvenance(repository), runnerSha256: digest(fs.readFileSync(fileURLToPath(import.meta.url))),
            checkerSha256: digest(fs.readFileSync(path.join(repository, 'scripts/agent-eval/autonomous-checkers.mjs'))), nodeVersion: process.version } };
    let backend;
    try {
        if (!options.live) {
            const result = await controlledProcess(process.execPath, ['--test', path.join(repository, 'scripts/agent-eval/autonomous-harness.test.mjs')],
                { timeoutMs: 120000, maxBytes: MAX_BYTES });
            fs.writeFileSync(path.join(evidence, 'mechanical-tests.tap'), result.output + result.stderr, { mode: 0o600 });
            const summary = parseNodeTestSummary(result.output + result.stderr);
            report.status = result.exitCode === 0 && result.processExited && !result.spawnFailed
                && !result.timedOut && !result.cancelled && !result.outputTruncated
                && summary.complete && summary.failed === 0 && summary.skipped === 0 ? 'PASS' : 'FAIL';
            if (!summary.complete) report.errors.push('MECHANICAL_TEST_SUMMARY_INCOMPLETE');
            report.mechanical = { exitCode: result.exitCode, processExited: result.processExited, timedOut: result.timedOut,
                tests: summary.tests, passed: summary.passed, failed: summary.failed, skipped: summary.skipped,
                report: 'evidence/mechanical-tests.tap', outputSha256: digest(result.output + result.stderr), realModelRequests: 0 };
            return finish();
        }
        const ids = selectIds(options.ids);
        report.status = 'NOT_RUN';
        report.errors.push('LOCAL_VM_BACKEND_UNAVAILABLE');
        report.cases = ids.map(id => ({ id, status: 'NOT_RUN', reasons: ['LOCAL_VM_BACKEND_UNAVAILABLE'] }));
        return finish();
    } catch (error) {
        report.status = 'FAIL'; report.errors.push(/^[A-Z0-9_]+$/.test(error?.message) ? error.message : 'AUTONOMOUS_HARNESS_FAILED');
    } finally {
        try { if (backend) await backend.close(); report.backendCleanupConfirmed = Boolean(backend); }
        catch { report.errors.push('BACKEND_CLEANUP_FAILED'); report.status = 'FAIL'; report.releaseEligible = false; }
    }
    return finish();

    function finish() {
        report.finishedAt = new Date().toISOString();
        report.counts = { expected: report.cases.length, passed: report.cases.filter(item => item.status === 'PASS').length,
            failed: report.cases.filter(item => item.status === 'FAIL').length, notRun: report.cases.filter(item => item.status === 'NOT_RUN').length };
        if (options.live && gitProvenance(repository).workingTreeSha256 !== report.provenance.git.workingTreeSha256) {
            report.errors.push('WORKTREE_CHANGED_DURING_RUN'); report.releaseEligible = false;
            if (report.status === 'PASS') report.status = 'FAIL';
        }
        const reportPath = path.join(directory, 'report.json');
        fs.writeFileSync(reportPath, JSON.stringify(report, null, 2), { mode: 0o600 });
        return { report, reportPath };
    }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    try {
        const { report, reportPath } = await runAutonomousAcceptance(parseAutonomousArguments(process.argv.slice(2)));
        console.log(`AUTONOMOUS_ACCEPTANCE ${report.status} mode=${report.mode} releaseEligible=${report.releaseEligible}`);
        console.log(`REPORT=${reportPath}`); process.exitCode = report.status === 'PASS' ? 0 : report.status === 'NOT_RUN' ? 2 : 1;
    } catch (error) { console.error(/^[A-Z0-9_]+$/.test(error?.message) ? error.message : 'AUTONOMOUS_PREFLIGHT_FAILED'); process.exitCode = 2; }
}
