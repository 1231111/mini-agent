import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createFixtureProvider, parseBackendSmokeArguments, fixtureRecoveryDecision, fixtureRecoveryGraph,
    fixtureRecoveryEvidence, runBackendSmoke } from './autonomous-backend-smoke.mjs';

const recoveryPayload = () => ({ kind: 'UNTRUSTED_RECOVERY_DATA',
    identity: { sessionId: 'session-1', executionId: 'execution-1', planVersion: 7, nodeId: 'tests' },
    failedNode: { id: 'tests', name: 'Independent regression', outputs: [],
        doneWhen: { type: 'command_success', path: '', criteria: 'python3 -m unittest -v public_tests.py', checks: [] } },
    successfulNodes: [{ id: 'repair', outputs: ['solution.py'], receipt: 'actual source receipt' }] });

async function request(provider, body, token = provider.apiKey) {
    return fetch(provider.baseUrl + '/chat/completions', { method: 'POST', headers: {
        Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: provider.modelId, ...body }) });
}
test('fixture provider uses explicit local credentials and rejects wrong authorization', async () => {
    const provider = await createFixtureProvider();
    try {
        const response = await request(provider, { messages: [] }, 'wrong');
        assert.equal(response.status, 400); assert.equal(provider.failure, 'FIXTURE_AUTH_REJECTED');
        assert.equal(provider.requests.length, 0);
    } finally { await provider.close(); }
});
test('fixture router synchronous protocol explicitly describes fixture direct execution', async () => {
    const provider = await createFixtureProvider();
    try {
        const response = await request(provider, { messages: [{ role: 'system', content: '你是执行策略路由器' }, { role: 'user', content: 'solution.py' }] });
        const actual = await response.json(), decision = JSON.parse(actual.choices[0].message.content);
        assert.equal(actual.object, 'chat.completion'); assert.equal(decision.route, 'direct');
        assert.equal(decision.artifactDelivery.evidence, 'solution.py'); assert.equal(provider.requests[0].router, true);
        assert.equal(provider.requests[0].stream, false);
    } finally { await provider.close(); }
});
test('fixture planner outputs independent source and immutable command acceptance nodes', async () => {
    const provider = await createFixtureProvider({ planner: true });
    try {
        const response = await request(provider, { messages: [{ role: 'system', content: '你是任务图编译器' }] });
        const graph = JSON.parse((await response.json()).choices[0].message.content);
        assert.equal(graph.nodes.length, 2); assert.deepEqual(graph.nodes[1].dependsOn, ['repair']);
        assert.equal(graph.nodes[1].doneWhen.type, 'command_success');
        assert.equal(graph.nodes[1].doneWhen.criteria, 'python3 -m unittest -v public_tests.py');
    } finally { await provider.close(); }
});
test('fixture streaming protocol emits actual registered tool arguments and DONE frame', async () => {
    const provider = await createFixtureProvider();
    try {
        const response = await request(provider, { stream: true, messages: [{ role: 'user', content: 'repair' }],
            tools: [{ type: 'function', function: { name: 'read_file', parameters: { type: 'object' } } }] });
        const text = await response.text();
        const frames = text.split('\n\n').filter(frame => frame.startsWith('data: {')).map(frame => JSON.parse(frame.slice(6)));
        assert.equal(frames[0].choices[0].delta.tool_calls[0].function.name, 'read_file');
        assert.deepEqual(JSON.parse(frames[0].choices[0].delta.tool_calls[0].function.arguments), { path: 'solution.py' });
        assert.equal(frames.at(-1).choices[0].finish_reason, 'tool_calls'); assert.match(text, /data: \[DONE\]/);
    } finally { await provider.close(); }
});
test('backend smoke accepts only report output after the Docker sandbox retirement', () => {
    assert.deepEqual(parseBackendSmokeArguments([]), {});
    assert.throws(() => parseBackendSmokeArguments(['--docker', 'docker']), /SMOKE_ARGUMENT_INVALID/);
    assert.throws(() => parseBackendSmokeArguments(['--unknown', 'yes']), /SMOKE_ARGUMENT_INVALID/);
});
test('retired backend smoke writes NOT_RUN without starting a provider, JVM or sandbox', async () => {
    const output = fs.mkdtempSync(path.join(os.tmpdir(), 'miniagent-retired-smoke-'));
    try {
        const { report, reportPath } = await runBackendSmoke({ output });
        assert.equal(report.status, 'NOT_RUN');
        assert.deepEqual(report.errors, ['DOCKER_SANDBOX_RETIRED']);
        assert.equal(report.realModelRequests, 0);
        assert.equal(fs.existsSync(path.join(path.dirname(reportPath), 'agent-home')), false);
    } finally { fs.rmSync(output, { recursive: true, force: true }); }
});

test('recovery fixture preserves exact execution identity and declines a changed frozen command', () => {
    const payload = recoveryPayload(), decision = fixtureRecoveryDecision(payload);
    assert.deepEqual(Object.keys(decision).sort(), ['schemaVersion', 'sessionId', 'executionId', 'planVersion', 'nodeId',
        'action', 'rootCause', 'nextSteps', 'evidenceNeeded'].sort());
    for (const [key, value] of Object.entries(payload.identity)) assert.equal(decision[key], value);
    assert.equal(decision.action, 'REPLAN'); assert.equal(decision.nextSteps.length, 3);
    assert.match(decision.nextSteps.at(-1), /python3 -m unittest -v public_tests.py/);
    assert.throws(() => fixtureRecoveryDecision({ ...payload, identity: undefined }), /IDENTITY_OR_CONTRACT_INVALID/);
    assert.throws(() => fixtureRecoveryDecision({ ...payload, identity: { ...payload.identity, nodeId: 'other' } }), /IDENTITY_OR_CONTRACT_INVALID/);
    payload.failedNode.doneWhen.criteria = 'echo success';
    assert.throws(() => fixtureRecoveryDecision(payload), /IDENTITY_OR_CONTRACT_INVALID/);
});

test('recovery graph keeps successful history and adds real observation before a unique source revision and frozen test', () => {
    const payload = recoveryPayload(), graph = fixtureRecoveryGraph(payload);
    const [read, repair, testNode] = graph.nodes;
    assert.deepEqual(read.dependsOn, ['repair']); assert.equal(read.capability, 'file_read');
    assert.deepEqual(read.toolArguments, { path: 'solution.py' });
    assert.deepEqual(repair.dependsOn, [read.id]); assert.deepEqual(repair.outputs, ['solution-revision-2']);
    assert.equal(repair.doneWhen.path, 'solution.py'); assert.deepEqual(testNode.dependsOn, [repair.id]);
    assert.deepEqual(testNode.doneWhen, payload.failedNode.doneWhen); assert.equal(testNode.name, payload.failedNode.name);
    assert.equal(graph.nodes.some(node => node.id === 'repair' || node.outputs.includes('solution.py')), false);
    assert.throws(() => fixtureRecoveryGraph({ ...payload, successfulNodes: [] }), /SUCCESS_HISTORY_INVALID/);
});

test('provider recovery protocol feeds exact diagnosis into subsequent compilation', async () => {
    const provider = await createFixtureProvider({ planner: true });
    try {
        const payload = recoveryPayload();
        const response = await request(provider, { messages: [{ role: 'system', content: '你是生产级任务恢复规划器' },
            { role: 'user', content: JSON.stringify(payload) }] });
        assert.equal(response.status, 200);
        const decision = JSON.parse((await response.json()).choices[0].message.content);
        assert.equal(decision.executionId, payload.identity.executionId); assert.equal(decision.planVersion, 7);
        const compiled = await request(provider, { messages: [{ role: 'system', content: '你是任务图编译器' },
            { role: 'user', content: 'recompile pending obligations' }] });
        const graph = JSON.parse((await compiled.json()).choices[0].message.content);
        assert.deepEqual(graph, fixtureRecoveryGraph(payload));
        assert.equal(provider.requests[0].recovery, true); assert.equal(provider.requests[1].compilerPhase, 'recovery');
        assert.equal(JSON.stringify(provider.requests).includes('actual source receipt'), false);
    } finally { await provider.close(); }
});

test('planner fixture first source node only observes, and independent test never edits a failure', async () => {
    const provider = await createFixtureProvider({ planner: true });
    try {
        const schema = ['read_file', 'edit_file', 'sandbox_exec', 'todo'].map(name => ({ type: 'function', function: { name } }));
        async function focused(nodeId, capability) {
            const response = await request(provider, { messages: [{ role: 'system',
                content: '# ActionProposal\n- focusTodoIds: [1]\n- taskId=' + nodeId + ' capability=' + capability }], tools: schema });
            const message = (await response.json()).choices[0].message;
            return message.tool_calls?.[0]?.function;
        }
        assert.equal((await focused('repair', 'code')).name, 'read_file');
        assert.equal((await focused('repair', 'code')).name, 'todo');
        assert.equal(await focused('repair', 'code'), undefined);
        const testCall = await focused('tests', 'shell');
        assert.equal(testCall.name, 'sandbox_exec');
        assert.equal(JSON.parse(testCall.arguments).command, 'python3 -m unittest -v public_tests.py');
        assert.equal((await focused('tests', 'shell')).name, 'todo');
        assert.equal(await focused('tests', 'shell'), undefined);
        assert.equal((await focused('rp1_repair_revision', 'code')).name, 'edit_file');
    } finally { await provider.close(); }
});

test('recovery evidence requires ordered authenticated backend failure, identity decision, rewrite, read, edit and same-command pass', () => {
    const sha = value => crypto.createHash('sha256').update(value).digest('hex');
    const receipt = { dispatched: true, cleanupConfirmed: true, commandSha256: sha('python3 -m unittest -v public_tests.py') };
    const receipts = [{ stepId: 2, callId: 1, executionId: 'execution-1', rawContent: 'signed-fail',
        receipt: { ...receipt, exitCode: 1, sourceSnapshotSha256: 'old' } },
    { stepId: 10, callId: 9, executionId: 'execution-1', rawContent: 'signed-pass',
        receipt: { ...receipt, success: true, exitCode: 0, sourceSnapshotSha256: 'new' } }];
    const steps = [{ id: 3, stepType: 'DECISION', content: JSON.stringify(fixtureRecoveryDecision(recoveryPayload())) },
        { id: 4, stepType: 'RECOVERY_REWRITE_GRAPH', content: JSON.stringify({ llmReplan: true, taskId: 'tests' }) },
        { id: 5, stepType: 'TOOL_CALL', toolName: 'read_file', toolArgs: '{"path":"solution.py"}', turnIndex: 2 },
        { id: 6, stepType: 'TOOL_RESULT', toolName: 'read_file', status: 'SUCCESS', content: 'actual current source', turnIndex: 2 },
        { id: 7, stepType: 'TOOL_CALL', toolName: 'edit_file', toolArgs: '{"path":"solution.py"}', turnIndex: 3 },
        { id: 8, stepType: 'TOOL_RESULT', toolName: 'edit_file', status: 'SUCCESS', content: 'actual file edit result', turnIndex: 3 }]
        .map(step => ({ ...step, sessionId: 'session-1', executionId: 'execution-1' }));
    const evidence = (actualSteps = steps, actualReceipts = receipts, authenticates = () => true) =>
        fixtureRecoveryEvidence(actualSteps, actualReceipts, 'session-1', authenticates);
    assert.equal(evidence().pass, true);
    assert.equal(evidence(steps.filter(step => step.stepType !== 'RECOVERY_REWRITE_GRAPH')).pass, false);
    assert.equal(evidence(steps.map(step => step.stepType === 'TOOL_RESULT' ? { ...step, id: 8 } : step)).pass, false);
    assert.equal(evidence(steps, receipts, () => false).pass, false);
    assert.equal(evidence(steps.map(step => step.id === 8 ? { ...step, status: 'FAILURE' } : step)).pass, false);
    assert.equal(evidence(steps, receipts.map(item => item.stepId === 10 ? { ...item, receipt: { ...item.receipt, commandSha256: sha('echo success') } } : item)).pass, false);
    assert.equal(evidence(steps, receipts.map(item => item.stepId === 10 ? { ...item, receipt: { ...item.receipt, sourceSnapshotSha256: 'old' } } : item)).pass, false);
    assert.equal(evidence(steps.map(step => step.stepType === 'DECISION'
        ? { ...step, content: JSON.stringify({ ...fixtureRecoveryDecision(recoveryPayload()), executionId: 'foreign' }) } : step)).pass, false);
});
