import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

// Run the real chat SSE handlers with a small DOM substitute. No browser or npm
// dependencies are needed: node scripts/test-chat-terminal.mjs
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const chat = path.join(root, 'mini-agent-app/src/main/resources/static/js/chat');

class Element {
    constructor(tag = 'div') {
        this.tagName = tag.toUpperCase();
        this.children = [];
        this.parentNode = null;
        this.className = '';
        this.style = {};
        this.dataset = {};
        this._html = '';
        this._text = '';
        this.classList = {
            contains: name => this.className.split(/\s+/).includes(name),
            add: (...names) => { this.className = [...new Set([...this.className.split(/\s+/).filter(Boolean), ...names])].join(' '); },
            remove: (...names) => { this.className = this.className.split(/\s+/).filter(name => !names.includes(name)).join(' '); },
            toggle: (name, force) => {
                const on = force === undefined ? !this.classList.contains(name) : !!force;
                this.classList[on ? 'add' : 'remove'](name);
                return on;
            }
        };
    }
    set innerHTML(value) { this.children.forEach(child => { child.parentNode = null; }); this.children = []; this._text = ''; this._html = String(value); }
    get innerHTML() { return this._html + this._text + this.children.map(child => child.innerHTML).join(''); }
    set textContent(value) { this.innerHTML = ''; this._text = String(value); }
    get textContent() { return this._text + this.children.map(child => child.textContent).join(''); }
    get parentElement() { return this.parentNode; }
    get isConnected() { return true; }
    setAttribute(name, value) { this[name] = String(value); }
    getAttribute(name) { return this[name] ?? null; }
    appendChild(child) { child.remove(); this.children.push(child); child.parentNode = this; return child; }
    append(...children) { children.forEach(child => this.appendChild(child)); }
    insertBefore(child, ref) { child.remove(); const index = this.children.indexOf(ref); assert.ok(index >= 0); this.children.splice(index, 0, child); child.parentNode = this; }
    remove() { if (this.parentNode) { const siblings = this.parentNode.children; siblings.splice(siblings.indexOf(this), 1); this.parentNode = null; } }
    removeAttribute(name) { if (name.startsWith('data-')) delete this.dataset[name.slice(5)]; else delete this[name]; }
    matches(selector) { return selector.startsWith('.') && selector.slice(1).split('.').every(name => this.classList.contains(name)); }
    querySelectorAll(selector) { return this.children.flatMap(child => [...(selector.split(',').some(s => child.matches(s.trim())) ? [child] : []), ...child.querySelectorAll(selector)]); }
    querySelector(selector) { return this.querySelectorAll(selector)[0] || null; }
    closest(selector) { for (let el = this; el; el = el.parentNode) if (el.matches(selector)) return el; return null; }
    scrollTo() {}
}

function createHarness() {
    const ids = new Map();
    const timers = new Map();
    let timerId = 0;
    const context = vm.createContext({
        console, TextDecoder, URL, Date, Intl,
        document: {
            readyState: 'loading',
            getElementById: id => { if (!ids.has(id)) ids.set(id, new Element()); return ids.get(id); },
            createElement: tag => new Element(tag),
            createTextNode: value => { const el = new Element(); el.textContent = value; return el; },
            querySelectorAll: () => [],
            addEventListener() {}
        },
        localStorage: { getItem: () => null, setItem() {} },
        window: {},
        setTimeout: (fn, delay = 0) => { timers.set(++timerId, { fn, delay }); return timerId; },
        clearTimeout: id => timers.delete(id),
        setInterval: () => ++timerId,
        clearInterval() {},
        fetch: async () => ({ ok: true, json: async () => ({ success: true }) }),
        onInputChange() {}, bindLightbox() {}, stopPolling() {}, removeTaskRunningHint() {}, renderUserEchoIfNeeded() {},
        renderMD: text => String(text), renderMDStreaming: text => String(text),
        splitStreamingMarkdown: text => ({ frozen: '', tail: text }), dropLeadBlanks: text => text,
        esc: text => String(text), escQ: text => String(text)
    });
    for (const filename of ['01-core.js', '07-permission.js', '10-stream.js', '11-send.js', '14a-inspector.js']) {
        vm.runInContext(fs.readFileSync(path.join(chat, filename), 'utf8'), context, { filename });
    }
    context.__inspectorRefreshCount = 0;
    vm.runInContext('refreshInspector = function () { __inspectorRefreshCount++; };', context);
    vm.runInContext("currentId = 'regression-session'; isStreaming = true; taskIsActive = true; taskRunningSessionId = currentId; turnStartedAt = Date.now() - 1000; turnFinishedAt = 0;", context);
    const bot = new Element();
    bot.className = 'bot-body streaming';
    const row = new Element();
    row.className = 'bot-row';
    row.appendChild(bot);
    return {
        context, bot,
        inspectorRefreshCount: () => context.__inspectorRefreshCount,
        flushPaint() {
            for (const [id, timer] of [...timers]) {
                if (timer.delay > 200) continue;
                timers.delete(id);
                timer.fn();
            }
        }
    };
}

function continuationStatusResponse(harness, overrides = {}) {
    const progress = JSON.parse(JSON.stringify(harness.bot._taskProgressSnapshot));
    Object.assign(progress, overrides);
    return { ok: true, status: 200, headers: { get: () => 'application/json' },
        json: async () => ({ success: true, data: { running: false, progress } }) };
}

{
    const h = createHarness();
    await consume(h, [
        event('user', '开始一个新任务'),
        event('task_outcome', JSON.stringify({ status: 'FAILURE', reason: 'PLAN_VALIDATION_FAILED' }))
    ]);

    assert.equal(h.inspectorRefreshCount(), 2);
    console.log('PASS: user-start and terminal chat SSE refresh the full inspector independently of trace SSE');
}

function event(name, data) {
    return `event: ${name}\n${String(data).split('\n').map(line => `data: ${line}`).join('\n')}\n\n`;
}

async function consume(harness, chunks, reconnectAttempt = 0) {
    let index = 0;
    const reader = {
        async read() {
            while (index < chunks.length) {
                const chunk = chunks[index++];
                if (typeof chunk === 'function') { await chunk(); continue; }
                return { value: Buffer.from(chunk), done: false };
            }
            return { done: true };
        }
    };
    await harness.context.consumeStream(reader, harness.bot, 'regression-session', reconnectAttempt);
    return harness.bot.querySelector('.answer-stream');
}

{
    const h = createHarness(), refreshes = [];
    h.context.scheduleInspectorMemoryRefresh = sid => refreshes.push(sid);
    await consume(h, [event('token', '已保存你的偏好'), event('end', '已保存你的偏好')]);
    assert.deepEqual(refreshes, ['regression-session']);
    console.log('PASS: completing a chat refreshes persisted preferences even without a trace stream');
}

for (const answerFirst of [true, false]) {
    const h = createHarness();
    const nodes = event('todo', JSON.stringify({ items: [{ id: 1, content: '核验来源', status: 'completed' }] }));
    const token = event('token', '今日动态已核验');
    await consume(h, answerFirst ? [token, () => h.flushPaint(), nodes, event('end', '今日动态已核验')]
        : [nodes, token, event('end', '今日动态已核验')]);
    assert.ok(h.bot.children.indexOf(h.bot.querySelector('.todo-panel'))
        < h.bot.children.indexOf(h.bot.querySelector('.answer-stream')));
    assert.equal(h.bot.querySelectorAll('.todo-panel').length, 1);
    console.log('PASS: task card precedes its answer when ' + (answerFirst ? 'tokens arrive first' : 'nodes arrive first'));
}

{
    const h = createHarness();
    const makeHistoricalBody = () => {
        const row = new Element(); row.className = 'bot-row';
        const body = new Element(); body.className = 'bot-body';
        const answer = new Element(); answer.className = 'answer-stream'; answer.textContent = '相同问题的回复';
        body.appendChild(answer); row.appendChild(body); return body;
    };
    const first = makeHistoricalBody(), second = makeHistoricalBody();
    // JSON round-trip models the server response after a process restart.
    const turns = JSON.parse(JSON.stringify([
        { id: 41, progress: { executionId: 'exec-first', status: 'SUCCESS', summary: '查询并核验来源', items: [
            { id: 1, content: '首轮查询来源', status: 'completed' }
        ] } },
        { id: 42, progress: { executionId: 'exec-second', status: 'FAILURE', summary: '生成并验证页面', currentNodeId: 2,
            currentProgress: { executionId: 'exec-second', version: 8, nodeId: 2, stage: '运行检查', message: '检查脚本已启动', completed: 2, total: 4, unit: '项' }, items: [
            { id: 1, content: '第二轮生成页面', status: 'completed' },
            { id: 2, content: '第二轮验证页面', status: 'blocked' }
        ] } }
    ]));
    h.context.restoreTaskProgress(first, turns[0]); h.context.restoreTaskProgress(second, turns[1]);
    h.context.restoreTaskProgress(first, turns[0]); // idempotent rerender must not duplicate cards
    assert.equal(first.closest('.bot-row').dataset.chatTaskId, '41');
    assert.equal(second.closest('.bot-row').dataset.chatTaskId, '42');
    assert.equal(first.dataset.executionId, 'exec-first');
    assert.equal(second.dataset.executionId, 'exec-second');
    assert.equal(first.querySelectorAll('.todo-panel').length, 1);
    assert.equal(first.querySelector('.todo-task-summary').textContent, '查询并核验来源');
    assert.equal(second.querySelector('.todo-task-summary').textContent, '生成并验证页面');
    assert.equal(first.querySelector('.todo-current-node').hidden, true);
    assert.equal(second.querySelector('.todo-current-title').textContent, '第二轮验证页面');
    assert.equal(second.querySelector('.todo-current-detail').textContent, '运行检查 · 检查脚本已启动');
    assert.equal(second.querySelector('.todo-current-progress').querySelector('.todo-progress-fill').style.width, '50%');
    assert.equal(first.querySelectorAll('.todo-item').length, 0);
    assert.equal(second.querySelectorAll('.todo-item').length, 0);
    assert.equal(second.querySelector('.todo-progress-title').textContent, '任务执行失败');
    assert.ok(first.children.indexOf(first.querySelector('.todo-panel')) < first.children.indexOf(first.querySelector('.answer-stream')));
    assert.ok(second.children.indexOf(second.querySelector('.todo-panel')) < second.children.indexOf(second.querySelector('.answer-stream')));
    assert.doesNotMatch(first.textContent, /第二轮/); assert.doesNotMatch(second.textContent, /首轮/);
    console.log('PASS: reload preserves per-turn summary/current-node state without duplicating the DAG in chat');
}

{
    const h = createHarness();
    h.context.restoreTaskProgress(h.bot, { id: 43, progress: { status: 'WAITING', items: [
        { id: 1, content: '曾经等待确认的历史节点', status: 'awaiting_confirm' }
    ] } });
    assert.equal(h.bot.querySelector('.todo-confirm-btn'), null);
    assert.match(h.bot.querySelector('.todo-progress-title').textContent, /等待你的操作/);
    console.log('PASS: historical approval nodes are read only and cannot approve a different current task');
}

const ask = () => event('permission_ask', JSON.stringify({
    tool: 'exec_command', display: 'node verify-ui.js', grantToken: 'test-token',
    expiresAt: Date.now() + 60_000
}));
for (const backToA of [false, true]) {
    const h = createHarness();
    await consume(h, [
        () => vm.runInContext("currentId = 'other-session'; window._msgLoadEpoch = 1; isStreaming = true; taskIsActive = true; taskRunningSessionId = currentId;", h.context),
        ...(backToA ? [() => vm.runInContext("currentId = 'regression-session'; window._msgLoadEpoch = 2; taskRunningSessionId = currentId;", h.context)] : []),
        event('task_outcome', JSON.stringify({ status: 'SUCCESS' })), event('end', '旧会话答复')
    ]);
    assert.equal(vm.runInContext('isStreaming', h.context), true);
    assert.equal(vm.runInContext('taskIsActive', h.context), true);
    assert.equal(h.bot.querySelector('.answer-stream'), null);
    console.log('PASS: late SSE terminal event cannot finish ' + (backToA ? 'a newer navigation to the same session' : 'another conversation'));
}
{
    const h = createHarness();
    let rejectPost;
    h.context.fetch = () => new Promise((resolve, reject) => { rejectPost = reject; });
    const pending = h.context.sendChatPost('原会话任务', 'regression-session', [], [], h.bot, null);
    vm.runInContext("currentId = 'other-session'; window._msgLoadEpoch = 1; isStreaming = true; taskIsActive = true; taskRunningSessionId = currentId;", h.context);
    rejectPost(new Error('original POST failed after navigation')); await pending;
    assert.equal(vm.runInContext('isStreaming', h.context), true);
    assert.equal(h.bot.textContent, '');
    console.log('PASS: late POST rejection cannot unlock the newly selected conversation');
}
const finalAnswer = '已生成虚拟仿真交互页面。\n\n[查看 HTML 文件](awsim_virtual_sim_ui.html)';

{
    const h = createHarness();
    const submitted = [];
    h.context.fetch = async (url, options) => {
        submitted.push({ url, body: JSON.parse(options.body) });
        return { ok: true, status: 200, json: async () => ({ success: true }) };
    };
    await consume(h, [ask(), async () => { await h.context.alwaysAllowAskTool(); }, event('end', finalAnswer)]);
    assert.equal(submitted.length, 1);
    assert.equal(submitted[0].body.action, 'grant_ask_and_always');
    assert.equal(submitted[0].body.grantToken, 'test-token');
    assert.equal(submitted[0].body.tool, 'exec_command');
    assert.equal(h.bot.querySelector('.permission-request-status')?.textContent,
        '已记录批准，执行前仍会核验工具和权限状态。');
    console.log('PASS: standing approval and the waiting invocation use one token-bound request');
}

{
    const h = createHarness();
    const answer = await consume(h, [
        ask(),
        async () => {
            assert.equal(vm.runInContext('pendingAskTool', h.context), 'exec_command');
            await h.context.grantAskTool();
            assert.equal(vm.runInContext('pendingAskTool', h.context), null);
        },
        event('token', '授权后的回复正文'),
        () => {
            h.flushPaint();
            assert.equal(h.bot.querySelector('.answer-stream')?.innerHTML, '授权后的回复正文');
        },
        event('end', finalAnswer)
    ]);
    assert.equal(answer?.innerHTML, finalAnswer);
    assert.ok(answer.classList.contains('has-content'));
    assert.equal(h.bot.querySelector('.task-status-card'), null);
    assert.equal(h.bot.querySelector('.permission-request-status')?.textContent, '已记录批准，执行前仍会核验工具和权限状态。');
    console.log('PASS: approval clears the pending tool, resumes tokens, and preserves the final SSE answer');
}

{
    const h = createHarness();
    const answer = await consume(h, [
        event('token', '正在整理查询结果'),
        () => h.flushPaint(),
        ask(),
        () => {
            const card = h.bot.querySelector('.permission-request-card');
            const stream = h.bot.querySelector('.answer-stream');
            assert.ok(card && stream);
            assert.ok(h.bot.children.indexOf(card) < h.bot.children.indexOf(stream),
                'a late authorization card must move ahead of an already-created answer');
        },
        async () => { await h.context.grantAskTool(); },
        event('token', '授权后继续完成任务'),
        event('end', finalAnswer)
    ]);
    const card = h.bot.querySelector('.permission-request-card');
    assert.ok(h.bot.children.indexOf(card) < h.bot.children.indexOf(answer),
        'terminal answer must remain below the authorization card');
    assert.equal(card.querySelector('.permission-request-status')?.textContent,
        '已记录批准，执行前仍会核验工具和权限状态。');
    console.log('PASS: authorization card stays before the final answer when it arrives after streamed text');
}

{
    const h = createHarness();
    const answer = await consume(h, [ask(), event('end', finalAnswer)]);
    assert.equal(answer?.innerHTML, finalAnswer);
    assert.equal(vm.runInContext('pendingAskTool', h.context), null);
    assert.ok(h.bot.querySelector('.permission-request-card').classList.contains('closed'));
    console.log('PASS: final SSE text overrides an outstanding local approval flag');
}

{
    const h = createHarness();
    const answer = await consume(h, [event('token', '完整流式回复'), event('end', '')]);
    assert.equal(answer?.innerHTML, '完整流式回复');
    console.log('PASS: an empty terminal frame retains a nonempty streamed answer');
}

{
    const h = createHarness();
    const answer = await consume(h, [event('end', '')]);
    assert.match(answer?.innerHTML || '', /没有生成最终回复/);
    assert.ok(answer.classList.contains('has-content'));
    assert.equal(h.bot.querySelector('.task-status-card'), null);
    console.log('PASS: an empty terminal answer receives an explicit fallback');
}

{
    const h = createHarness();
    const answer = await consume(h, [ask(), event('end', '')]);
    assert.match(answer?.innerHTML || '', /没有生成最终回复/);
    assert.ok(answer.classList.contains('has-content'));
    assert.equal(h.bot.querySelector('.task-status-card'), null);
    assert.equal(vm.runInContext('pendingAskTool', h.context), null);
    assert.equal(vm.runInContext('pendingAskGrantToken', h.context), null);
    assert.ok(h.bot.querySelector('.permission-request-card').classList.contains('closed'));
    assert.match(h.bot.querySelector('.permission-request-status')?.textContent || '', /任务已结束/);
    console.log('PASS: an empty terminal answer with pending approval has a fallback and closes the approval card');
}

{
    const h = createHarness();
    const answer = await consume(h, [event('error', '生成页面失败：服务连接断开')]);
    assert.match(answer?.innerHTML || '', /生成页面失败：服务连接断开/);
    assert.ok(answer.classList.contains('has-content'), 'a terminal error must remain visible without a status card');
    assert.equal(h.bot.querySelector('.task-status-card'), null);
    console.log('PASS: terminal errors without streamed tokens remain visible in the reply');
}

{
    const h = createHarness();
    const steps = [];
    for (let index = 0; index < 12; index++) {
        steps.push({ stepType: 'TOOL_CALL', toolName: 'exec_command', toolArgs: '{"command":"node verify-ui.js"}' });
        steps.push({ stepType: index % 3 === 2 ? 'TOOL_ERROR' : 'TOOL_RESULT', toolName: 'exec_command', status: index % 3 === 2 ? 'FAILURE' : 'SUCCESS', content: index % 3 === 2 ? 'Exit code: 1' : 'OK' });
    }
    const html = h.context.buildInspectorToolRows(steps);
    assert.match(html, /失败 4 次 · 共调用 12 次/);
    assert.equal((html.match(/次调用 · 失败/g) || []).length, 4);
    assert.equal((html.match(/次调用 · 成功/g) || []).length, 8);
    console.log('PASS: tool summaries distinguish 4 failures from 12 total calls');
}

{
    const h = createHarness();
    const steps = [];
    for (let index = 0; index < 3; index++) {
        steps.push({ stepType: 'TOOL_CALL', toolName: 'write_file', status: 'RUNNING', toolArgs: JSON.stringify({ path: 'ui.html', append: index > 0 }) });
        steps.push({ stepType: 'TOOL_RESULT', toolName: 'write_file', status: 'SUCCESS', content: 'OK' });
    }
    const tools = h.context.buildInspectorToolRows(steps, {
        taskRunning: false,
        executionStatus: 'SUCCESS'
    });
    assert.match(tools, /调用 3 次/);
    assert.doesNotMatch(tools, /重试/);
    const taskSteps = h.context.buildInspectorStepRows(steps, { status: 'SUCCESS' }, false);
    assert.match(taskSteps, /没有拆分为独立交付步骤/);
    assert.doesNotMatch(taskSteps, /保存 HTML 页面/);
    console.log('PASS: repeated tool calls stay in tool history and are not presented as task deliverables');
}

{
    const h = createHarness();
    await consume(h, [
        event('subgoal', JSON.stringify({ text: '模型正在分析任务', done: 1, total: 3 })),
        () => assert.equal(h.bot.querySelector('.task-status-card'), null),
        event('end', '普通答复，无拆分步骤。')
    ]);
    assert.equal(h.bot.querySelector('.todo-panel'), null);
    assert.equal(h.bot.querySelector('.task-status-card'), null);
    console.log('PASS: loop subgoals and direct replies never create a generic status card');
}

{
    const h = createHarness();
    const nodes = [
        { id: 1, content: '分析任务需求', status: 'completed' },
        { id: 2, content: '整理与分类照片', status: 'in_progress' },
        { id: 3, content: '生成相册', status: 'pending' }
    ];
    const todo = items => event('todo', JSON.stringify({ items }));
    await consume(h, [
        todo(nodes),
        () => {
            assert.match(h.bot.querySelector('.todo-progress-title').textContent, /正在执行：整理与分类照片/);
            assert.equal(h.bot.querySelector('.todo-current-title').textContent, '整理与分类照片');
            assert.equal(h.bot.querySelectorAll('.todo-item').length, 0);
            assert.equal(h.bot.querySelectorAll('.insp-dag-list').length, 0);
        },
        todo(nodes.map((item, index) => ({ ...item, status: index < 2 ? 'completed' : 'in_progress' }))),
        () => assert.equal(h.bot.querySelector('.todo-current-title').textContent, '生成相册'),
        todo(nodes.map(item => ({ ...item, status: 'completed' }))),
        event('end', '相册已生成。')
    ]);
    assert.equal(h.bot.querySelector('.todo-current-node').hidden, true);
    assert.equal(h.bot.querySelectorAll('.todo-item').length, 0);
    assert.equal(h.bot.querySelectorAll('.todo-panel').length, 1);
    assert.equal(h.bot.querySelector('.task-status-card'), null);
    console.log('PASS: DAG snapshots drive only current-node progress in chat, leaving the full graph to the inspector');
}

{
    const h = createHarness();
    const nodes = [
        { id: 1, content: '分析任务需求', status: 'in_progress' },
        { id: 2, content: '整理与分类照片', status: 'pending' }
    ];
    await consume(h, [
        event('todo', JSON.stringify({ executionId: 'exec-progress', version: 0,
            summary: '读取并整理照片', currentNodeId: 1, items: nodes })),
        event('execution_progress', JSON.stringify({ executionId: 'exec-progress', version: 1, nodeId: 1,
            stage: '读取照片', message: '已识别 238 张', completed: 238, total: 300, unit: '张' })),
        event('task_summary', JSON.stringify({ executionId: 'exec-progress', version: 2, summary: '读取、分类并整理 300 张照片' })),
        event('task_summary', JSON.stringify({ executionId: 'exec-progress', version: 1, summary: '不应覆盖的新摘要' })),
        event('task_summary', JSON.stringify({ executionId: 'stale-exec', version: 3, summary: '其他任务摘要' })),
        () => {
            const progress = h.bot.querySelector('.todo-current-progress');
            assert.equal(progress.hidden, false);
            assert.equal(progress.dataset.stage, '读取照片');
            assert.equal(h.bot.querySelector('.todo-current-detail').textContent, '读取照片 · 已识别 238 张');
            assert.equal(progress.querySelector('.todo-progress-fill').style.width, '79%');
            assert.equal(h.bot.querySelector('.todo-task-summary').textContent, '读取、分类并整理 300 张照片');
        },
        event('execution_progress', JSON.stringify({ executionId: 'stale-exec', version: 2, nodeId: 1,
            message: '过期任务数据', completed: 10, total: 20 })),
        event('execution_progress', JSON.stringify({ executionId: 'exec-progress', version: 3, nodeId: 2,
            message: '其他节点数据', completed: 10, total: 20 })),
        event('execution_progress', JSON.stringify({ executionId: 'exec-progress', version: 3, nodeId: 1,
            stage: '分类照片', message: '正在整理已识别的图片' })),
        () => {
            assert.equal(h.bot.querySelector('.todo-current-detail').textContent, '分类照片 · 正在整理已识别的图片');
            assert.equal(h.bot.querySelector('.todo-current-progress').hidden, true);
        },
        event('execution_progress', JSON.stringify({ executionId: 'exec-progress', version: 4, nodeId: 1,
            message: '超界数据', completed: 301, total: 300 })),
        event('end', '处理完毕。')
    ]);
    assert.equal(h.bot.querySelector('.todo-current-title').textContent, '分析任务需求');
    assert.equal(h.bot.querySelector('.todo-current-detail').textContent, '分类照片 · 正在整理已识别的图片');
    assert.equal(h.bot.querySelector('.todo-current-progress').hidden, true);
    assert.equal(h.bot.querySelector('.todo-current-progress').querySelector('.todo-progress-fill').style.width, '79%');
    assert.equal(h.bot.querySelectorAll('.todo-item').length, 0);
    assert.equal(h.bot.querySelector('.todo-task-summary').textContent, '读取、分类并整理 300 张照片');
    console.log('PASS: structured progress is bound to its execution and current node; stale or malformed updates cannot overwrite it');
}

{
    const h = createHarness();
    await consume(h, [
        event('todo', JSON.stringify({ items: [
            { id: 1, content: '分析需求', status: 'completed' },
            { id: 2, content: '生成页面', status: 'in_progress' },
            { id: 3, content: '旧方案', status: 'cancelled' }
        ] })),
        event('error', '用户停止执行')
    ]);
    assert.equal(h.bot.querySelector('.todo-progress-title').textContent, '任务已停止');
    assert.equal(h.bot.querySelector('.todo-current-node').hidden, false);
    assert.equal(h.bot.querySelector('.todo-current-title').textContent, '生成页面');
    assert.equal(h.bot.querySelectorAll('.todo-item').length, 0);
    console.log('PASS: stopped execution exposes the resumable current node without copying graph statuses into chat');
}

{
    const h = createHarness();
    const answer = await consume(h, [
        event('thinking', '检查所需权限'), ask(),
        event('todo', JSON.stringify({ items: [
            { id: 1, content: '执行已准备的命令', status: 'in_progress' }
        ] })),
        event('task_outcome', JSON.stringify({ status: 'WAITING', reason: 'PERM_ASK' })),
        event('end', '')
    ]);
    assert.match(answer.innerHTML, /等待你的操作/);
    assert.equal(h.bot.dataset.taskStatus, 'WAITING');
    assert.equal(h.bot.dataset.taskReason, 'PERM_ASK');
    assert.equal(vm.runInContext('pendingAskTool', h.context), 'exec_command');
    assert.equal(vm.runInContext('pendingAskGrantToken', h.context), 'test-token');
    assert.ok(!h.bot.querySelector('.permission-request-card').classList.contains('closed'));
    assert.notEqual(h.bot.querySelector('.permission-request-actions').hidden, true);
    assert.match(h.bot.querySelector('.think-label').textContent, /等待你的操作/);
    assert.match(h.bot.querySelector('.todo-progress-title').textContent, /等待你的操作/);
    assert.doesNotMatch(h.bot.querySelector('.think-label').textContent, /已完成/);
    console.log('PASS: WAITING preserves the valid approval card and never displays completion');
}

{
    const h = createHarness();
    const answer = await consume(h, [
        event('thinking', '需要补充信息'),
        event('user_question', JSON.stringify({ question: '选择出行日期', options: ['明天', '后天'] })),
        event('task_outcome', JSON.stringify({ status: 'WAITING', reason: 'USER_QUESTION' })),
        event('end', '等待你选择日期。')
    ]);
    assert.equal(answer.innerHTML, '等待你选择日期。');
    assert.ok(h.bot.querySelector('.user-question-card'));
    assert.equal(h.bot.dataset.taskStatus, 'WAITING');
    assert.match(h.bot.querySelector('.think-label').textContent, /等待你的操作/);
    console.log('PASS: WAITING retains the in-chat user question');
}

for (const [status, reason, expected, transport] of [
    ['CANCELED', 'CANCELLED', '已取消', 'end'],
    ['FAILURE', 'MAX_ITERATIONS', '失败', 'end'],
    ['FAILURE', 'OUTCOME_UNKNOWN', '失败', 'error'],
    ['SUCCESS', 'SUCCESS', '已完成', 'end']
]) {
    const h = createHarness();
    await consume(h, [
        event('thinking', '处理中'), ask(),
        event('task_outcome', JSON.stringify({ status, reason })),
        event(transport, status === 'SUCCESS' ? '产物已保存。' : '本轮已结束。')
    ]);
    assert.equal(h.bot.dataset.taskStatus, status);
    assert.match(h.bot.querySelector('.think-label').textContent, new RegExp(expected));
    assert.equal(vm.runInContext('pendingAskTool', h.context), null);
    assert.ok(h.bot.querySelector('.permission-request-card').classList.contains('closed'));
    if (status !== 'SUCCESS') assert.doesNotMatch(h.bot.querySelector('.think-label').textContent, /已完成/);
    console.log(`PASS: ${status}/${reason} displays ${expected} on ${transport} and settles stale approvals`);
}

for (const partialAnswer of ['部分结果，尚未完成', '']) {
    const h = createHarness();
    const answer = await consume(h, [
        event('thinking', '任务尚在处理'),
        ...(partialAnswer ? [event('token', partialAnswer)] : [])
    ], 3);
    assert.equal(h.bot.dataset.taskStatus, 'INCOMPLETE');
    assert.match(h.bot.querySelector('.think-label').textContent, /未完成/);
    assert.doesNotMatch(h.bot.querySelector('.think-label').textContent, /已完成|已取消/);
    if (partialAnswer) assert.equal(answer.innerHTML, partialAnswer);
    else assert.match(answer.innerHTML, /连接多次中断/);
    console.log(`PASS: exhausted reconnect without a terminal frame is incomplete ${partialAnswer ? 'with' : 'without'} a partial answer`);
}

{
    const h = createHarness();
    const answer = await consume(h, [
        event('todo', JSON.stringify({ items: [
            { id: 1, content: '检索今日飞郑州航班', status: 'completed' },
            { id: 2, content: '核验候选航班可订性', status: 'in_progress' }
        ] })),
        event('task_outcome', JSON.stringify({ status: 'FAILURE', reason: 'OUTCOME_UNKNOWN' })),
        event('error', "点击结果尚未确认：Error {\nmessage='Timeout 2000ms exceeded.\nstack='TimeoutError\n at ProgressController.run (C:\\Users\\abc\\private.js:12:2)")
    ]);
    assert.doesNotMatch(answer.innerHTML, /ProgressController|C:\\Users|stack=|TimeoutError/);
    assert.match(answer.innerHTML, /工具执行日志/);
    assert.match(h.bot.querySelector('.todo-progress-title').textContent, /结果待核验/);
    assert.equal(h.bot.querySelector('.todo-current-title').textContent, '核验候选航班可订性');
    assert.equal(h.bot.querySelectorAll('.todo-item').length, 0);
    assert.ok(h.bot.querySelector('.outcome-review-open'));
    console.log('PASS: screenshot click failure hides driver stacks and shows a review action instead of misleading continue state');
}

{
    const h = createHarness();
    const body = new Element(); body.className = 'bot-body';
    h.context.historicalReviewBody = body;
    vm.runInContext(`restoreTaskProgress(historicalReviewBody, { progress: { executionId: 'old-exec',
        status: 'FAILURE', reason: 'OUTCOME_UNKNOWN', items: [{ id: 1, content: '核验航班', status: 'blocked' }] } });`, h.context);
    assert.equal(body.dataset.taskReason, 'OUTCOME_UNKNOWN');
    assert.match(body.querySelector('.todo-progress-title').textContent, /待核验/);
    assert.equal(body.querySelector('.todo-current-title').textContent, '核验航班');
    assert.equal(body.querySelectorAll('.todo-item').length, 0);
    assert.ok(body.querySelector('.outcome-review-open'));
    console.log('PASS: reloaded unknown task retains review status and explicit recovery entry');
}

{
    const h = createHarness(), requests = [], echoes = [], alerts = [];
    const historyWrites = [];
    h.context.confirmBody = h.bot;
    h.context.alert = text => alerts.push(text);
    h.context.renderUserMsg = text => echoes.push(text);
    h.context.addMsgToConv = (...args) => historyWrites.push(args);
    h.context.renderBotMsg = () => { throw new Error('confirmation must reuse the existing bot row'); };
    vm.runInContext(`isStreaming = false; renderTaskProgress(confirmBody, [
        { id: 1, content: '核验原有文件', status: 'awaiting_confirm' }
    ], { executionId: 'exec-confirm', version: 12, summary: '改造并验收联机游戏',
        currentNodeId: '1', status: 'WAITING', allowConfirm: true });`, h.context);
    const originalCard = h.bot.querySelector('.todo-panel');
    const oldAnswer = new Element(); oldAnswer.className = 'answer-stream';
    oldAnswer.textContent = '请确认后继续'; h.bot.appendChild(oldAnswer);
    h.context.fetch = async (url, options = {}) => {
        requests.push({ url, options });
        if (options.method !== 'POST') return continuationStatusResponse(h);
        let used = false;
        return { ok: true, headers: { get: () => 'text/event-stream' }, body: { getReader: () => ({ async read() {
            if (used) return { done: true };
            used = true;
            return { done: false, value: Buffer.from(
                event('todo', JSON.stringify({ executionId: 'exec-confirm', version: 13,
                    summary: '改造并验收联机游戏', currentNodeId: '1', items: [
                        { id: 1, content: '核验原有文件', status: 'completed' }
                    ] })) + event('task_outcome', JSON.stringify({ status: 'SUCCESS', executionId: 'exec-confirm' }))
                    + event('end', '联机改造已验收')) };
        } }) } };
    };
    await h.context.confirmTodoAndContinue(1, h.bot);
    assert.equal(requests.length, 2);
    assert.match(requests[0].url, /\/task$/);
    assert.equal(requests[0].options.cache, 'no-store');
    assert.equal(requests[0].options.headers.Accept, 'application/json');
    assert.match(requests[1].url, /\/todos\/1\/continue$/);
    assert.equal(requests[1].options.method, 'POST');
    assert.deepEqual(JSON.parse(requests[1].options.body), { executionId: 'exec-confirm', version: 12 });
    assert.equal(echoes.length, 0);
    assert.equal(historyWrites.length, 0);
    assert.deepEqual(alerts, []);
    assert.equal(h.bot.querySelector('.todo-panel'), originalCard);
    assert.equal(h.bot.querySelectorAll('.todo-panel').length, 1);
    assert.equal(h.bot.querySelector('.todo-task-summary').textContent, '改造并验收联机游戏');
    assert.equal(h.bot.querySelector('.answer-stream').innerHTML, '联机改造已验收');
    console.log('PASS: confirming resumes the typed execution in the original card without a synthetic user message');
}

{
    const h = createHarness(), alerts = [], requests = [];
    let statusReads = 0;
    h.context.confirmBody = h.bot; h.context.alert = text => alerts.push(text);
    vm.runInContext(`isStreaming = false; renderTaskProgress(confirmBody, [
        { id: 1, content: '检查文件', status: 'awaiting_confirm' }
    ], { executionId: 'exec-conflict', version: 8, status: 'WAITING', allowConfirm: true });`, h.context);
    const originalCard = h.bot.querySelector('.todo-panel');
    h.context.fetch = async (url, options = {}) => {
        requests.push({ url, options });
        if (options.method !== 'POST') {
            return continuationStatusResponse(h, { version: ++statusReads === 1 ? 8 : 9 });
        }
        return { ok: false, status: 409, headers: { get: () => 'application/json' },
            text: async () => JSON.stringify({ message: '任务版本已变化' }) };
    };
    await h.context.confirmTodoAndContinue(1, h.bot);
    assert.equal(h.bot.querySelector('.todo-panel'), originalCard);
    assert.equal(h.bot.querySelectorAll('.todo-panel').length, 1);
    assert.match(alerts[0], /任务版本已变化/);
    assert.equal(requests.filter(request => request.options.method === 'POST').length, 1);
    assert.equal(statusReads, 2);
    assert.equal(h.bot.dataset.taskProgressVersion, '9');
    assert.equal(vm.runInContext('isStreaming', h.context), false);
    console.log('PASS: rejected continuation preserves the existing card and unlocks confirmation controls');
}

{
    const h = createHarness(), requests = []; let release;
    h.context.confirmBody = h.bot; h.context.alert = () => {};
    vm.runInContext(`isStreaming = false; renderTaskProgress(confirmBody, [
        { id: 1, content: '核验原有文件', status: 'awaiting_confirm' }
    ], { executionId: 'exec-double', version: 12, status: 'WAITING', allowConfirm: true });`, h.context);
    h.context.fetch = async (url, options = {}) => {
        requests.push({ url, options });
        if (options.method !== 'POST') return continuationStatusResponse(h);
        return await new Promise(resolve => { release = resolve; });
    };
    const first = h.context.confirmTodoAndContinue(1, h.bot);
    await new Promise(resolve => setImmediate(resolve));
    await h.context.confirmTodoAndContinue(1, h.bot);
    assert.equal(requests.length, 2);
    assert.equal(requests.filter(request => request.options.method === 'POST').length, 1);
    release({ ok: false, status: 409, headers: { get: () => 'application/json' },
        text: async () => JSON.stringify({ message: '已处理' }) });
    await first;
    assert.equal(requests.length, 3);
    assert.equal(requests.filter(request => request.options.method === 'POST').length, 1);
    assert.equal(h.bot.querySelectorAll('.todo-panel').length, 1);
    assert.equal(vm.runInContext('isStreaming', h.context), false);
    console.log('PASS: repeated confirmation clicks issue only one continuation request');
}

{
    const h = createHarness();
    h.context.confirmBody = h.bot;
    vm.runInContext(`renderTaskProgress(confirmBody, [
        { id: 1, content: '当前确认步骤', status: 'awaiting_confirm' }
    ], { executionId: 'exec-versioned', version: 12, summary: '原目标', status: 'WAITING' });
    confirmBody._resumeExistingTask = true;`, h.context);
    const originalCard = h.bot.querySelector('.todo-panel');
    await consume(h, [
        event('todo', JSON.stringify({ executionId: 'exec-versioned', version: 11,
            summary: '旧版本不应覆盖', items: [{ id: 1, content: '旧步骤', status: 'completed' }] })),
        event('todo', JSON.stringify({ executionId: 'other-execution', version: 999,
            summary: '其他目标不应覆盖', items: [{ id: 1, content: '错误步骤', status: 'completed' }] })),
        () => {
            assert.equal(h.bot.querySelector('.todo-panel'), originalCard);
            assert.equal(h.bot.querySelector('.todo-task-summary').textContent, '原目标');
            assert.equal(h.bot.querySelector('.todo-current-title').textContent, '当前确认步骤');
        },
        event('todo', JSON.stringify({ executionId: 'exec-versioned', version: 13,
            summary: '原目标', items: [{ id: 1, content: '当前确认步骤', status: 'completed' }] })),
        event('task_outcome', JSON.stringify({ status: 'SUCCESS', executionId: 'exec-versioned' })),
        event('end', '已完成')
    ]);
    assert.equal(h.bot.querySelector('.todo-panel'), originalCard);
    assert.equal(h.bot.querySelectorAll('.todo-panel').length, 1);
    assert.equal(h.bot.dataset.taskProgressVersion, '13');
    console.log('PASS: resumed execution rejects stale and foreign DAG snapshots before updating the original card');
}

{
    const h = createHarness(), alerts = [], requests = [];
    h.context.confirmBody = h.bot; h.context.alert = text => alerts.push(text);
    vm.runInContext(`isStreaming = false; renderTaskProgress(confirmBody, [
        { id: 1, content: '待确认节点', status: 'awaiting_confirm' }
    ], { executionId: 'exec-not-sse', version: 4, status: 'WAITING', allowConfirm: true });`, h.context);
    const originalCard = h.bot.querySelector('.todo-panel');
    const answer = new Element(); answer.className = 'answer-stream';
    answer.textContent = '已有验收结果'; h.bot.appendChild(answer);
    h.context.fetch = async (url, options = {}) => {
        requests.push({ url, options });
        if (options.method !== 'POST') return continuationStatusResponse(h);
        return { ok: true, status: 200, headers: { get: () => 'application/json' },
            text: async () => JSON.stringify({ message: '请求未启动，请重试' }),
            body: { getReader: () => { throw new Error('JSON cannot be read as SSE'); } } };
    };
    await h.context.confirmTodoAndContinue(1, h.bot);
    assert.equal(h.bot.querySelector('.todo-panel'), originalCard);
    assert.equal(h.bot.querySelector('.answer-stream'), answer);
    assert.equal(answer.textContent, '已有验收结果');
    assert.equal(h.bot.dataset.taskStatus, 'WAITING');
    assert.equal(requests.length, 3);
    assert.equal(requests.filter(request => request.options.method === 'POST').length, 1);
    assert.equal(vm.runInContext('isStreaming', h.context), false);
    assert.match(alerts[0], /请求未启动/);
    console.log('PASS: a non-SSE continuation response preserves the original answer and card without false completion');
}
