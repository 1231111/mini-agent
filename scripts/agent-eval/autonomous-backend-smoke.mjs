#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { digest, gitProvenance } from './quality-gate.mjs';
import { requireValue } from './autonomous-checkers.mjs';
import { PUBLIC_TEST_COMMAND } from './run-autonomous-acceptance.mjs';


const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const fixtureFix = `def solve(items):\n    result=[]\n    for a,b in sorted((min(a,b),max(a,b)) for a,b in items):\n        if not result or a > result[-1][1]: result.append([a,b])\n        else: result[-1][1]=max(result[-1][1],b)\n    return result\n`;
const fixtureBroken = 'def solve(items)\n    return []\n';
const fixtureCommand = PUBLIC_TEST_COMMAND;

export function fixtureRecoveryDecision(payload) {
    const identity = payload?.identity;
    requireValue(payload?.kind === 'UNTRUSTED_RECOVERY_DATA' && identity
        && ['sessionId', 'executionId', 'nodeId'].every(key => typeof identity[key] === 'string' && identity[key].length > 0)
        && Number.isSafeInteger(identity.planVersion) && identity.planVersion >= 0
        && payload.failedNode?.id === identity.nodeId
        && payload.failedNode?.doneWhen?.type === 'command_success'
        && payload.failedNode.doneWhen.criteria === fixtureCommand, 'FIXTURE_RECOVERY_IDENTITY_OR_CONTRACT_INVALID');
    return { schemaVersion: 1, ...Object.fromEntries(['sessionId', 'executionId', 'planVersion', 'nodeId'].map(key => [key, identity[key]])),
        action: 'REPLAN', rootCause: 'Synthetic fixture hypothesis: the existing source contains a syntax defect; verify by reading the actual source before editing.',
        nextSteps: ['Read the current solution.py and its actual receipt.', 'Edit only solution.py using a new revision output label.',
            'Run the same immutable command: ' + fixtureCommand], evidenceNeeded: ['Actual source read receipt', 'Signed failed and successful sandbox receipts'] };
}

export function fixtureRecoveryGraph(payload) {
    fixtureRecoveryDecision(payload);
    const graph = fixtureCompiler();
    const previous = payload.successfulNodes;
    requireValue(Array.isArray(previous) && previous.length === 1 && previous[0].id === 'repair'
        && previous[0].outputs?.includes('solution.py'), 'FIXTURE_SUCCESS_HISTORY_INVALID');
    graph.nodes = [
        { id: 'observe_source', name: 'Read the actual failed source', capability: 'file_read', dependsOn: ['repair'], inputs: ['solution.py'],
            outputs: ['source-observation'], priority: 100, toolHint: 'read_file', toolArguments: { path: 'solution.py' },
            doneWhen: { type: 'note_required', criteria: '', checks: [] } },
        { id: 'repair_revision', name: 'Repair solution.py after source observation', capability: 'code', dependsOn: ['observe_source'], inputs: ['source-observation'],
            outputs: ['solution-revision-2'], priority: 80, toolArguments: { path: 'solution.py' },
            doneWhen: { type: 'file_exists', path: 'solution.py', criteria: '', checks: [] } },
        { id: payload.failedNode.id, name: payload.failedNode.name, capability: 'shell', dependsOn: ['repair_revision'],
            inputs: ['solution.py', 'public_tests.py'], outputs: payload.failedNode.outputs ?? [], priority: 50,
            doneWhen: structuredClone(payload.failedNode.doneWhen) },
    ];
    return graph;
}

/** This proves backend wiring only: every required event must come from the actual trace. */
export function fixtureRecoveryEvidence(steps, receipts, sessionId, authenticates) {
    const ordered = [...steps].filter(step => step.sessionId === sessionId).sort((a, b) => a.id - b.id);
    const decode = value => { try { return JSON.parse(value ?? ''); } catch { return undefined; } };
    const failed = receipts.find(item => item.receipt.dispatched && item.receipt.exitCode !== 0 && item.receipt.cleanupConfirmed
        && item.receipt.commandSha256 === digest(fixtureCommand) && authenticates(item.rawContent));
    const decision = ordered.find(step => step.id > (failed?.stepId ?? Infinity) && step.stepType === 'DECISION'
        && decode(step.content)?.action === 'REPLAN' && decode(step.content)?.sessionId === sessionId
        && decode(step.content)?.executionId === failed?.executionId);
    const rewritten = ordered.find(step => step.id > (decision?.id ?? Infinity) && step.stepType === 'RECOVERY_REWRITE_GRAPH'
        && decode(step.content)?.llmReplan === true && decode(step.content)?.taskId === decode(decision?.content)?.nodeId);
    const read = ordered.find(step => step.id > (rewritten?.id ?? Infinity) && step.stepType === 'TOOL_CALL'
        && step.toolName === 'read_file' && decode(step.toolArgs)?.path === 'solution.py');
    const readResult = ordered.find(step => step.id > (read?.id ?? Infinity) && step.stepType === 'TOOL_RESULT' && step.status === 'SUCCESS'
        && step.toolName === 'read_file' && step.executionId === read?.executionId && step.turnIndex === read?.turnIndex);
    const edit = ordered.find(step => step.id > (readResult?.id ?? Infinity) && step.stepType === 'TOOL_CALL'
        && ['edit_file', 'write_file'].includes(step.toolName) && decode(step.toolArgs)?.path === 'solution.py');
    const editResult = ordered.find(step => step.id > (edit?.id ?? Infinity) && step.stepType === 'TOOL_RESULT' && step.status === 'SUCCESS'
        && step.toolName === edit?.toolName && step.executionId === edit?.executionId && step.turnIndex === edit?.turnIndex);
    const passed = receipts.find(item => item.callId > (editResult?.id ?? Infinity) && item.receipt.success && item.receipt.exitCode === 0
        && item.receipt.cleanupConfirmed && item.receipt.commandSha256 === digest(fixtureCommand)
        && item.receipt.sourceSnapshotSha256 !== failed?.receipt.sourceSnapshotSha256 && authenticates(item.rawContent));
    return { pass: Boolean(failed && decision && rewritten && readResult && editResult && passed),
        failedReceiptStepId: failed?.stepId ?? null, decisionStepId: decision?.id ?? null, rewriteStepId: rewritten?.id ?? null,
        readStepId: read?.id ?? null, readResultStepId: readResult?.id ?? null, editStepId: edit?.id ?? null, editResultStepId: editResult?.id ?? null,
        passedReceiptStepId: passed?.stepId ?? null, commandSha256: digest(fixtureCommand), syntheticProvider: true };
}

export function parseBackendSmokeArguments(args) {
    const options = {};
    for (let i = 0; i < args.length; i++) {
        const key = args[i].slice(2);
        requireValue(args[i].startsWith('--') && options[key] === undefined, 'SMOKE_ARGUMENT_INVALID');
        if (['api-only', 'planner-fixture'].includes(key)) { options[key] = true; continue; }
        requireValue(['output'].includes(key)
            && args[i + 1] && !args[i + 1].startsWith('--'), 'SMOKE_ARGUMENT_INVALID');
        options[key] = args[++i];
    }
    return options;
}

function contentText(value) {
    if (typeof value === 'string') return value;
    return Array.isArray(value) ? value.filter(item => item.type === 'text').map(item => item.text ?? '').join('\n') : '';
}

function fixtureCompiler() {
    return { taskType: '代码修复', objective: '修复 solution.py 并通过 ' + fixtureCommand, constraints: [],
        successCriteria: ['solution.py', fixtureCommand],
        intent: { objective: '修复 solution.py 并通过 ' + fixtureCommand,
            deliverables: [{ name: '修复源码', type: 'file', path: 'solution.py', required: true }],
            inputs: [{ name: 'original-source', source: 'workspace/solution.py', required: true },
                { name: 'public_tests.py', source: 'workspace', required: true }],
            constraints: [], exclusions: [], acceptanceCriteria: [], needsClarification: false, clarificationQuestion: '' },
        entities: {}, nodes: [
            { id: 'repair', name: '修复 solution.py', capability: 'code', dependsOn: [], inputs: ['original-source'], outputs: ['solution.py'],
                priority: 100, doneWhen: { type: 'file_exists', path: 'solution.py', criteria: '', checks: [] } },
            { id: 'tests', name: 'solution.py 的独立回归测试', capability: 'shell', dependsOn: ['repair'], inputs: ['solution.py', 'public_tests.py'], outputs: [],
                priority: 50, doneWhen: { type: 'command_success', criteria: fixtureCommand, checks: [] } },
        ] };
}

/** Explicit synthetic provider; no actual model, provider keys, network calls or claim of intelligence. */
export async function createFixtureProvider({ planner = false, model = 'fixture-autonomous-smoke' } = {}) {
    const key = 'fixture-' + crypto.randomBytes(24).toString('hex');
    const requests = [], actions = [], nodeActions = new Map(); let failure, recoveryPayload;
    const server = http.createServer(async (request, response) => {
        try {
            requireValue(request.method === 'POST' && /^\/(v1\/)?chat\/completions$/.test(request.url), 'FIXTURE_ROUTE_REJECTED');
            requireValue(request.headers.authorization === `Bearer ${key}`, 'FIXTURE_AUTH_REJECTED');
            const chunks = []; let bytes = 0;
            for await (const chunk of request) { bytes += chunk.length; requireValue(bytes <= 4 * 1024 * 1024, 'FIXTURE_REQUEST_TOO_LARGE'); chunks.push(chunk); }
            const body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
            requireValue(body.model === model && Array.isArray(body.messages), 'FIXTURE_MODEL_REJECTED');
            const messages = body.messages, system = messages.filter(item => item.role === 'system').map(item => contentText(item.content)).join('\n');
            const tools = (body.tools ?? []).map(item => item.function?.name).filter(Boolean);
            const lastUser = [...messages].reverse().find(item => item.role === 'user');
            const userText = contentText(lastUser?.content);
            let content, toolCall, compilerPhase, recovery = false;
            if (/你是执行策略路由器/.test(system)) {
                content = JSON.stringify({ route: planner ? 'dag' : 'direct', reason: '机械 fixture 接口验证', taskBoundary: 'NEW', dagAction: 'PLAN',
                    artifactDelivery: { requested: true, evidence: 'solution.py' } });
            } else if (/你是任务图编译器/.test(system)) {
                compilerPhase = recoveryPayload ? 'recovery' : 'initial';
                content = JSON.stringify(recoveryPayload ? fixtureRecoveryGraph(recoveryPayload) : fixtureCompiler());
            } else if (/你是生产级任务恢复规划器/.test(system)) {
                requireValue(planner, 'FIXTURE_RECOVERY_MODE_REQUIRED');
                const payload = JSON.parse(userText);
                content = JSON.stringify(fixtureRecoveryDecision(payload)); recoveryPayload = structuredClone(payload); recovery = true;
            }
            else if (/你是独立的生产代码审查员/.test(system)) content = JSON.stringify({ decision: 'PASS', findings: [] });
            else if (/你是严格的任务验收裁判/.test(system)) {
                let payload; try { payload = JSON.parse(userText); } catch { /* explicit failure below */ }
                const criterionId = payload?.criterionId ?? /"criterionId"\s*:\s*"([^"]+)"/.exec(userText)?.[1];
                requireValue(typeof criterionId === 'string', 'FIXTURE_CRITERION_NOT_FOUND');
                content = JSON.stringify({ schemaVersion: 1, criterionId, verdict: 'PASS', kind: 'NONE', reason: 'synthetic fixture protocol only', missingEvidence: [], nextAction: 'NONE' });
            } else if (tools.length) {
                const focus = [...system.matchAll(/taskId=(\S+)\s+capability=(\S+)/g)].at(-1);
                if (planner && focus) {
                    const nodeId = focus[1], capability = focus[2], stage = nodeActions.get(nodeId) ?? 0;
                    const operation = capability === 'shell' ? { name: 'sandbox_exec', arguments: { command: fixtureCommand, timeout: 15 } }
                        : /repair_revision$/.test(nodeId) ? { name: 'edit_file', arguments: { path: 'solution.py', oldString: fixtureBroken, newString: fixtureFix } }
                            : { name: 'read_file', arguments: { path: 'solution.py' } };
                    if (stage === 0) {
                        requireValue(tools.includes(operation.name), 'FIXTURE_FOCUSED_TOOL_UNAVAILABLE');
                        nodeActions.set(nodeId, 1); toolCall = operation;
                    } else if (stage === 1 && tools.includes('todo')) {
                        nodeActions.set(nodeId, 2);
                        const todoId = Number(/focusTodoIds:\s*\[(\d+)/.exec(system)?.[1]);
                        requireValue(Number.isSafeInteger(todoId) && todoId > 0, 'FIXTURE_FOCUS_TODO_MISSING');
                        toolCall = { name: 'todo', arguments: { action: 'submit', id: todoId,
                            evidence: capability === 'shell' ? 'Actual sandbox receipt for ' + fixtureCommand : 'Actual tool receipt for solution.py' } };
                    } else content = 'Synthetic fixture node returned actual tool evidence; scheduler must independently validate it.';
                } else {
                // Choose only predeclared calls which are present in this actual request's schema.
                const finishedCalls = messages.flatMap(message => message.role === 'assistant' ? message.tool_calls ?? [] : []).map(call => call.function?.name);
                const has = name => tools.includes(name);
                const sandboxResults = messages.filter(message => message.role === 'tool' && /SANDBOX_EXECUTION/.test(contentText(message.content)));
                const alreadyEdited = finishedCalls.includes('edit_file');
                if (!has('sandbox_exec') && has('capability_discover')) toolCall = { name: 'capability_discover', arguments: { capability: 'code' } };
                else if (!finishedCalls.includes('read_file') && has('read_file')) toolCall = { name: 'read_file', arguments: { path: 'solution.py' } };
                else if (!sandboxResults.length && !actions.includes('sandbox-failed') && has('sandbox_exec')) {
                    actions.push('sandbox-failed'); toolCall = { name: 'sandbox_exec', arguments: { command: 'python3 -m unittest -v public_tests.py', timeout: 15 } };
                } else if (!alreadyEdited && !actions.includes('edited') && has('edit_file')) {
                    actions.push('edited'); toolCall = { name: 'edit_file', arguments: { path: 'solution.py', oldString: fixtureBroken, newString: fixtureFix } };
                } else if (has('sandbox_exec') && !sandboxResults.some(message => {
                    try { return JSON.parse(contentText(message.content)).success === true; } catch { return false; }
                })) {
                    if (!actions.includes('sandbox-passed')) actions.push('sandbox-passed');
                    toolCall = { name: 'sandbox_exec', arguments: { command: 'python3 -m unittest -v public_tests.py', timeout: 15 } };
                } else content = '机械 fixture 已执行指定修复和测试；solution.py。';
                if (toolCall) requireValue(has(toolCall.name), 'FIXTURE_TOOL_NOT_IN_SCHEMA');
                }
            } else content = '机械 fixture 最终回复：solution.py 已交付。';
            requests.push({ sequence: requests.length + 1, stream: body.stream === true, model: body.model,
                toolNames: tools, responseTool: toolCall?.name ?? null, compiler: /你是任务图编译器/.test(system),
                router: /你是执行策略路由器/.test(system), recovery, compilerPhase: compilerPhase ?? null,
                requestSha256: digest(Buffer.concat(chunks)) });
            const id = 'fixture-' + crypto.randomBytes(8).toString('hex'), created = Math.floor(Date.now() / 1000);
            const call = toolCall ? { id: 'call_' + crypto.randomBytes(8).toString('hex'), type: 'function',
                function: { name: toolCall.name, arguments: JSON.stringify(toolCall.arguments) } } : undefined;
            if (body.stream) {
                response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache', Connection: 'close' });
                const frame = delta => response.write('data: ' + JSON.stringify({ id, object: 'chat.completion.chunk', created, model,
                    choices: [{ index: 0, delta, finish_reason: null }] }) + '\n\n');
                frame({ role: 'assistant', ...(call ? { tool_calls: [{ index: 0, ...call }] } : { content }) });
                response.write('data: ' + JSON.stringify({ id, object: 'chat.completion.chunk', created, model,
                    choices: [{ index: 0, delta: {}, finish_reason: call ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 100, completion_tokens: 30, total_tokens: 130 } }) + '\n\n');
                response.end('data: [DONE]\n\n');
            } else {
                response.writeHead(200, { 'Content-Type': 'application/json' });
                response.end(JSON.stringify({ id, object: 'chat.completion', created, model, choices: [{ index: 0,
                    message: { role: 'assistant', content: call ? null : content, ...(call ? { tool_calls: [call] } : {}) },
                    finish_reason: call ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 100, completion_tokens: 30, total_tokens: 130 } }));
            }
        } catch (error) {
            failure = /^[A-Z0-9_]+$/.test(error?.message) ? error.message : 'FIXTURE_PROVIDER_FAILED';
            response.writeHead(400, { 'Content-Type': 'application/json' }); response.end(JSON.stringify({ error: { message: failure, type: 'fixture_error' } }));
        }
    });
    await new Promise((resolve, reject) => { server.once('error', reject); server.listen(0, '127.0.0.1', resolve); });
    return { baseUrl: `http://127.0.0.1:${server.address().port}/v1`, apiKey: key, modelId: model, requests,
        get failure() { return failure; },
        async close() { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); } };
}

export async function runBackendSmoke(options = {}) {
    const output = path.resolve(options.output ?? path.join(repository, '.verify', '_autonomous-backend-smoke'));
    fs.mkdirSync(output, { recursive: true });
    const directory = fs.mkdtempSync(path.join(output, 'vm-unavailable-'));
    fs.writeFileSync(path.join(directory, '.gitignore'), '*\n');
    const report = { schemaVersion: 1, mode: 'local-vm-unavailable', status: 'NOT_RUN', releaseEligible: false,
        realModelRequests: 0, checks: [], errors: ['LOCAL_VM_BACKEND_UNAVAILABLE'],
        provenance: { git: gitProvenance(repository), smokeSha256: digest(fs.readFileSync(fileURLToPath(import.meta.url))) } };
    report.completedAt = new Date().toISOString();
    const reportPath = path.join(directory, 'report.json');
    fs.writeFileSync(reportPath, JSON.stringify(report, null, 2), { mode: 0o600 });
    return { report, reportPath };
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    try {
        const { report, reportPath } = await runBackendSmoke(parseBackendSmokeArguments(process.argv.slice(2)));
        console.log(`AUTONOMOUS_BACKEND_SMOKE ${report.status} checks=${report.checks.length} mode=local-vm-unavailable releaseEligible=false`);
        console.log(`REPORT=${reportPath}`); process.exitCode = report.status === 'NOT_RUN' ? 2 : report.status === 'PASS' ? 0 : 1;
    } catch (error) { console.error(/^[A-Z0-9_]+$/.test(error?.message) ? error.message : 'BACKEND_SMOKE_PREFLIGHT_FAILED'); process.exitCode = 2; }
}
