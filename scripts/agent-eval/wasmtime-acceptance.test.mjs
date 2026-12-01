import assert from 'node:assert/strict';
import test from 'node:test';
import { acceptancePrompt, assessWasmtimeTrace, createMeteredModelProxy, EXPECTED, FROZEN_HARNESS, INITIAL_CANDIDATE,
  finalizeAcceptanceReport, parseAcceptanceTaskEvents, parseArguments, readMimoConfiguration, summarizePlannerDiagnostics } from './run-wasmtime-acceptance.mjs';

const CONFIG = { key: 'fixture-secret-do-not-log', baseUrl: 'https://token-plan-cn.xiaomimimo.com/v1', model: 'mimo-v2.6-pro' };

test('only fixed top-level MiMo scalars are selected and explicit evaluation settings avoid the personal config file', () => {
  const selected = readMimoConfiguration({}, 'fixture', () => Buffer.from("UNRELATED_API_KEY: 'do-not-select'\nMIMO_API_KEY: 'fixture-mimo-key'\n"));
  assert.equal(selected.key, 'fixture-mimo-key');
  assert.equal(selected.model, 'mimo-v2.6-pro');
  const explicit = readMimoConfiguration({ MINI_AGENT_EVAL_MODEL_API_KEY: CONFIG.key,
    MINI_AGENT_EVAL_MODEL_BASE_URL: CONFIG.baseUrl, MINI_AGENT_EVAL_MODEL: CONFIG.model }, 'never-read',
  () => assert.fail('explicit model configuration must not read personal settings'));
  assert.equal(explicit.source, 'explicit-evaluation-environment');
  assert.ok(!JSON.stringify(selected).includes('do-not-select'));
});

test('credentials cannot be redirected to another provider, plain HTTP or a URL with embedded credentials', () => {
  for (const endpoint of ['https://evil.example/v1', 'http://xiaomimimo.com/v1',
    'https://user:password@xiaomimimo.com/v1', 'https://xiaomimimo.com.evil.example/v1']) {
    assert.throws(() => readMimoConfiguration({ MINI_AGENT_EVAL_MODEL_API_KEY: CONFIG.key,
      MINI_AGENT_EVAL_MODEL_BASE_URL: endpoint, MINI_AGENT_EVAL_MODEL: CONFIG.model }, 'never-read'), /WASI_MODEL_ENDPOINT_INVALID/);
  }
  assert.throws(() => readMimoConfiguration({}, 'fixture', () => Buffer.from("MIMO_API_KEY: abcdefgh\nMIMO_API_KEY: ijklmnop\n")),
    /WASI_MODEL_CONFIG_DUPLICATE/);
});

const providerResponse = (content, usage = { prompt_tokens: 20, completion_tokens: 10, total_tokens: 30 }) =>
  new Response(JSON.stringify({ id: 'fixture', model: CONFIG.model, choices: [{ index: 0,
    message: { role: 'assistant', content }, finish_reason: 'stop' }], usage }), { headers: { 'content-type': 'application/json' } });

async function proxyRequest(proxy, body = {}) {
  return fetch(proxy.baseUrl + '/chat/completions', { method: 'POST',
    headers: { authorization: `Bearer ${proxy.dummyKey}`, 'content-type': 'application/json' },
    body: JSON.stringify({ model: CONFIG.model, messages: [{ role: 'user', content: 'fixture' }], ...body }) });
}

test('proxy injects only its upstream credential, caps output, records provider usage and forwards streamed tool calls', async () => {
  let observed;
  const proxy = await createMeteredModelProxy(CONFIG, { fetchImpl: async (url, options) => {
    observed = { url, options, body: JSON.parse(options.body) }; return providerResponse('fixture result');
  } });
  try {
    const response = await proxyRequest(proxy, { max_tokens: 999999, stream: true });
    const text = await response.text();
    assert.equal(response.status, 200); assert.match(text, /data: \[DONE\]/);
    assert.equal(observed.options.headers.authorization, `Bearer ${CONFIG.key}`);
    assert.equal(observed.body.max_tokens, 2048); assert.equal(observed.body.stream, false);
    assert.deepEqual(observed.body.thinking, { type: 'disabled' });
    assert.equal(proxy.meter.upstreamRequests, 1); assert.equal(proxy.meter.observedTokens, 30);
    assert.ok(!JSON.stringify(proxy.meter).includes(CONFIG.key));
    assert.equal(proxy.meter.costBudgetVerified, false);
  } finally { await proxy.close(); }
});

test('proxy enforces total request count before starting an additional paid request', async () => {
  let called = 0;
  const proxy = await createMeteredModelProxy(CONFIG, { maxRequests: 1,
    fetchImpl: async () => { called++; return providerResponse('fixture'); } });
  try {
    assert.equal((await proxyRequest(proxy)).status, 200);
    assert.equal((await proxyRequest(proxy)).status, 429); assert.equal(called, 1);
    assert.deepEqual(proxy.meter.rejectionReasons, { WASI_MODEL_BUDGET_EXHAUSTED: 1 });
  } finally { await proxy.close(); }
});

test('live recovery budget leaves bounded calls for diagnosis and correction after maximum plan retries', async () => {
  const proxy = await createMeteredModelProxy(CONFIG);
  try { assert.equal(proxy.meter.maxRequests, 12); }
  finally { await proxy.close(); }
  await assert.rejects(createMeteredModelProxy(CONFIG, { maxRequests: 13 }), /WASI_MODEL_BUDGET_INVALID/);
});

test('stream outcome retains fixed runtime reason codes without persisting answer text', () => {
  const stream = [
    'event: token\ndata: secret answer text\n\n',
    'event: task_outcome\ndata: {"status":"FAILURE","reason":"PLAN_VALIDATION_FAILED","executionId":"exec-123","taskId":42}\n\n',
    'event: error\ndata: private error body\n\n'
  ].join('');
  const result = parseAcceptanceTaskEvents(stream);
  assert.equal(result.status, 'ERROR');
  assert.equal(result.reasonCode, 'STREAM_FAILED');
  assert.deepEqual(result.outcome, { status: 'FAILURE', reasonCode: 'PLAN_VALIDATION_FAILED' });
  assert.equal(result.answer, 'secret answer text'); // Used transiently by the independent result check.
  assert.ok(!JSON.stringify(result.outcome).includes('secret answer text'));
  assert.ok(!JSON.stringify(result.outcome).includes('private error body'));
  const malformed = parseAcceptanceTaskEvents('event: task_outcome\ndata: {"status":"DROP_TABLE","reason":"secret user text"}\n\n');
  assert.deepEqual(malformed.outcome, { status: 'UNRECOGNIZED_RUNTIME_STATUS', reasonCode: 'UNRECOGNIZED_RUNTIME_REASON' });
  const unavailable = parseAcceptanceTaskEvents('event: task_outcome\ndata: {"status":"WAITING","reason":"ACCEPTANCE_JUDGE_UNAVAILABLE","executionId":"exec-123"}\n\nevent: end\ndata: retry later\n\n');
  assert.equal(unavailable.status, 'WAITING');
  assert.equal(unavailable.outcome.reasonCode, 'ACCEPTANCE_JUDGE_UNAVAILABLE');
});

test('planner failure report keeps bounded validation structure but strips user/model text', () => {
  const secret = 'private user phrase do-not-report';
  const steps = [
    { id: 1, stepType: 'GOAL_COMPILED', status: 'FAILURE', content: JSON.stringify({ nodes: 0, accepted: false,
      source: 'VALIDATION_ERROR', reason: 'PLAN_VALIDATION_FAILED', validatorDiagnostic:
        `PLAN_VALIDATION_FAILED: retries=1/4; initial=errors=[[GOAL_GRAPH_MISMATCH]: ${secret}], warnings=[]; finalReplan=errors=[[UNPRODUCED_INPUTS]: ${secret}], warnings=[]` }) },
    { id: 2, stepType: 'RECOVERY_REWRITE_GRAPH', status: 'SUCCESS', content: JSON.stringify({ kind: 'EVAL_FAILED',
      reason: secret, llmReplan: true, generation: 2 }) },
    { id: 3, stepType: 'DECISION', status: 'SUCCESS', content: secret }
  ];
  const summary = summarizePlannerDiagnostics(steps);
  assert.equal(summary.length, 2);
  assert.equal(summary[0].reasonCode, 'PLAN_VALIDATION_FAILED');
  assert.deepEqual(summary[0].validatorCodes, ['GOAL_GRAPH_MISMATCH', 'UNPRODUCED_INPUTS']);
  assert.equal(summary[0].correctionAttempts, 1);
  assert.equal(summary[0].correctionLimit, 4);
  assert.deepEqual(summary[0].validationStages.initial.errorTypes, ['GOAL_GRAPH_MISMATCH']);
  assert.deepEqual(summary[0].validationStages.final.errorTypes, ['UNPRODUCED_INPUTS']);
  assert.equal(summary[1].failureKind, 'EVAL_FAILED');
  assert.equal(summary[1].generation, 2);
  assert.ok(!JSON.stringify(summary).includes(secret));
  assert.ok(!JSON.stringify(summary).includes('DECISION'));
});

test('unknown, negative, inconsistent usage and observed token overflow fail closed and refuse later requests', async () => {
  for (const usage of [null, { prompt_tokens: -1, completion_tokens: 10, total_tokens: 9 },
    { prompt_tokens: 20, completion_tokens: -1, total_tokens: 19 },
    { prompt_tokens: 20, completion_tokens: 10, total_tokens: 10 },
    { prompt_tokens: 121000, completion_tokens: 1, total_tokens: 121001 }]) {
    let calls = 0;
    const proxy = await createMeteredModelProxy(CONFIG, { fetchImpl: async () => { calls++; return providerResponse('fixture', usage); } });
    try {
      assert.notEqual((await proxyRequest(proxy)).status, 200);
      assert.equal((await proxyRequest(proxy)).status, 429); assert.equal(calls, 1); assert.equal(proxy.meter.blocked, true);
    } finally { await proxy.close(); }
  }
});

test('upstream failures without reliable usage block all later paid requests without leaking provider data', async () => {
  const upstreamFailures = [
    async () => { throw new Error('private provider network error ' + CONFIG.key); },
    async () => { const error = new Error('private timeout'); error.name = 'AbortError'; throw error; },
    async () => new Response('private provider error ' + CONFIG.key, { status: 503 }),
    async () => new Response('{broken JSON with secret ' + CONFIG.key),
    async () => new Response(new ReadableStream({ start(controller) { controller.error(new Error('private stream error')); } }))
  ];
  for (const failure of upstreamFailures) {
    let calls = 0;
    const proxy = await createMeteredModelProxy(CONFIG, { fetchImpl: async (...args) => { calls++; return failure(...args); } });
    try {
      const first = await proxyRequest(proxy);
      assert.equal(first.status, 502);
      const body = await first.text();
      assert.ok(!body.includes(CONFIG.key));
      assert.ok(!body.includes('private'));
      assert.equal(proxy.meter.upstreamRequests, 1);
      assert.equal(proxy.meter.providerUsageComplete, false);
      assert.equal(proxy.meter.blocked, true);
      assert.equal((await proxyRequest(proxy)).status, 429);
      assert.equal(calls, 1);
      assert.ok(!JSON.stringify(proxy.meter).includes(CONFIG.key));
    } finally { await proxy.close(); }
  }
});

test('local pre-dispatch rejection does not falsely mark provider usage incomplete', async () => {
  let calls = 0;
  const proxy = await createMeteredModelProxy(CONFIG, { fetchImpl: async () => { calls++; return providerResponse('ok'); } });
  try {
    assert.equal((await proxyRequest(proxy, { model: 'wrong-model' })).status, 502);
    assert.equal(proxy.meter.upstreamRequests, 0);
    assert.equal(proxy.meter.providerUsageComplete, true);
    assert.equal(proxy.meter.blocked, false);
    assert.equal((await proxyRequest(proxy)).status, 200);
    assert.equal(calls, 1);
  } finally { await proxy.close(); }
});

function deferred() {
  let resolve, reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}

const consumeProxyResponse = response => response.text().then(body => ({ status: response.status, body }));

test('settle closes admission while waiting for an already dispatched response to be fully metered', { timeout: 5000 }, async () => {
  const started = deferred(), upstream = deferred();
  let calls = 0, settled = false;
  const proxy = await createMeteredModelProxy(CONFIG, { fetchImpl: async () => {
    calls++; started.resolve(); return upstream.promise;
  } });
  const first = proxyRequest(proxy).then(consumeProxyResponse);
  try {
    await started.promise;
    assert.equal(proxy.meter.inFlightRequests, 1);
    assert.equal(proxy.meter.responses.length, 0);
    const settling = proxy.settle({ timeoutMs: 2000 }).then(() => { settled = true; });
    await Promise.resolve();
    assert.equal(settled, false);
    const denied = await proxyRequest(proxy);
    const body = await denied.text();
    assert.equal(denied.status, 503);
    assert.equal(JSON.parse(body).error.message, 'WASI_PROXY_CLOSING');
    assert.ok(!body.includes(CONFIG.key));
    assert.equal(calls, 1);
    assert.equal(proxy.meter.upstreamRequests, 1);
    assert.equal(proxy.meter.providerUsageComplete, true);
    assert.equal(proxy.meter.blocked, false);
    assert.deepEqual(proxy.meter.rejectionReasons, { WASI_PROXY_CLOSING: 1 });
    upstream.resolve(providerResponse('settled response'));
    const [reply] = await Promise.all([first, settling]);
    assert.equal(reply.status, 200);
    assert.equal(settled, true);
    assert.equal(proxy.meter.inFlightRequests, 0);
    assert.equal(proxy.meter.responses.length, 1);
    assert.equal(proxy.meter.observedTokens, 30);
    assert.equal(proxy.meter.providerUsageComplete, true);
    assert.equal(proxy.meter.blocked, false);
  } finally {
    upstream.resolve(providerResponse('cleanup'));
    await proxy.close(); await first.catch(() => {});
  }
});

test('close drains a dispatched response instead of aborting its still recoverable usage', { timeout: 5000 }, async () => {
  const started = deferred(), upstream = deferred();
  let signal, closed = false;
  const proxy = await createMeteredModelProxy(CONFIG, { fetchImpl: async (_url, options) => {
    signal = options.signal; started.resolve(); return upstream.promise;
  } });
  // Closing the local HTTP connection may race delivery after usage is safely
  // recorded; the provider request and its complete accounting must survive.
  const first = proxyRequest(proxy).then(consumeProxyResponse).catch(() => null);
  try {
    await started.promise;
    const closing = proxy.close().then(() => { closed = true; });
    await Promise.resolve();
    assert.equal(closed, false);
    assert.equal(signal.aborted, false);
    upstream.resolve(providerResponse('drained during close'));
    await first; await closing;
    assert.equal(signal.aborted, false);
    assert.equal(proxy.meter.providerUsageComplete, true);
    assert.equal(proxy.meter.blocked, false);
    assert.equal(proxy.meter.inFlightRequests, 0);
    assert.equal(proxy.meter.upstreamRequests, proxy.meter.responses.length);
    assert.equal(proxy.meter.observedTokens, 30);
  } finally {
    upstream.resolve(providerResponse('cleanup'));
    await proxy.close(); await first.catch(() => {});
  }
});

test('settle timeout aborts unknown usage and cleanup cannot leave a passing report', { timeout: 5000 }, async () => {
  const started = deferred();
  let signal;
  const proxy = await createMeteredModelProxy(CONFIG, { fetchImpl: async (_url, options) => {
    signal = options.signal; started.resolve();
    return new Promise((_resolve, reject) => signal.addEventListener('abort',
      () => reject(new Error('private aborted provider request ' + CONFIG.key)), { once: true }));
  } });
  const first = proxyRequest(proxy).then(consumeProxyResponse).catch(() => null);
  try {
    await started.promise;
    await proxy.settle({ timeoutMs: 20 });
    await first;
    await proxy.close();
    assert.equal(signal.aborted, true);
    assert.equal(proxy.meter.providerUsageComplete, false);
    assert.equal(proxy.meter.blocked, true);
    assert.equal(proxy.meter.upstreamRequests, 1);
    assert.equal(proxy.meter.responses.length, 0);
    assert.equal(proxy.meter.inFlightRequests, 0);
    assert.ok(!JSON.stringify(proxy.meter).includes(CONFIG.key));
    const report = finalizedFixture();
    report.modelUsage = { ...proxy.meter };
    finalizeAcceptanceReport(report);
    assert.equal(report.status, 'FAIL');
    assert.equal(report.failureCode, 'WASI_MODEL_USAGE_INCOMPLETE');
  } finally { await proxy.close(); await first; }
});

function finalizedFixture() {
  return { status: 'PASS', checks: { pass: true, businessPass: true, independentResultPass: true, answerPass: true,
    initialFailure: true, harnessUnchanged: true, candidateChanged: true, successfulRetry: true, graphReplanEvents: 1 },
  taskStatus: 'DONE', taskTerminal: true, taskOutcome: { status: 'SUCCESS' },
  modelUsage: { providerUsageComplete: true, blocked: false, inFlightRequests: 0, upstreamRequests: 1,
    observedTokens: 30, responses: [{ promptTokens: 20, completionTokens: 10, finishReason: 'stop' }] },
  processExited: true, sourceUnchanged: true, jarUnchanged: true };
}

test('final report is recomputed after cleanup and late incomplete usage revokes an earlier PASS', () => {
  const report = finalizedFixture();
  report.modelUsage.upstreamRequests = 2;
  report.modelUsage.providerUsageComplete = false;
  assert.equal(finalizeAcceptanceReport(report), report);
  assert.equal(report.status, 'FAIL');
  assert.equal(report.failureCode, 'WASI_MODEL_USAGE_INCOMPLETE');
  const existingFailure = finalizedFixture();
  existingFailure.failureCode = 'WASI_BACKEND_CLEANUP_FAILED';
  existingFailure.modelUsage.providerUsageComplete = false;
  finalizeAcceptanceReport(existingFailure);
  assert.equal(existingFailure.status, 'FAIL');
  assert.equal(existingFailure.failureCode, 'WASI_BACKEND_CLEANUP_FAILED');
});

test('final report rejects absent, unsettled, mismatched or blocked usage even after business checks pass', () => {
  const changes = [
    report => { delete report.modelUsage; },
    report => { report.modelUsage.upstreamRequests = 0; report.modelUsage.responses = []; },
    report => { report.modelUsage.upstreamRequests = 2; },
    report => { report.modelUsage.responses = []; },
    report => { report.modelUsage.inFlightRequests = 1; },
    report => { report.modelUsage.providerUsageComplete = false; },
    report => { report.modelUsage.blocked = true; }
  ];
  for (const change of changes) {
    const report = finalizedFixture(); change(report);
    finalizeAcceptanceReport(report);
    assert.equal(report.status, 'FAIL');
    assert.equal(report.failureCode, 'WASI_MODEL_USAGE_INCOMPLETE');
  }
});

test('final report requires true task completion, business checks and every cleanup provenance check', () => {
  const changes = [
    report => { report.checks.pass = false; },
    report => { report.taskStatus = 'WAITING'; },
    report => { report.taskTerminal = false; },
    report => { report.taskOutcome.status = 'FAILURE'; },
    report => { delete report.taskOutcome; },
    report => { report.processExited = false; },
    report => { report.sourceUnchanged = false; },
    report => { report.jarUnchanged = false; }
  ];
  for (const change of changes) {
    const report = finalizedFixture(); change(report);
    assert.equal(finalizeAcceptanceReport(report).status, 'FAIL');
  }
  const accepted = finalizedFixture();
  assert.equal(finalizeAcceptanceReport(accepted), accepted);
  assert.equal(accepted.status, 'PASS');
  assert.equal(accepted.failureCode, undefined);
});

function trace() {
  const executionId = 'execution-1', repaired = INITIAL_CANDIDATE.replace('result = 0', 'result = 1');
  const row = (id, stepType, extra = {}) => ({ id, executionId, stepType, ...extra });
  const first = { command: FROZEN_HARNESS, candidate: INITIAL_CANDIDATE }, next = { command: FROZEN_HARNESS, candidate: repaired };
  return [row(1, 'TOOL_CALL', { toolName: 'sandbox_exec', turnIndex: 0, toolArgs: JSON.stringify(first) }),
    row(2, 'TOOL_ERROR', { toolName: 'sandbox_exec', turnIndex: 0, content: JSON.stringify({ success: false,
      exit_code: 1, output: 'AssertionError: PRODUCT_ASSERTION_FAILED', output_truncated: false }) }),
    row(3, 'THINKING'), row(4, 'RECOVERY_REWRITE_GRAPH'),
    row(5, 'TOOL_CALL', { toolName: 'sandbox_exec', turnIndex: 1, toolArgs: JSON.stringify(next) }),
    row(6, 'TOOL_RESULT', { toolName: 'sandbox_exec', turnIndex: 1, content: JSON.stringify({ success: true,
      exit_code: 0, output: JSON.stringify([1, 0, -2, 7, -120]), output_truncated: false }) })];
}
const result = { status: 'DONE', terminal: true, answer: '实际乘积为 -120。' };

test('host arithmetic verifies real failure, changed candidate, frozen harness, replan and later exact output', () => {
  const observed = assessWasmtimeTrace(trace(), 'execution-1', result);
  assert.equal(observed.pass, true); assert.equal(observed.graphReplanEvents, 1);
  assert.equal(observed.initialFailure, true); assert.equal(observed.candidateChanged, true);
  assert.equal(observed.successfulRetry, true); assert.equal(observed.harnessUnchanged, true);
  assert.equal(observed.sandboxAttempts, 2); assert.equal(observed.businessPass, true);
  assert.equal(observed.harnessDigests[0], observed.harnessDigests[1]);
  assert.notEqual(observed.candidateDigests[0], observed.candidateDigests[1]);
  assert.ok(!JSON.stringify(observed).includes(INITIAL_CANDIDATE));
});

test('initial candidate tolerates only the optional final code-fence line feed', () => {
  const rows = trace();
  rows[0].toolArgs = JSON.stringify({ command: FROZEN_HARNESS, candidate: INITIAL_CANDIDATE + '\n' });
  assert.equal(assessWasmtimeTrace(rows, 'execution-1', result).initialFailure, true);
  rows[0].toolArgs = JSON.stringify({ command: FROZEN_HARNESS, candidate: INITIAL_CANDIDATE + '\n# changed' });
  assert.equal(assessWasmtimeTrace(rows, 'execution-1', result).initialFailure, false);
  rows[0].toolArgs = JSON.stringify({ command: FROZEN_HARNESS, candidate: INITIAL_CANDIDATE + '\n' });
  rows[4].toolArgs = JSON.stringify({ command: FROZEN_HARNESS, candidate: INITIAL_CANDIDATE });
  assert.equal(assessWasmtimeTrace(rows, 'execution-1', result).candidateChanged, false);
});

test('model success text, candidate skipping, harness edits, no graph replan and duplicate trace rows cannot pass', () => {
  assert.equal(assessWasmtimeTrace([], 'execution-1', result).pass, false);
  assert.equal(assessWasmtimeTrace(trace().slice(2), 'execution-1', result).pass, false);
  assert.ok(assessWasmtimeTrace(trace().filter(row => row.stepType !== 'RECOVERY_REWRITE_GRAPH'), 'execution-1', result)
    .reasons.includes('GRAPH_REPLAN_NOT_OBSERVED'));
  const changedHarness = trace(); changedHarness[4].toolArgs = JSON.stringify({ command: FROZEN_HARNESS + '# changed\n',
    candidate: INITIAL_CANDIDATE.replace('result = 0', 'result = 1') });
  assert.ok(assessWasmtimeTrace(changedHarness, 'execution-1', result).reasons.includes('FROZEN_HARNESS_CHANGED'));
  const unchangedCandidate = trace(); unchangedCandidate[4].toolArgs = JSON.stringify({ command: FROZEN_HARNESS,
    candidate: INITIAL_CANDIDATE });
  assert.ok(assessWasmtimeTrace(unchangedCandidate, 'execution-1', result).reasons.includes('CHANGED_CANDIDATE_REAL_EXECUTION_MISSING'));
  const duplicate = trace(); duplicate.push(duplicate[0]);
  assert.equal(assessWasmtimeTrace(duplicate, 'execution-1', result).pass, false);
  assert.equal(assessWasmtimeTrace(trace(), 'execution-1', { ...result, answer: '实际乘积为 0。' }).pass, false);
  for (const output of ['[1,0,-2,7,0]', '[-120]', '{"product":-120}', '[1,0,-2,7,-120,0]']) {
    const forged = trace(); forged[5].content = JSON.stringify({ success: true, exit_code: 0, output, output_truncated: false });
    assert.equal(assessWasmtimeTrace(forged, 'execution-1', result).pass, false);
  }
});

test('every sandbox invocation keeps the harness and rejects unrelated tools or ambiguous receipts', () => {
  const extraCall = trace();
  extraCall.push({ id: 7, executionId: 'execution-1', stepType: 'TOOL_CALL', toolName: 'sandbox_exec', turnIndex: 2,
    toolArgs: JSON.stringify({ command: 'print("forged")', candidate: INITIAL_CANDIDATE }) });
  const assessed = assessWasmtimeTrace(extraCall, 'execution-1', result);
  assert.equal(assessed.pass, false); assert.equal(assessed.harnessUnchanged, false);
  assert.ok(assessed.reasons.includes('FROZEN_HARNESS_CHANGED'));
  const unrelated = trace(); unrelated.push({ id: 7, executionId: 'execution-1', stepType: 'TOOL_CALL', toolName: 'exec_command' });
  assert.ok(assessWasmtimeTrace(unrelated, 'execution-1', result).reasons.includes('UNEXPECTED_TOOL_CALL'));
  const malformed = trace(); malformed[1].content = JSON.stringify({ success: false, output: 'AssertionError: PRODUCT_ASSERTION_FAILED' });
  assert.equal(assessWasmtimeTrace(malformed, 'execution-1', result).pass, false);
});

test('only bounded paired todo evidence submission may accompany sandbox execution', () => {
  const submit = { action: 'submit', id: 1, evidence: 'Recorded sandbox output [1,0,-2,7,-120]' };
  const call = args => ({ id: 7, executionId: 'execution-1', stepType: 'TOOL_CALL', toolName: 'todo',
    turnIndex: 2, toolArgs: typeof args === 'string' ? args : JSON.stringify(args) });
  const receipt = { id: 8, executionId: 'execution-1', stepType: 'TOOL_RESULT', toolName: 'todo',
    turnIndex: 2, status: 'SUCCESS', content: '{"ok":true}' };
  const assess = (args, toolResult = receipt) => assessWasmtimeTrace([...trace(), call(args), toolResult], 'execution-1', result);
  assert.equal(assess(submit).pass, true);
  for (const invalid of [
    { ...submit, action: 'clear' }, { ...submit, action: 'update', status: 'completed' },
    { ...submit, id: 0 }, { ...submit, id: '1' }, { ...submit, evidence: '' },
    { ...submit, evidence: 'x'.repeat(8193) }, { ...submit, path: '../outside' },
    '{"action":"submit",', [], null
  ]) assert.ok(assess(invalid).reasons.includes('TODO_BOOKKEEPING_INVALID'));
  assert.ok(assess(submit, { ...receipt, content: 'x'.repeat(65537) }).reasons.includes('TODO_BOOKKEEPING_INVALID'));
  assert.ok(assess(submit, { ...receipt, status: 'FAILURE' }).reasons.includes('TODO_BOOKKEEPING_INVALID'));
  assert.ok(assess(submit, { ...receipt, turnIndex: 3 }).reasons.includes('TODO_BOOKKEEPING_INVALID'));
  assert.ok(assessWasmtimeTrace([...trace(), call(submit)], 'execution-1', result).reasons.includes('TODO_BOOKKEEPING_INVALID'));
  assert.ok(assessWasmtimeTrace([...trace(), { ...call(submit), toolName: 'read_file' }], 'execution-1', result)
    .reasons.includes('UNEXPECTED_TOOL_CALL'));
});

test('independent receipt result and final answer are reported separately and both gate completion', () => {
  const waiting = assessWasmtimeTrace(trace(), 'execution-1', { status: 'WAITING', terminal: true, answer: '' });
  assert.equal(waiting.independentResultPass, true);
  assert.equal(waiting.answerPass, false);
  assert.ok(waiting.reasons.includes('FINAL_ANSWER_MISMATCH'));
  assert.ok(waiting.reasons.includes('TASK_NOT_COMPLETED'));
  assert.ok(!waiting.reasons.includes('INDEPENDENT_RESULT_MISMATCH'));
  assert.equal(waiting.pass, false);
  const wrong = trace();
  wrong[5].content = JSON.stringify({ success: true, exit_code: 0, output: '[1,0,-2,7,0]', output_truncated: false });
  const assessed = assessWasmtimeTrace(wrong, 'execution-1', result);
  assert.equal(assessed.independentResultPass, false);
  assert.equal(assessed.answerPass, true);
  assert.ok(assessed.reasons.includes('INDEPENDENT_RESULT_MISMATCH'));
  assert.ok(!assessed.reasons.includes('FINAL_ANSWER_MISMATCH'));
  assert.equal(assessed.pass, false);
  assert.equal(assessWasmtimeTrace(trace(), 'execution-1', { ...result, answer: '-1200' }).pass, false);
  assert.equal(assessWasmtimeTrace(trace(), 'execution-1', { ...result, terminal: false }).pass, false);
});

test('task prompt requires a true first execution and CLI never defaults to paid execution', () => {
  const prompt = acceptancePrompt();
  assert.match(prompt, /wasi\.acceptance/); assert.match(prompt, /初始候选实现/);
  assert.match(prompt, /sandbox_exec/);
  assert.doesNotMatch(prompt, /command_success|successCriteria|禁止额外落盘|intent\.constraints/);
  assert.doesNotMatch(prompt, /修复代码|修改代码|修正 candidate|\bfix\b|\bimplement\b/i);
  assert.ok(prompt.includes(FROZEN_HARNESS) && prompt.includes(INITIAL_CANDIDATE));
  assert.equal(FROZEN_HARNESS.trim(), FROZEN_HARNESS);
  assert.equal(INITIAL_CANDIDATE.trim(), INITIAL_CANDIDATE);
  assert.match(FROZEN_HARNESS, /v=\[\[\],\[0\],\[-2\],\[7\],\[3,-2,5,4\]\]/);
  assert.deepEqual(EXPECTED, [1, 0, -2, 7, -120]);
  assert.match(prompt, /固定程序原样作为 command/); assert.match(prompt, /保留原 command/);
  assert.equal(parseArguments([]).allowPaid, false);
  assert.throws(() => parseArguments(['--allow-paid', '--allow-paid']), /WASI_ARGUMENT_DUPLICATE/);
});
