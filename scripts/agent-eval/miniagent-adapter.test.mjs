import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { miniAgentAdapterPreflight, readAdapterConfiguration, summarizeExecutionLoop } from './miniagent-adapter.mjs';

const directory = path.dirname(fileURLToPath(import.meta.url));
const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'miniagent-live-preflight-'));
test.after(() => fs.rmSync(temp, { recursive: true, force: true }));

const identity = { providerId: 'evaluation-provider', modelId: 'provider/model', configurationRevision: 'eval-config-v1' };
const validEnv = jar => ({ MINI_AGENT_EVAL_JAR: jar, MINI_AGENT_EVAL_MODEL_BASE_URL: 'https://llm.example/v1',
    MINI_AGENT_EVAL_MODEL_API_KEY: 'test-secret-value' });

test('live adapter preflight reports only missing setting names and never endpoint or key values', () => {
    const missing = miniAgentAdapterPreflight({ MINI_AGENT_EVAL_MODEL_API_KEY: 'private-secret-do-not-log' }, identity);
    assert.deepEqual(missing, { status: 'NOT_RUN', reason: 'EVAL_CONFIGURATION_REQUIRED',
        missing: ['MINI_AGENT_EVAL_JAR', 'MINI_AGENT_EVAL_MODEL_BASE_URL'] });
    assert.ok(!JSON.stringify(missing).includes('private-secret-do-not-log'));
});

test('live adapter refuses clear-text remote model endpoints, URL credentials, and control characters in keys', () => {
    const jar = path.join(temp, 'target.jar'); fs.writeFileSync(jar, 'fixture');
    assert.throws(() => readAdapterConfiguration({ ...validEnv(jar), MINI_AGENT_EVAL_MODEL_BASE_URL: 'http://llm.example/v1' }, identity),
        /EVAL_INVALID_MODEL_BASE_URL/);
    assert.throws(() => readAdapterConfiguration({ ...validEnv(jar), MINI_AGENT_EVAL_MODEL_BASE_URL: 'https://user:pass@llm.example/v1' }, identity),
        /EVAL_INVALID_MODEL_BASE_URL/);
    assert.throws(() => readAdapterConfiguration({ ...validEnv(jar), MINI_AGENT_EVAL_MODEL_API_KEY: 'secret\r\nInjected: yes' }, identity),
        /EVAL_MODEL_KEY_REQUIRED/);
    assert.doesNotThrow(() => readAdapterConfiguration({ ...validEnv(jar), MINI_AGENT_EVAL_MODEL_BASE_URL: 'http://127.0.0.1:8080/v1' }, identity));
});

test('loop projection counts failures, recovery, replanning, continuation and completion without retaining trace text', () => {
    const steps = [
        { id: 1, executionId: 'execution-1', stepType: 'TOOL_CALL', content: 'private prompt', toolArgs: 'secret' },
        { id: 2, executionId: 'execution-1', stepType: 'TOOL_ERROR', status: 'FAILURE', content: 'private provider error' },
        { id: 3, executionId: 'execution-1', stepType: 'RECOVERY_REWRITE_GRAPH', content: 'private replanning content' },
        { id: 4, executionId: 'execution-1', stepType: 'TOOL_CALL', content: 'private command' },
        { id: 5, executionId: 'execution-1', stepType: 'TOOL_RESULT', status: 'SUCCESS' },
    ];
    const summary = summarizeExecutionLoop(steps, { executionId: 'execution-1', taskStatus: 'DONE', terminal: true });
    assert.deepEqual(summary, { schemaVersion: 1, traceObserved: true, traceFailure: null, stepCount: 5,
        toolCalls: 2, failureEvents: 1, recoveryEvents: 1, replanEvents: 1, continuedAfterFailure: true,
        continuedAfterRecovery: true,
        completed: true, uiVerified: false, recovered: true, verifiedAfterRecovery: false });
    assert.ok(!JSON.stringify(summary).includes('private'));
});

test('loop projection fails closed on duplicate or cross-execution trace rows', () => {
    const row = { id: 1, executionId: 'execution-1', stepType: 'TOOL_CALL' };
    assert.equal(summarizeExecutionLoop([row, row], { executionId: 'execution-1' }).traceObserved, false);
    assert.equal(summarizeExecutionLoop([{ ...row, executionId: 'foreign' }], { executionId: 'execution-1' }).traceFailure,
        'TRACE_IDENTITY_INVALID');
});

test('replanning before a later failure cannot supply failure-recovery evidence', () => {
    const rows = ['RECOVERY_REWRITE_GRAPH', 'TOOL_ERROR', 'RECOVERY_LOCAL', 'TOOL_CALL', 'TOOL_RESULT']
        .map((stepType, index) => ({ id: index + 1, executionId: 'execution-1', stepType }));
    const summary = summarizeExecutionLoop(rows, { executionId: 'execution-1', taskStatus: 'DONE', terminal: true });
    assert.equal(summary.replanEvents, 0);
    assert.equal(summary.recovered, true);
});

test('built-in live CLI writes NOT_RUN without backend or model requests when required config is absent', () => {
    const root = fs.mkdtempSync(path.join(temp, 'run-'));
    const cases = path.join(root, 'cases.json'), model = path.join(root, 'identity.json'), output = path.join(root, 'reports');
    fs.writeFileSync(cases, JSON.stringify({ schemaVersion: 1, cases: [{ id: 'page', prompt: 'Render a page', sloMs: 60000,
        timeoutMs: 90000, checks: [{ type: 'ui-artifact', viewports: [{ width: 1280, height: 800 }, { width: 390, height: 844 }],
            requiredSelectors: ['main'], requiredActions: [{ id: 'go', action: 'click', selector: 'button',
                observe: { selector: 'output', property: 'textContent' }, expectedState: 'done' }] }] }] }));
    fs.writeFileSync(model, JSON.stringify(identity));
    const env = Object.fromEntries(Object.entries(process.env).filter(([name]) =>
        ['path', 'systemroot', 'windir', 'temp', 'tmp'].includes(name.toLowerCase())));
    env.EVAL_TEST_UNRELATED_SECRET = 'must-never-appear-in-report';
    const result = spawnSync(process.execPath, [path.join(directory, 'run-eval.mjs'), '--live', '--allow-paid',
        '--manifest', cases, '--adapter', path.join(directory, 'miniagent-adapter.mjs'), '--model-identity', model,
        '--output', output, '--run-id', 'missing-config'], { encoding: 'utf8', env, timeout: 15000 });
    assert.equal(result.status, 2, result.stderr);
    assert.match(result.stdout, /EVAL NOT_RUN completed=0\/1/);
    const report = JSON.parse(fs.readFileSync(path.join(output, 'missing-config', 'report.json'), 'utf8'));
    assert.equal(report.status, 'NOT_RUN');
    assert.equal(report.releaseEligible, false);
    assert.equal(report.closedLoopPass, false);
    assert.equal(report.loopSummary.casesWithoutTrace, 1);
    assert.equal(report.loopSummary.failureEvents, 0);
    assert.equal(report.realModelRequests, 0);
    assert.deepEqual(report.missingConfiguration, ['MINI_AGENT_EVAL_JAR', 'MINI_AGENT_EVAL_MODEL_BASE_URL', 'MINI_AGENT_EVAL_MODEL_API_KEY']);
    assert.ok(!JSON.stringify(report).includes('must-never-appear-in-report'));
    assert.ok(!JSON.stringify(report).includes('test-secret-value'));
});
