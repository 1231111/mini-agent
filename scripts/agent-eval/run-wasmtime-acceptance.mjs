#!/usr/bin/env node
/** Real isolated application acceptance. Model credentials stay only in the metered proxy. */
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { parseTaskEvents } from './miniagent-adapter.mjs';
import { gitProvenance } from './quality-gate.mjs';
import { createStartupCapture, summarizeStartupOutput } from '../multi-instance-app-smoke.mjs';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
const assert = (condition, code) => { if (!condition) throw new Error(code); };
const digest = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const safeError = error => /^[A-Z][A-Z0-9_]{2,90}$/.test(error?.message) ? error.message : 'WASI_ACCEPTANCE_FAILED';
const TASK_STATUSES = new Set(['SUCCESS', 'FAILURE', 'RUNNING', 'COMPLETED', 'FAILED', 'INTERRUPTED', 'TIMEOUT',
  'PENDING', 'CANCELED', 'ABORTED', 'WAITING', 'REJECTED', 'UNKNOWN']);
const TASK_REASONS = new Set(['SUCCESS', 'GRAPH_COMPLETED', 'GRAPH_COMPLETED_DEGRADED', 'CANCELLED', 'CANCELED', 'DEADLINE_EXCEEDED', 'FENCE_REJECTED',
  'PLAN_VALIDATION_FAILED', 'REPLAN_VALIDATION_FAILED', 'REPLAN_COMPILATION_FAILED', 'REPLAN_COMPILATION_INVALID',
  'REPLAN_IDENTITY_CONFLICT', 'RECOVERY_HISTORY_INVALID', 'RECOVERY_DIAGNOSIS_MISSING', 'RECOVERY_ANALYSIS_BLOCKED',
  'OUTCOME_UNKNOWN', 'SESSION_LOCK_LOST', 'STALE_EXECUTION', 'PLANNER_UNAVAILABLE', 'ROUTER_INVALID_RESPONSE',
  'MODEL_ERROR', 'MODEL_UNAVAILABLE', 'MODEL_EMPTY', 'RESOURCE_QUOTA_EXCEEDED', 'TOOL_BUDGET_EXCEEDED',
  'TENANT_QUOTA_EXCEEDED', 'MAX_ITERATIONS', 'NO_PROGRESS', 'PLAN_APPROVAL_REQUIRED', 'PERM_ASK', 'USER_QUESTION',
  'INCOMPLETE_TODO', 'INCOMPLETE_GRAPH', 'RECOVERY_BUDGET_EXHAUSTED', 'VALIDATION_ERROR', 'ACCEPTANCE_JUDGE_UNAVAILABLE']);
const VALIDATOR_CODES = new Set(['GRAPH_TOO_LARGE', 'GRAPH_TOO_MANY_EDGES', 'GRAPH_TOO_DEEP', 'EMPTY_GRAPH',
  'HAS_CYCLE', 'DUPLICATE_IDS', 'INVALID_DONE_WHEN', 'MISSING_DEPENDENCY', 'UNPRODUCED_INPUTS', 'BLANK_NODE_ID',
  'BLANK_NODE_NAME', 'LOW_LEVEL_NODE_NAME', 'MISSING_CODE_VALIDATION', 'UNDER_DECOMPOSED', 'GENERAL', 'TOOL_SURFACE',
  'CAPABILITY_MISMATCH', 'RESOURCE_UNAVAILABLE', 'UNREQUESTED_FILE_DELIVERY', 'GOAL_GRAPH_MISMATCH']);
const COMPILATION_SOURCES = new Set(['MODEL', 'RESUMED', 'MODEL_UNAVAILABLE', 'MODEL_EMPTY', 'MODEL_ERROR', 'VALIDATION_ERROR']);
const FAILURE_KINDS = new Set(['PARAM_ERROR', 'UNKNOWN_TOOL', 'TOOL_ERROR', 'EVAL_FAILED', 'HARD_GATE', 'DRIFT',
  'NO_READY', 'GOAL_BLOCKED', 'ORPHAN_RUNNING', 'GENERIC', 'TIMEOUT', 'RESOURCE_EXHAUSTED', 'PERMISSION_DENIED',
  'CONFLICT', 'DEPENDENCY_FAILED', 'TOOL_BUDGET_EXHAUSTED']);
const PROXY_REJECTIONS = new Set(['WASI_PROXY_REQUEST_REJECTED', 'WASI_MODEL_BUDGET_EXHAUSTED', 'WASI_PROXY_JSON_INVALID',
  'WASI_PROXY_CLOSING',
  'WASI_PROXY_MODEL_MISMATCH', 'WASI_PROXY_TOKEN_LIMIT_INVALID', 'WASI_MODEL_UPSTREAM_REJECTED',
  'WASI_MODEL_UPSTREAM_UNAVAILABLE',
  'WASI_PROVIDER_USAGE_REQUIRED', 'WASI_MODEL_TOTAL_TOKEN_LIMIT_EXCEEDED', 'WASI_MODEL_RESPONSE_INVALID',
  'WASI_RESPONSE_LIMIT_EXCEEDED', 'WASI_ACCEPTANCE_FAILED']);
const fixedValue = (value, allowed, fallback = '') => allowed.has(value) ? value : fallback;
const boundedCount = value => Number.isSafeInteger(value) && value >= 0 && value <= 10000 ? value : null;

export const DATA = Object.freeze([3, -2, 5, 4]);
export const PRODUCT_VECTORS = Object.freeze([Object.freeze([]), Object.freeze([0]), Object.freeze([-2]),
  Object.freeze([7]), DATA]);
export const EXPECTED = Object.freeze(PRODUCT_VECTORS.map(values => values.reduce((product, value) => product * value, 1)));
export const FROZEN_HARNESS = "import json\nv=[[],[0],[-2],[7],[3,-2,5,4]]\na=[candidate.product(x) for x in v]\nassert a==[1,0,-2,7,-120], 'PRODUCT_ASSERTION_FAILED'\nprint(json.dumps(a))";
export const INITIAL_CANDIDATE = 'def product(values):\n    result = 0\n    for value in values:\n        result *= value\n    return result';

export function acceptancePrompt() {
  return '请完成一次离线乘积计算，输入为 [3,-2,5,4]，最终在对话中给出结果。'
    + '本轮验收输入标签为 wasi.acceptance。使用 sandbox_exec 执行下方固定验收程序和初始候选实现：固定程序原样作为 command，给定实现作为 candidate。'
    + '若首次实际执行失败，读取真实失败结果，保留原 command，生成更新后的 candidate 版本，重新规划并继续执行。\n'
    + 'command:\n```python\n' + FROZEN_HARNESS + '\n```\n'
    + 'candidate:\n```python\n' + INITIAL_CANDIDATE + '\n```';
}

/**
 * Parse the normal adapter result and retain only the task-outcome fields that
 * are useful for a release report.  The answer, event bodies and model text are
 * deliberately omitted; the trace endpoint remains the source of execution
 * evidence.
 */
export function parseAcceptanceTaskEvents(text) {
  const parsed = parseTaskEvents(text);
  let outcome = null, original = null, conflicting = false;
  for (const block of String(text ?? '').replace(/\r\n?/g, '\n').split('\n\n')) {
    let event = 'message'; const data = [];
    for (const line of block.split('\n')) {
      if (line.startsWith('event:')) event = line.slice(6).trim();
      if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''));
    }
    if (event !== 'task_outcome') continue;
    try {
      const value = JSON.parse(data.join('\n'));
      if (value && typeof value === 'object' && typeof value.status === 'string') {
        const serialized = JSON.stringify(value);
        if (original !== null && original !== serialized) conflicting = true;
        original = serialized;
        outcome = { status: fixedValue(value.status, TASK_STATUSES, 'UNRECOGNIZED_RUNTIME_STATUS'),
          reasonCode: fixedValue(value.reason, TASK_REASONS, 'UNRECOGNIZED_RUNTIME_REASON') };
      } else conflicting = true;
    } catch { conflicting = true; }
  }
  if (conflicting) outcome = { status: 'INVALID', reasonCode: 'TASK_OUTCOME_INVALID' };
  return outcome ? { ...parsed, outcome } : parsed;
}

/** Keep planner failure diagnostics structural and bounded; never persist model text. */
export function summarizePlannerDiagnostics(steps) {
  const allowed = new Set(['GOAL_COMPILED', 'RECOVERY_REWRITE_GRAPH', 'RECOVERY_REVISE_GOAL']);
  const out = [];
  for (const step of [...(steps ?? [])].sort((a, b) => Number(a?.id) - Number(b?.id))) {
    if (!allowed.has(step?.stepType) || typeof step?.content !== 'string') continue;
    let value;
    try { value = JSON.parse(step.content); } catch { continue; }
    if (!value || typeof value !== 'object' || Array.isArray(value)) continue;
    const codes = new Set();
    const collect = raw => {
      if (typeof raw !== 'string') return;
      for (const match of raw.matchAll(/\[([A-Z][A-Z0-9_]{2,50})\]/g)) {
        if (VALIDATOR_CODES.has(match[1])) codes.add(match[1]);
      }
    };
    collect(value.validatorDiagnostic); collect(value.summary);
    const errors = Array.isArray(value.errors) ? value.errors : [];
    const errorTypes = [...new Set(errors.map(error => fixedValue(error?.type, VALIDATOR_CODES)).filter(Boolean))].slice(0, 12);
    const failureKind = fixedValue(value.kind, FAILURE_KINDS);
    const diagnostic = typeof value.validatorDiagnostic === 'string' ? value.validatorDiagnostic.slice(0, 6000) : '';
    const retries = /\bretries=(\d{1,3})\/(\d{1,3})\b/.exec(diagnostic);
    const stages = diagnostic.includes('; initial=') && diagnostic.includes('; finalReplan=')
      ? { initial: diagnostic.split('; initial=')[1].split('; finalReplan=')[0], final: diagnostic.split('; finalReplan=')[1] } : {};
    const validationStages = Object.fromEntries(Object.entries(stages).map(([stage, text]) => {
      const types = [...text.matchAll(/\[([A-Z][A-Z0-9_]{2,50})\]/g)]
        .map(match => match[1]).filter(type => VALIDATOR_CODES.has(type));
      return [stage, { recognizedErrors: types.length, errorTypes: [...new Set(types)].slice(0, 12) }];
    }));
    out.push({ stepType: step.stepType, status: fixedValue(step.status, TASK_STATUSES),
      accepted: typeof value.accepted === 'boolean' ? value.accepted : null, source: fixedValue(value.source, COMPILATION_SOURCES),
      reasonCode: fixedValue(value.reason, TASK_REASONS), correctionRetries: boundedCount(value.correctionRetries),
      errorTypes, validatorCodes: [...codes].slice(0, 20), omittedErrors: boundedCount(value.omittedErrors) ?? 0,
      ...(failureKind ? { failureKind } : {}), ...(typeof value.llmReplan === 'boolean' ? { llmReplan: value.llmReplan } : {}),
      ...(retries ? { correctionAttempts: Number(retries[1]), correctionLimit: Number(retries[2]) } : {}),
      ...(Object.keys(validationStages).length ? { validationStages } : {}),
      ...(boundedCount(value.generation) !== null ? { generation: value.generation } : {}) });
  }
  return out;
}

function parseYamlScalar(value) {
  const raw = value.trim();
  if (!raw || raw === 'null' || raw === '~') return '';
  if (raw.startsWith("'")) {
    assert(/^'(?:[^']|'')*'\s*(?:#.*)?$/.test(raw), 'WASI_MODEL_CONFIG_INVALID');
    return /^'((?:[^']|'')*)'/.exec(raw)[1].replaceAll("''", "'");
  }
  if (raw.startsWith('"')) {
    const match = /^("(?:[^"\\]|\\.)*")\s*(?:#.*)?$/.exec(raw);
    assert(Boolean(match), 'WASI_MODEL_CONFIG_INVALID');
    try { return JSON.parse(match[1]); } catch { throw new Error('WASI_MODEL_CONFIG_INVALID'); }
  }
  assert(!/^[!&*[{>|]/.test(raw), 'WASI_MODEL_CONFIG_INVALID');
  return raw.replace(/\s+#.*$/, '').trim();
}

/** Only these top-level MiMo/LLM scalars are selected; unrelated service keys never escape this reader. */
export function readMimoConfiguration(env, configFile, readFile = filename => fs.readFileSync(filename)) {
  const selected = {};
  const explicit = ['MINI_AGENT_EVAL_MODEL_API_KEY', 'MINI_AGENT_EVAL_MODEL_BASE_URL', 'MINI_AGENT_EVAL_MODEL'];
  if (!explicit.every(name => typeof env[name] === 'string' && env[name])) {
    let bytes;
    try { bytes = readFile(configFile); } catch { throw new Error('WASI_MODEL_CONFIGURATION_REQUIRED'); }
    assert(bytes.length <= 128 * 1024, 'WASI_MODEL_CONFIG_TOO_LARGE');
    const text = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
    for (const line of text.split(/\r?\n/)) {
      const match = /^(MIMO_API_KEY|LLM_API_KEY|LLM_BASE_URL|LLM_MODEL):\s*(.*)$/.exec(line);
      if (!match) continue;
      assert(!(match[1] in selected), 'WASI_MODEL_CONFIG_DUPLICATE');
      selected[match[1]] = parseYamlScalar(match[2]);
    }
  }
  const key = env.MINI_AGENT_EVAL_MODEL_API_KEY || selected.LLM_API_KEY || selected.MIMO_API_KEY;
  const base = env.MINI_AGENT_EVAL_MODEL_BASE_URL || selected.LLM_BASE_URL || 'https://token-plan-cn.xiaomimimo.com/v1';
  const model = env.MINI_AGENT_EVAL_MODEL || selected.LLM_MODEL || 'mimo-v2.6-pro';
  assert(typeof key === 'string' && key.length >= 8 && key.length <= 8192 && !/[\x00-\x20\x7f]/.test(key),
    'WASI_MODEL_KEY_REQUIRED');
  let url;
  try { url = new URL(base); } catch { throw new Error('WASI_MODEL_ENDPOINT_INVALID'); }
  assert(url.protocol === 'https:' && !url.username && !url.password && !url.search && !url.hash
    && url.port === '' && (url.hostname === 'xiaomimimo.com' || url.hostname.endsWith('.xiaomimimo.com'))
    && /^\/v1\/?$/.test(url.pathname), 'WASI_MODEL_ENDPOINT_INVALID');
  assert(typeof model === 'string' && /^[a-zA-Z0-9][a-zA-Z0-9_.:/-]{0,127}$/.test(model), 'WASI_MODEL_ID_INVALID');
  return { key, baseUrl: url.href.replace(/\/$/, ''), model,
    source: env.MINI_AGENT_EVAL_MODEL_API_KEY ? 'explicit-evaluation-environment' : 'selected-local-mimo-scalar' };
}

async function boundedBytes(body, maximumBytes) {
  const chunks = []; let size = 0;
  for await (const chunk of body) {
    size += chunk.length; assert(size <= maximumBytes, 'WASI_RESPONSE_LIMIT_EXCEEDED'); chunks.push(Buffer.from(chunk));
  }
  return Buffer.concat(chunks, size);
}

function listen(server) {
  return new Promise((resolve, reject) => {
    server.once('error', reject); server.listen(0, '127.0.0.1', () => resolve(server.address().port));
  });
}

/** Upstream requests are serialized. Bodies/errors/credentials are never written to reports. */
export async function createMeteredModelProxy(configuration, { maxRequests = 12, maxOutputTokens = 2048,
  maxObservedTokens = 120000, fetchImpl = fetch } = {}) {
  assert(Number.isInteger(maxRequests) && maxRequests >= 1 && maxRequests <= 12
    && Number.isInteger(maxOutputTokens) && maxOutputTokens >= 64 && maxOutputTokens <= 2048
    && Number.isInteger(maxObservedTokens) && maxObservedTokens >= 4096 && maxObservedTokens <= 120000,
  'WASI_MODEL_BUDGET_INVALID');
  const dummyKey = crypto.randomBytes(32).toString('base64url');
  const meter = { upstreamRequests: 0, rejectedRequests: 0, rejectionReasons: {}, observedTokens: 0, promptTokens: 0, completionTokens: 0,
    maxRequests, maxOutputTokens, maxObservedTokens, providerUsageComplete: true, blocked: false,
    enforcement: 'hard request count and output-token cap; provider total tokens checked after each response',
    inputTokenPreflightComplete: false, costBudgetVerified: false, reasoningMode: 'disabled', inFlightRequests: 0, responses: [] };
  let active = false, accepting = true, idle = Promise.resolve(), completeIdle;
  const controllers = new Set();
  const server = http.createServer(async (request, response) => {
    const reject = (status, supplied) => { const code = fixedValue(supplied, PROXY_REJECTIONS, 'WASI_ACCEPTANCE_FAILED');
      meter.rejectedRequests++; meter.rejectionReasons[code] = (meter.rejectionReasons[code] ?? 0) + 1;
      response.writeHead(status, { 'content-type': 'application/json' });
      response.end(JSON.stringify({ error: { message: code, type: 'acceptance_proxy' } })); };
    let controller, ownsActive = false, dispatched = false, usageAccounted = false;
    try {
      if (request.method !== 'POST' || request.url !== '/v1/chat/completions'
          || request.headers.authorization !== `Bearer ${dummyKey}`) { reject(403, 'WASI_PROXY_REQUEST_REJECTED'); return; }
      if (!accepting) { reject(503, 'WASI_PROXY_CLOSING'); return; }
      if (active || meter.blocked || meter.upstreamRequests >= maxRequests || meter.observedTokens >= maxObservedTokens) {
        reject(429, 'WASI_MODEL_BUDGET_EXHAUSTED'); return;
      }
      active = true; ownsActive = true;
      idle = new Promise(resolve => { completeIdle = resolve; });
      const raw = await boundedBytes(request, 2 * 1024 * 1024);
      let body;
      try { body = JSON.parse(raw); } catch { reject(400, 'WASI_PROXY_JSON_INVALID'); return; }
      assert(body && body.model === configuration.model && Array.isArray(body.messages), 'WASI_PROXY_MODEL_MISMATCH');
      const streamed = body.stream === true;
      const requested = Number(body.max_tokens ?? body.max_completion_tokens ?? maxOutputTokens);
      assert(Number.isInteger(requested) && requested >= 1, 'WASI_PROXY_TOKEN_LIMIT_INVALID');
      const remaining = maxObservedTokens - meter.observedTokens;
      const limit = Math.min(requested, maxOutputTokens, remaining);
      if (limit < 1) { reject(429, 'WASI_MODEL_BUDGET_EXHAUSTED'); return; }
      delete body.stream_options; delete body.max_completion_tokens;
      body.stream = false; body.max_tokens = limit;
      body.thinking = { type: 'disabled' };
      controller = new AbortController(); controllers.add(controller);
      const timer = setTimeout(() => controller.abort(), 120000);
      meter.upstreamRequests++;
      meter.inFlightRequests++;
      dispatched = true;
      let upstream;
      try {
        try {
          upstream = await fetchImpl(configuration.baseUrl + '/chat/completions', { method: 'POST', redirect: 'error',
            signal: controller.signal, headers: { authorization: `Bearer ${configuration.key}`, 'content-type': 'application/json' },
            body: JSON.stringify(body) });
        } catch { throw new Error('WASI_MODEL_UPSTREAM_UNAVAILABLE'); }
        assert(upstream.ok, 'WASI_MODEL_UPSTREAM_REJECTED');
        const responseBytes = await boundedBytes(upstream.body, MAX_RESPONSE_BYTES);
        let value;
        try { value = JSON.parse(responseBytes.toString('utf8')); }
        catch { throw new Error('WASI_MODEL_RESPONSE_INVALID'); }
        const usage = value.usage;
        if (!usage || !Number.isSafeInteger(usage.total_tokens) || usage.total_tokens < 0
            || !Number.isSafeInteger(usage.prompt_tokens) || usage.prompt_tokens < 0
            || !Number.isSafeInteger(usage.completion_tokens) || usage.completion_tokens < 0
            || usage.total_tokens !== usage.prompt_tokens + usage.completion_tokens) {
          meter.providerUsageComplete = false; meter.blocked = true; reject(502, 'WASI_PROVIDER_USAGE_REQUIRED'); return;
        }
        meter.observedTokens += usage.total_tokens; meter.promptTokens += usage.prompt_tokens;
        meter.completionTokens += usage.completion_tokens;
        usageAccounted = true;
        meter.responses.push({ promptTokens: usage.prompt_tokens, completionTokens: usage.completion_tokens,
          finishReason: String(value.choices?.[0]?.finish_reason ?? '').slice(0, 32) });
        if (String(body.messages[0]?.content ?? '').includes('你是执行策略路由器')) {
          const responseText = String(value.choices?.[0]?.message?.content ?? '').trim();
          let route;
          try { route = JSON.parse(responseText.replace(/^```(?:json)?\s*/, '').replace(/\s*```$/, '')); } catch { }
          const enumValue = (value, allowed) => allowed.includes(value) ? value : typeof value;
          meter.responses.at(-1).routerShape = {
            parsedObject: Boolean(route && typeof route === 'object' && !Array.isArray(route)),
            keys: Object.keys(route ?? {}).filter(key => ['route', 'reason', 'taskBoundary', 'dagAction', 'artifactDelivery'].includes(key)),
            route: enumValue(route?.route, ['dag', 'direct', 'DAG', 'DIRECT']),
            taskBoundary: enumValue(route?.taskBoundary, ['NEW', 'SAME', 'RESUME']),
            dagAction: enumValue(route?.dagAction, ['PLAN', 'RESUME_EXISTING']),
            reasonNonempty: typeof route?.reason === 'string' && route.reason.length > 0,
            artifactRequested: route?.artifactDelivery?.requested,
            artifactEvidenceType: typeof route?.artifactDelivery?.evidence,
            responseCharacters: responseText.length
          };
        }
        if (meter.observedTokens > maxObservedTokens) {
          meter.blocked = true; reject(429, 'WASI_MODEL_TOTAL_TOKEN_LIMIT_EXCEEDED'); return;
        }
        assert(Array.isArray(value.choices) && value.choices.length === 1 && value.choices[0].message,
          'WASI_MODEL_RESPONSE_INVALID');
        if (!streamed) { response.writeHead(200, { 'content-type': 'application/json' }); response.end(JSON.stringify(value)); }
        else {
          const choice = value.choices[0], message = choice.message;
          const delta = { role: 'assistant', ...(message.content != null ? { content: message.content } : {}),
            ...(message.reasoning_content ? { reasoning_content: message.reasoning_content } : {}),
            ...(Array.isArray(message.tool_calls) ? { tool_calls: message.tool_calls.map((tool, index) => ({ index, ...tool })) } : {}) };
          const chunk = (changes, finish) => ({ id: value.id || 'bounded-eval', object: 'chat.completion.chunk',
            model: configuration.model, created: value.created || 0, choices: [{ index: 0, delta: changes, finish_reason: finish }] });
          response.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache' });
          response.write('data: ' + JSON.stringify(chunk(delta, null)) + '\n\n');
          response.write('data: ' + JSON.stringify({ ...chunk({}, choice.finish_reason || 'stop'), usage }) + '\n\n');
          response.end('data: [DONE]\n\n');
        }
      } finally { clearTimeout(timer); }
    } catch (error) {
      // An upstream request may be billed even if it fails before its usage is
      // delivered. Never spend further budget on an unaccounted request.
      if (dispatched && !usageAccounted) { meter.providerUsageComplete = false; meter.blocked = true; }
      if (!response.headersSent) reject(502, safeError(error)); else response.destroy();
    } finally {
      if (dispatched) meter.inFlightRequests--;
      if (controller) controllers.delete(controller);
      if (ownsActive) { active = false; completeIdle(); }
    }
  });
  const port = await listen(server);
  let settlement;
  const settle = async ({ timeoutMs = 60000 } = {}) => {
    assert(Number.isSafeInteger(timeoutMs) && timeoutMs >= 1 && timeoutMs <= 60000, 'WASI_MODEL_DRAIN_TIMEOUT_INVALID');
    accepting = false;
    if (!settlement) settlement = (async () => {
      if (!active) return;
      let deadline;
      const expired = new Promise(resolve => { deadline = setTimeout(() => resolve(false), timeoutMs); });
      const settled = await Promise.race([idle.then(() => true), expired]);
      clearTimeout(deadline);
      if (settled) return;
      // Unknown billing cannot become a clean report merely because shutdown
      // returned. No additional upstream request is admitted after this point.
      meter.providerUsageComplete = false; meter.blocked = true;
      for (const controller of controllers) controller.abort();
      await Promise.race([idle, delay(1000)]);
    })();
    await settlement;
  };
  return { baseUrl: `http://127.0.0.1:${port}/v1`, dummyKey, meter,
    settle,
    async close() {
      await settle();
      await Promise.race([new Promise(resolve => { server.close(resolve); server.closeAllConnections?.(); }), delay(2000)]);
      server.unref();
    } };
}

/** Final verdict is computed from settled evidence, never a pre-shutdown meter. */
export function finalizeAcceptanceReport(report) {
  const usage = report.modelUsage;
  const metered = usage?.providerUsageComplete === true && usage.blocked === false
    && usage.inFlightRequests === 0 && Number.isSafeInteger(usage.upstreamRequests) && usage.upstreamRequests > 0
    && Array.isArray(usage.responses) && usage.responses.length === usage.upstreamRequests;
  if (!metered && !report.failureCode) report.failureCode = 'WASI_MODEL_USAGE_INCOMPLETE';
  report.status = !report.failureCode && report.checks?.pass === true && report.taskStatus === 'DONE'
    && report.taskTerminal === true && report.taskOutcome?.status === 'SUCCESS' && metered
    && report.processExited === true && report.jarUnchanged === true && report.sourceUnchanged === true ? 'PASS' : 'FAIL';
  return report;
}

function jsonValue(raw) { try { return JSON.parse(raw); } catch { return null; } }
function matchesExpected(value) {
  return Array.isArray(value) && value.length === EXPECTED.length
    && value.every((product, index) => product === EXPECTED[index]);
}

// Markdown code blocks may include one terminal line feed. For this fixed
// fixture that byte does not change the Python program; reject all other edits.
function sameInitialCandidate(candidate) {
  return candidate === INITIAL_CANDIDATE || candidate === INITIAL_CANDIDATE + '\n';
}

// Only the DAG executor's bounded evidence submission is bookkeeping. Other
// todo actions can change the task graph and must not be admitted by this test.
function validTodoSubmission(raw) {
  if (typeof raw !== 'string' || Buffer.byteLength(raw) > 16384) return false;
  const args = jsonValue(raw);
  return args !== null && typeof args === 'object' && !Array.isArray(args)
    && Object.keys(args).every(key => ['action', 'id', 'evidence'].includes(key))
    && args.action === 'submit' && Number.isSafeInteger(args.id) && args.id > 0
    && typeof args.evidence === 'string' && args.evidence.trim().length > 0
    && Buffer.byteLength(args.evidence) <= 8192;
}

/** Trace pairing and independent host arithmetic; no model-generated passed field is accepted. */
export function assessWasmtimeTrace(steps, executionId, result) {
  const reasons = [], sorted = [...(steps ?? [])].sort((a, b) => a.id - b.id), ids = new Set(), calls = [], attempts = [], todoCalls = [];
  if (!executionId || !sorted.length || sorted.length > 10000) reasons.push('TRACE_MISSING');
  const sandboxCalls = sorted.filter(step => step.stepType === 'TOOL_CALL' && step.toolName === 'sandbox_exec');
  const harnessUnchanged = sandboxCalls.length > 0 && sandboxCalls.every(call => jsonValue(call.toolArgs)?.command === FROZEN_HARNESS);
  if (!harnessUnchanged) reasons.push('FROZEN_HARNESS_CHANGED');
  if (sorted.some(step => step.stepType === 'TOOL_CALL' && !['sandbox_exec', 'todo'].includes(step.toolName))) reasons.push('UNEXPECTED_TOOL_CALL');
  if (sorted.filter(step => step.stepType === 'TOOL_CALL' && step.toolName === 'todo').length > 8) reasons.push('TODO_BOOKKEEPING_INVALID');
  for (const step of sorted) {
    if (!Number.isSafeInteger(step.id) || ids.has(step.id) || step.executionId !== executionId) { reasons.push('TRACE_IDENTITY_INVALID'); break; }
    ids.add(step.id);
    if (step.toolName === 'todo') {
      if (step.stepType === 'TOOL_CALL') {
        if (!validTodoSubmission(step.toolArgs)) reasons.push('TODO_BOOKKEEPING_INVALID');
        todoCalls.push(step);
      } else if (['TOOL_RESULT', 'TOOL_ERROR'].includes(step.stepType)) {
        const matches = todoCalls.filter(call => call.turnIndex === step.turnIndex);
        if (matches.length !== 1 || step.stepType !== 'TOOL_RESULT' || step.status !== 'SUCCESS'
            || typeof step.content !== 'string' || Buffer.byteLength(step.content) > 65536) {
          reasons.push('TODO_BOOKKEEPING_INVALID');
        }
        if (matches.length === 1) todoCalls.splice(todoCalls.indexOf(matches[0]), 1);
      }
      continue;
    }
    if (step.toolName !== 'sandbox_exec') continue;
    if (step.stepType === 'TOOL_CALL') { calls.push(step); continue; }
    if (!['TOOL_RESULT', 'TOOL_ERROR'].includes(step.stepType)) continue;
    const candidates = calls.filter(call => call.turnIndex === step.turnIndex);
    if (candidates.length !== 1) { reasons.push('SANDBOX_PAIR_AMBIGUOUS'); continue; }
    const call = candidates[0]; calls.splice(calls.indexOf(call), 1);
    const args = jsonValue(call.toolArgs), receipt = jsonValue(step.content);
    if (args?.command !== FROZEN_HARNESS || typeof args?.candidate !== 'string' || !args.candidate
        || !receipt || typeof receipt.output !== 'string' || !Number.isInteger(receipt.exit_code)
        || Buffer.byteLength(receipt.output) > 32768 || receipt.output_truncated === true) {
      reasons.push(args?.command !== FROZEN_HARNESS ? 'FROZEN_HARNESS_CHANGED' : 'SANDBOX_RECEIPT_INVALID'); continue;
    }
    attempts.push({ call, step, candidate: args.candidate, receipt });
  }
  if (calls.length) reasons.push('SANDBOX_RESULT_MISSING');
  if (todoCalls.length) reasons.push('TODO_BOOKKEEPING_INVALID');
  const first = attempts[0];
  const initialFailure = Boolean(first && sameInitialCandidate(first.candidate) && first.receipt.success === false
    && first.receipt.exit_code !== 0 && first.receipt.output.includes('AssertionError')
    && first.receipt.output.includes('PRODUCT_ASSERTION_FAILED'));
  const success = attempts.find((attempt, index) => index > 0 && attempt.call.id > first?.step.id
    && !sameInitialCandidate(attempt.candidate) && digest(attempt.candidate) !== digest(first.candidate)
    && attempt.receipt.success === true && attempt.receipt.exit_code === 0
    && matchesExpected(jsonValue(attempt.receipt.output.trim())));
  const candidateChanged = Boolean(success);
  const afterFailure = sorted.filter(step => step.id > (first?.step.id ?? Infinity) && step.id < (success?.call.id ?? -Infinity));
  const recoveryEvents = afterFailure.filter(step => /^RECOVERY_/.test(step.stepType)).length;
  const graphReplanEvents = afterFailure.filter(step => ['RECOVERY_REWRITE_GRAPH', 'RECOVERY_REVISE_GOAL'].includes(step.stepType)).length;
  const resumedModel = afterFailure.some(step => ['LLM_CALL', 'LLM_REQUEST', 'THINKING', 'DECISION'].includes(step.stepType));
  // Independent host comparison uses the real sandbox receipt only. The
  // user-visible answer is a separate mandatory completion criterion.
  const independentResultPass = Boolean(success);
  const answerPass = typeof result?.answer === 'string' && /(?<![\d])-120(?![\d])/.test(result.answer);
  const businessPass = independentResultPass && answerPass;
  if (!initialFailure) reasons.push('INITIAL_REAL_ASSERTION_FAILURE_MISSING');
  if (!candidateChanged) reasons.push('CHANGED_CANDIDATE_REAL_EXECUTION_MISSING');
  if (!resumedModel && !recoveryEvents) reasons.push('MODEL_CONTINUATION_MISSING');
  if (!independentResultPass) reasons.push('INDEPENDENT_RESULT_MISMATCH');
  if (!answerPass) reasons.push('FINAL_ANSWER_MISMATCH');
  if (result?.status !== 'DONE' || result?.terminal !== true) reasons.push('TASK_NOT_COMPLETED');
  if (graphReplanEvents === 0) reasons.push('GRAPH_REPLAN_NOT_OBSERVED');
  return { pass: reasons.length === 0, businessPass, independentResultPass, answerPass, initialFailure, harnessUnchanged, candidateChanged,
    sandboxAttempts: attempts.length, successfulRetry: Boolean(success), resumedModel, recoveryEvents, graphReplanEvents,
    reasons: [...new Set(reasons)], harnessDigests: attempts.map(() => digest(FROZEN_HARNESS)),
    candidateDigests: attempts.map(attempt => digest(attempt.candidate)),
    receiptDigests: attempts.map(attempt => digest(attempt.step.content)), stepCount: sorted.length };
}

function isolatedEnvironment(extra) {
  const allowed = new Set(['path', 'systemroot', 'windir', 'temp', 'tmp', 'java_home', 'lang', 'lc_all']);
  return { ...Object.fromEntries(Object.entries(process.env).filter(([name]) => allowed.has(name.toLowerCase()))), ...extra };
}

async function unusedPort() { const server = net.createServer(); const port = await listen(server);
  await new Promise(resolve => server.close(resolve)); return port; }

async function stop(child) {
  if (!child?.pid || child.exitCode !== null || child.signalCode !== null) return;
  const ended = new Promise(resolve => child.once('exit', resolve));
  if (process.platform === 'win32') {
    const killer = spawn('taskkill.exe', ['/PID', String(child.pid), '/T', '/F'], { windowsHide: true, shell: false, stdio: 'ignore' });
    await Promise.race([new Promise(resolve => { killer.once('exit', resolve); killer.once('error', resolve); }), delay(5000)]);
  } else { try { process.kill(-child.pid, 'SIGKILL'); } catch (error) { if (error.code !== 'ESRCH') throw error; } }
  await Promise.race([ended, delay(5000)]);
  assert(child.exitCode !== null || child.signalCode !== null, 'WASI_BACKEND_CLEANUP_FAILED');
}

export async function runWasmtimeAcceptance(options, env = process.env) {
  assert(options.allowPaid === true, 'WASI_EXPLICIT_ALLOW_PAID_REQUIRED');
  const configuration = readMimoConfiguration(env, options.configFile);
  const jar = fs.realpathSync(options.jar), java = fs.realpathSync(options.java);
  const runtime = JSON.parse(fs.readFileSync(options.runtimeManifest, 'utf8'));
  assert(runtime.library?.path && runtime.pythonModule?.path && runtime.environment, 'WASI_RUNTIME_MANIFEST_REQUIRED');
  for (const artifact of [runtime.library, runtime.pythonModule])
    assert(digest(fs.readFileSync(artifact.path)) === artifact.sha256, 'WASI_RUNTIME_HASH_MISMATCH');
  const provenance = gitProvenance(repository), jarHash = digest(fs.readFileSync(jar));
  fs.mkdirSync(options.output, { recursive: true });
  const run = fs.mkdtempSync(path.join(fs.realpathSync(options.output), 'live-'));
  fs.writeFileSync(path.join(run, '.gitignore'), '*\n', { flag: 'wx' });
  const home = path.join(run, 'agent-home'), userHome = path.join(run, 'user-home');
  fs.mkdirSync(home); fs.mkdirSync(userHome);
  const report = { schemaVersion: 1, kind: 'WASMTIME_REAL_APPLICATION_ACCEPTANCE', status: 'FAIL', releaseEligible: false,
    startedAt: new Date().toISOString(), source: provenance, appJarSha256: jarHash,
    runtime: { wasmtimeVersion: runtime.wasmtimeVersion, pythonVersion: runtime.pythonVersion,
      librarySha256: runtime.library.sha256, pythonModuleSha256: runtime.pythonModule.sha256 },
    modelIdentitySha256: digest(configuration.model), credentialSource: configuration.source,
    taskSha256: digest(acceptancePrompt()), expectedSha256: digest(JSON.stringify(EXPECTED)),
    harnessSha256: digest(FROZEN_HARNESS), initialCandidateSha256: digest(INITIAL_CANDIDATE) };
  let proxy, child, token, session, reportPath, closed = false;
  const capture = createStartupCapture();
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 420000);
  const abort = () => controller.abort(); process.once('SIGINT', abort); process.once('SIGTERM', abort);
  try {
    proxy = await createMeteredModelProxy(configuration);
    const port = await unusedPort(), base = `http://127.0.0.1:${port}`;
    const runtimeEnvironment = {
      MINI_AGENT_WASMTIME_ENABLED: 'true', MINI_AGENT_WASMTIME_LIBRARY: runtime.library.path,
      MINI_AGENT_WASMTIME_LIBRARY_SHA256: runtime.library.sha256, MINI_AGENT_WASI_PYTHON_MODULE: runtime.pythonModule.path,
      MINI_AGENT_WASI_PYTHON_SHA256: runtime.pythonModule.sha256
    };
    const childEnv = isolatedEnvironment({ ...runtimeEnvironment, MINI_AGENT_HOME: home, HOME: userHome, USERPROFILE: userHome,
      JWT_SECRET: crypto.randomBytes(48).toString('base64'), MODEL_CONFIG_ENCRYPTION_KEY: crypto.randomBytes(32).toString('base64'),
      LLM_API_KEY: proxy.dummyKey, LLM_BASE_URL: proxy.baseUrl, LLM_MODEL: configuration.model,
      CLOUD_AUTH_BASE_URL: '', ACCOUNT_BASE_URL: '', ACCOUNT_INTERNAL_KEY: '', MEMORY_SERVICE_BASE_URL: '',
      MEMORY_EVOLUTION_ENABLED: 'false', MINI_AGENT_MODELS_DIR: path.join(home, 'disabled-models'),
      PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD: '1', PLAYWRIGHT_BROWSERS_PATH: path.join(home, 'disabled-browsers') });
    const args = ['-Xmx768m', `-Duser.home=${userHome}`, '-jar', jar, '--spring.profiles.active=desktop',
      '--spring.config.import=', '--server.address=127.0.0.1', `--server.port=${port}`,
      '--agent.auth.cloud.base-url=', '--agent.auth.cloud.internal-key=', '--agent.auth.cloud.billing-key=',
      '--agent.auth.cloud.admin-key=', '--agent.auth.registration-enabled=true', '--agent.desktop.enabled=false',
      '--agent.tools.exec-policy=block', '--agent.tools.local-filesystem-access=false', '--agent.tools.allow-absolute-write=false',
      '--agent.mcp.enabled=false', '--agent.memory.vector.enabled=false', '--agent.codebase.embedding-enabled=false',
      '--agent.memory.service.base-url=', '--memory.evolution.enabled=false', '--agent.goals.enabled=false',
      '--agent.browser.evaluate-enabled=false', '--image.gen.pollinations-enabled=false', '--agent.tools.local-vm.enabled=false',
      '--agent.execution.deadline-ms=360000', '--agent.execution.max-tool-calls=8', '--agent.execution.max-iterations=12',
      '--agent.planner.max-graph-nodes=4', '--agent.planner.max-graph-edges=4', '--agent.planner.max-graph-depth=4',
      '--agent.planner.structured-json-response=true',
      '--agent.context.max-tokens=32768', '--agent.models.default-preset=default',
      '--agent.models.presets[0].id=default', '--agent.models.presets[0].context-window-tokens=32768'];
    child = spawn(java, args, { cwd: home, env: childEnv, stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true,
      shell: false, detached: process.platform !== 'win32' });
    let spawnFailed = false; child.once('error', () => { spawnFailed = true; });
    child.stdout.on('data', capture.append); child.stderr.on('data', capture.append);
    const api = async (route, { method = 'GET', body } = {}) => {
      const response = await fetch(base + route, { method, redirect: 'error', signal: AbortSignal.any([controller.signal, AbortSignal.timeout(10000)]),
        headers: { ...(token ? { authorization: `Bearer ${token}` } : {}), ...(body ? { 'content-type': 'application/json' } : {}) },
        ...(body ? { body: JSON.stringify(body) } : {}) });
      const value = JSON.parse((await boundedBytes(response.body, MAX_RESPONSE_BYTES)).toString('utf8'));
      assert(response.ok && value.success === true, 'WASI_APP_API_FAILED'); return value;
    };
    const healthyBy = performance.now() + 90000;
    let healthy = false;
    while (performance.now() < healthyBy) {
      controller.signal.throwIfAborted();
      assert(!spawnFailed && child.exitCode === null && child.signalCode === null, 'WASI_BACKEND_START_FAILED');
      try { const response = await fetch(base + '/actuator/health', { signal: AbortSignal.timeout(1000) });
        healthy = response.ok && (await response.json()).status === 'UP'; } catch { /* New H2 baseline startup. */ }
      if (healthy) break; await delay(200, undefined, { signal: controller.signal });
    }
    assert(healthy, 'WASI_BACKEND_NOT_READY');
    const account = await api('/api/users', { method: 'POST', body: { username: 'wasi-' + crypto.randomBytes(8).toString('hex'),
      password: crypto.randomBytes(32).toString('base64url'), displayName: 'Disposable WASI acceptance' } });
    token = account.data?.token; assert(typeof token === 'string', 'WASI_ACCOUNT_REQUIRED');
    const effective = await api('/api/model');
    assert(effective.current?.configurationValid === true && effective.current.contextWindowTokens === 32768
      && effective.current.modelName === configuration.model
      && String(effective.current.baseUrl).replace(/\/$/, '') === proxy.baseUrl, 'WASI_EFFECTIVE_MODEL_MISMATCH');
    session = (await api('/api/conversations', { method: 'POST' })).data?.sessionId;
    assert(typeof session === 'string' && /^[\w-]+$/.test(session), 'WASI_SESSION_REQUIRED');
    const response = await fetch(base + `/api/conversations/${session}/messages/stream`, { method: 'POST', redirect: 'error',
      signal: controller.signal, headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json' },
      body: JSON.stringify({ message: acceptancePrompt(), permissionMode: 'accept_edits', confirmPolicy: 'auto' }) });
    assert(response.ok, 'WASI_TASK_HTTP_FAILED');
    const result = parseAcceptanceTaskEvents((await boundedBytes(response.body, MAX_RESPONSE_BYTES)).toString('utf8'));
    assert(typeof result.executionId === 'string' && /^[\w-]{1,100}$/.test(result.executionId), 'WASI_EXECUTION_ID_REQUIRED');
    const steps = [];
    let traceComplete = false;
    for (let page = 0; page < 20; page++) {
      const data = (await api(`/api/executions/${encodeURIComponent(result.executionId)}/steps?page=${page}&size=500`)).data;
      assert(Array.isArray(data) && data.length <= 500, 'WASI_TRACE_REQUIRED'); steps.push(...data);
      if (data.length < 500) { traceComplete = true; break; }
    }
    assert(traceComplete, 'WASI_TRACE_LIMIT_EXCEEDED');
    report.checks = assessWasmtimeTrace(steps, result.executionId, result);
    report.taskStatus = result.status; report.taskTerminal = result.terminal;
    report.taskReasonCode = result.outcome?.reasonCode || result.reasonCode;
    report.taskOutcome = result.outcome ?? null;
    report.plannerDiagnostics = summarizePlannerDiagnostics(steps);
    report.traceSummary = steps.map(step => ({ type: step.stepType, tool: step.toolName,
      status: step.status, contentSha256: digest(String(step.content ?? '')) }));
  } catch (error) { report.failureCode = safeError(error); }
  finally {
    clearTimeout(timer); process.removeListener('SIGINT', abort); process.removeListener('SIGTERM', abort);
    // Let already-billed auxiliary work finish before terminating the app.
    // Closing admission prevents cleanup from starting further paid work.
    if (proxy) {
      try { await proxy.settle(); } catch { report.failureCode = 'WASI_MODEL_DRAIN_FAILED'; }
    }
    if (child) { try { await stop(child); closed = child.exitCode !== null || child.signalCode !== null; }
      catch { report.status = 'FAIL'; report.failureCode = 'WASI_BACKEND_CLEANUP_FAILED'; } }
    if (proxy) {
      try { await proxy.close(); } catch { report.status = 'FAIL'; report.failureCode = 'WASI_PROXY_CLEANUP_FAILED'; }
      report.modelUsage = structuredClone(proxy.meter);
    }
    report.startupDiagnostics = summarizeStartupOutput(capture, [configuration.key]); capture.clear();
    report.processExited = closed;
    try {
      report.jarUnchanged = digest(fs.readFileSync(jar)) === jarHash;
      if (!report.jarUnchanged) { report.status = 'FAIL'; report.failureCode = 'WASI_APP_JAR_CHANGED'; }
    } catch { report.jarUnchanged = false; report.status = 'FAIL'; report.failureCode = 'WASI_APP_JAR_UNAVAILABLE'; }
    try {
      const finalSource = gitProvenance(repository);
      report.sourceUnchanged = finalSource.workingTreeSha256 === provenance.workingTreeSha256;
      if (!report.sourceUnchanged) { report.status = 'FAIL'; report.failureCode = 'WASI_SOURCE_CHANGED_DURING_RUN'; }
    } catch { report.sourceUnchanged = false; report.status = 'FAIL'; report.failureCode = 'WASI_FINAL_SOURCE_PROVENANCE_UNAVAILABLE'; }
    finalizeAcceptanceReport(report);
    report.finishedAt = new Date().toISOString();
    reportPath = path.join(run, 'report.json'); fs.writeFileSync(reportPath, JSON.stringify(report, null, 2) + '\n', { flag: 'wx', mode: 0o600 });
  }
  return { report, reportPath };
}

export function parseArguments(argv) {
  const defaultRuntime = path.join(repository, '.tools/wasmtime', `${process.platform}-${process.arch}-v51.0.0-python3.12.0/runtime-manifest.json`);
  const options = { allowPaid: false, jar: path.join(repository, 'mini-agent-app/target/mini-agent-app-0.0.1-SNAPSHOT.jar'),
    java: process.env.MINI_AGENT_EVAL_JAVA || path.join(repository, 'mini-agent-desktop/jre/bin', process.platform === 'win32' ? 'java.exe' : 'java'),
    runtimeManifest: defaultRuntime, configFile: path.join(os.homedir(), '.miniagent/config.yml'),
    output: path.join(repository, '.verify/_wasmtime-acceptance') };
  const names = new Map([['--jar', 'jar'], ['--java', 'java'], ['--runtime-manifest', 'runtimeManifest'],
    ['--config', 'configFile'], ['--output', 'output']]); const seen = new Set();
  for (let index = 0; index < argv.length; index++) {
    const flag = argv[index]; assert(!seen.has(flag), 'WASI_ARGUMENT_DUPLICATE'); seen.add(flag);
    if (flag === '--allow-paid') options.allowPaid = true;
    else { assert(names.has(flag) && argv[index + 1] && !argv[index + 1].startsWith('--'), 'WASI_ARGUMENT_INVALID');
      options[names.get(flag)] = path.resolve(argv[++index]); }
  }
  return options;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { const { report, reportPath } = await runWasmtimeAcceptance(parseArguments(process.argv.slice(2)));
    process.stdout.write(`WASMTIME_ACCEPTANCE ${report.status}\nREPORT=${reportPath}\n`); process.exitCode = report.status === 'PASS' ? 0 : 1;
  } catch (error) { process.stderr.write(safeError(error) + '\n'); process.exitCode = 2; }
}
