#!/usr/bin/env node
/**
 * Disposable two-process smoke for shared MySQL/Redis. This proves basic cross-
 * process identity/session persistence and process-loss recovery only; it does
 * not exercise task-claim or stale-worker fencing.
 */
import fs from 'node:fs';
import path from 'node:path';
import net from 'node:net';
import http from 'node:http';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import { setTimeout as delay } from 'node:timers/promises';

const insist = (condition, code) => { if (!condition) throw new Error(code); };
const MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
const MAX_STARTUP_OUTPUT_BYTES = 128 * 1024;

/** Separate account-migration and app-startup databases while binding both to this disposable run. */
export function appSmokeSchemaForRun(runId) {
    insist(typeof runId === 'string' && /^[a-f0-9-]{36}$/.test(runId), 'MULTI_INSTANCE_RUN_ID_INVALID');
    return 'miniagent_data_test_' + crypto.createHash('sha256').update('app-smoke-schema-v1\n' + runId)
        .digest('hex').slice(0, 32);
}

/** Drain both pipes into one bounded tail. Raw output is never written to disk. */
export function createStartupCapture(maxBytes = MAX_STARTUP_OUTPUT_BYTES) {
    insist(Number.isInteger(maxBytes) && maxBytes > 0 && maxBytes <= MAX_STARTUP_OUTPUT_BYTES,
        'MULTI_INSTANCE_CAPTURE_LIMIT_INVALID');
    let tail = Buffer.alloc(0), truncated = false, totalBytes = 0;
    return {
        append(chunk) {
            const bytes = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
            totalBytes = Math.min(Number.MAX_SAFE_INTEGER, totalBytes + bytes.length);
            truncated ||= tail.length + bytes.length > maxBytes;
            tail = Buffer.concat([tail, bytes.subarray(Math.max(0, bytes.length - maxBytes))]);
            if (tail.length > maxBytes) tail = tail.subarray(tail.length - maxBytes);
        },
        snapshot() { return { text: tail.toString('utf8'), truncated, totalBytes, bytes: tail.length }; },
        clear() { tail.fill(0); tail = Buffer.alloc(0); }
    };
}

/** Only fixed classifications and allow-listed exception names escape the private output buffer. */
export function summarizeStartupOutput(capture, secrets = []) {
    const snapshot = capture.snapshot();
    let text = snapshot.text;
    for (const secret of secrets.filter(value => typeof value === 'string' && value.length > 0)) {
        for (const value of [secret, encodeURIComponent(secret), Buffer.from(secret).toString('base64')])
            text = text.split(value).join('[REDACTED]');
    }
    const knownExceptions = ['BeanCreationException', 'UnsatisfiedDependencyException',
        'NoSuchBeanDefinitionException', 'NoUniqueBeanDefinitionException', 'BeanCurrentlyInCreationException',
        'BindException', 'ConfigurationPropertiesBindException', 'InvalidConfigDataPropertyException',
        'FlywayException', 'FlywayMigrateException', 'FlywayValidateException', 'SQLException', 'SQLSyntaxErrorException',
        'SQLIntegrityConstraintViolationException', 'SchemaManagementException', 'JDBCConnectionException',
        'CommunicationsException', 'RedisConnectionFailureException', 'ConnectException',
        'PortInUseException', 'UnsupportedClassVersionError', 'ClassNotFoundException', 'NoClassDefFoundError'];
    const exceptions = knownExceptions.filter(name => new RegExp('\\b' + name + '\\b').test(text));
    const classifications = [
        [/UnsupportedClassVersionError|compiled by a more recent version/, 'JAVA_VERSION_INCOMPATIBLE'],
        [/Unable to access jarfile|Invalid or corrupt jarfile|no main manifest attribute/, 'JAR_LAUNCH_FAILED'],
        [/PortInUseException|Port \d+ was already in use|Address already in use/, 'APP_PORT_IN_USE'],
        [/FlywayValidateException|Validate failed: Migrations have failed validation/, 'DATABASE_MIGRATION_VALIDATION_FAILED'],
        [/FlywayMigrateException|Migration .* failed|Migrations failed/, 'DATABASE_MIGRATION_FAILED'],
        [/SchemaManagementException|Schema-validation:/, 'DATABASE_SCHEMA_VALIDATION_FAILED'],
        [/Table '[A-Za-z0-9_]+' already exists/, 'DATABASE_TABLE_ALREADY_EXISTS'],
        [/Access denied for user/, 'DATABASE_AUTHENTICATION_FAILED'],
        [/CommunicationsException|Communications link failure|JDBCConnectionException/, 'DATABASE_CONNECTION_FAILED'],
        [/RedisConnectionFailureException|Unable to connect to Redis|NOAUTH|WRONGPASS/, 'REDIS_CONNECTION_FAILED'],
        [/NoSuchBeanDefinitionException|No qualifying bean|that could not be found/, 'SPRING_REQUIRED_BEAN_MISSING'],
        [/NoUniqueBeanDefinitionException|expected single matching bean/, 'SPRING_BEAN_AMBIGUOUS'],
        [/BeanCurrentlyInCreationException|dependencies .* form a cycle/, 'SPRING_BEAN_CYCLE'],
        [/ConfigurationPropertiesBindException|Failed to bind properties|InvalidConfigDataPropertyException/, 'APP_CONFIGURATION_INVALID'],
        [/ClassNotFoundException|NoClassDefFoundError/, 'APP_CLASS_UNAVAILABLE'],
        [/APPLICATION FAILED TO START|Application run failed|BeanCreationException|UnsatisfiedDependencyException/, 'SPRING_CONTEXT_STARTUP_FAILED']
    ];
    const failureCodes = classifications.filter(([pattern]) => pattern.test(text)).map(([, code]) => code);
    const beans = ['flywayInitializer', 'flyway', 'entityManagerFactory', 'dataSource', 'redisConnectionFactory',
        'dbActionJournal', 'dbSandboxOperationJournal', 'postJpaSchemaMigrationBarrier',
        'localVmSandboxProviderRegistry', 'sandboxValidationVerifier', 'modelClientFactory']
        .filter(name => text.includes("'" + name + "'") || text.includes('"' + name + '"'));
    const schemaDifferences = [];
    const safeIdentifier = value => /^[A-Za-z_][A-Za-z0-9_]{0,127}$/.test(value || '') ? value : null;
    for (const match of text.matchAll(/Schema-validation: missing table \[([A-Za-z_][A-Za-z0-9_]{0,127})\]/g))
        schemaDifferences.push({ kind: 'MISSING_TABLE', table: match[1] });
    for (const match of text.matchAll(/Schema-validation: missing column \[([A-Za-z_][A-Za-z0-9_]{0,127})\] in table \[([A-Za-z_][A-Za-z0-9_]{0,127})\]/g))
        schemaDifferences.push({ kind: 'MISSING_COLUMN', table: match[2], column: match[1] });
    for (const match of text.matchAll(/Schema-validation: wrong column type encountered in column \[([A-Za-z_][A-Za-z0-9_]{0,127})\] in table \[([A-Za-z_][A-Za-z0-9_]{0,127})\]; found \[([a-zA-Z0-9_(), #.-]{1,100})\], but expecting \[([a-zA-Z0-9_(), #.-]{1,100})\]/g)) {
        if (safeIdentifier(match[1]) && safeIdentifier(match[2]))
            schemaDifferences.push({ kind: 'WRONG_COLUMN_TYPE', table: match[2], column: match[1],
                foundType: match[3], expectedType: match[4] });
    }
    const uniqueSchema = [...new Map(schemaDifferences.map(value => [JSON.stringify(value), value])).values()].slice(0, 16);
    return { failureCodes: failureCodes.length ? failureCodes : ['STARTUP_OUTPUT_UNCLASSIFIED'],
        exceptions, beans, schemaDifferences: uniqueSchema, outputTruncated: snapshot.truncated, capturedBytes: snapshot.totalBytes,
        retainedBytes: snapshot.bytes };
}

export function hashFileStable(filename) {
    const before = fs.statSync(filename, { bigint: true });
    insist(before.isFile(), 'MULTI_INSTANCE_JAR_NOT_REGULAR');
    const hash = crypto.createHash('sha256'), buffer = Buffer.alloc(1024 * 1024);
    const fd = fs.openSync(filename, 'r');
    let length = 0;
    try {
        while (true) {
            const read = fs.readSync(fd, buffer, 0, buffer.length, null);
            if (read === 0) break;
            length += read; hash.update(buffer.subarray(0, read));
        }
    } finally { fs.closeSync(fd); buffer.fill(0); }
    const after = fs.statSync(filename, { bigint: true });
    insist(before.dev === after.dev && before.ino === after.ino && before.size === after.size
        && before.mtimeNs === after.mtimeNs && BigInt(length) === before.size,
    'MULTI_INSTANCE_JAR_CHANGED_DURING_HASH');
    return hash.digest('hex');
}

const aborted = signal => { if (signal?.aborted) throw new Error('MULTI_INSTANCE_CANCELLED'); };
const requestSignal = (signal, timeout) => signal
    ? AbortSignal.any([signal, AbortSignal.timeout(timeout)]) : AbortSignal.timeout(timeout);

export async function waitForAppHealthy(child, port, { timeoutMs, signal, spawnFailed = () => false,
    fetchImpl = fetch, intervalMs = 250 } = {}) {
    const base = `http://127.0.0.1:${port}`, deadline = performance.now() + timeoutMs;
    while (performance.now() < deadline) {
        aborted(signal);
        insist(!spawnFailed() && !processExited(child), 'MULTI_INSTANCE_APP_EXITED_DURING_STARTUP');
        try {
            const response = await fetchImpl(base + '/actuator/health', { redirect: 'error', signal: requestSignal(signal, 1500) });
            const value = await boundedJson(response);
            if (response.ok && value.status === 'UP') return;
        } catch { aborted(signal); }
        await delay(intervalMs, undefined, { signal }).catch(() => aborted(signal));
    }
    throw new Error('MULTI_INSTANCE_HEALTH_TIMEOUT');
}

/** A failed peer cancels the other readiness loop before either can outlive cleanup. */
export async function waitForStartupGroup(checks, controller) {
    let primaryFailure;
    const running = checks.map(check => Promise.resolve().then(check).catch(error => {
        primaryFailure ||= error;
        if (!controller.signal.aborted) controller.abort(new Error('MULTI_INSTANCE_STARTUP_PEER_FAILED'));
        throw error;
    }));
    const results = await Promise.allSettled(running);
    const failure = results.find(result => result.status === 'rejected');
    if (failure) throw primaryFailure || failure.reason;
}

export async function closeServerBounded(server, timeoutMs = 1000) {
    if (!server?.listening) return true;
    const closed = new Promise(resolve => { server.close(() => resolve(true)); server.closeAllConnections?.(); });
    const result = await Promise.race([closed, delay(timeoutMs).then(() => false)]);
    if (!result) server.unref();
    return result;
}

function validateLoopbackPort(value, code) {
    insist(Number.isInteger(value) && value >= 1 && value <= 65535, code);
    return value;
}

export function validateMultiInstanceInputs(input) {
    insist(input && typeof input === 'object', 'MULTI_INSTANCE_INPUT_REQUIRED');
    insist(typeof input.jar === 'string' && path.isAbsolute(input.jar)
        && input.jar.endsWith('.jar'), 'MULTI_INSTANCE_JAR_REQUIRED');
    insist(typeof input.java === 'string' && path.isAbsolute(input.java), 'MULTI_INSTANCE_JAVA_REQUIRED');
    validateLoopbackPort(input.mysqlPort, 'MULTI_INSTANCE_MYSQL_PORT_INVALID');
    validateLoopbackPort(input.redisPort, 'MULTI_INSTANCE_REDIS_PORT_INVALID');
    insist(typeof input.mysqlPassword === 'string' && input.mysqlPassword.length >= 16
        && input.mysqlPassword.length <= 4096, 'MULTI_INSTANCE_MYSQL_CREDENTIAL_REQUIRED');
    insist(typeof input.redisPassword === 'string' && input.redisPassword.length >= 16
        && input.redisPassword.length <= 4096, 'MULTI_INSTANCE_REDIS_CREDENTIAL_REQUIRED');
    insist(typeof input.schema === 'string' && /^miniagent_data_test_[a-f0-9]{32}$/.test(input.schema),
        'MULTI_INSTANCE_DISPOSABLE_SCHEMA_REQUIRED');
    insist(Number.isInteger(input.timeoutMs) && input.timeoutMs >= 30_000 && input.timeoutMs <= 300_000,
        'MULTI_INSTANCE_TIMEOUT_INVALID');
    const jar = fs.realpathSync(input.jar), java = fs.realpathSync(input.java);
    insist(fs.statSync(jar).isFile() && fs.statSync(java).isFile(), 'MULTI_INSTANCE_EXECUTABLE_INVALID');
    return { ...input, jar, java };
}

function safeEnvironment(extra) {
    const allowed = new Set(['path', 'systemroot', 'windir', 'temp', 'tmp', 'lang', 'lc_all']);
    return { ...Object.fromEntries(Object.entries(process.env).filter(([key]) => allowed.has(key.toLowerCase()))), ...extra };
}

function listen(server) {
    return new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(0, '127.0.0.1', () => resolve(server.address().port));
    });
}

async function unusedPort() {
    const server = net.createServer();
    const port = await listen(server);
    await new Promise(resolve => server.close(resolve));
    return port;
}

function processExited(child) { return child && (child.exitCode !== null || child.signalCode !== null); }

async function stopOwnedChild(child, expectedPid, closePromise) {
    if (!child) return true;
    if (!child.pid) {
        if (!processExited(child)) await Promise.race([closePromise || new Promise(resolve => child.once('close', resolve)), delay(1000)]);
        return processExited(child);
    }
    insist(child.pid === expectedPid && Number.isInteger(expectedPid), 'MULTI_INSTANCE_PID_OWNERSHIP_LOST');
    if (processExited(child)) {
        if (closePromise) await Promise.race([closePromise, delay(1000)]);
        return processExited(child);
    }
    if (process.platform === 'win32') {
        const killer = spawn('taskkill.exe', ['/PID', String(expectedPid), '/T', '/F'],
            { shell: false, windowsHide: true, stdio: 'ignore' });
        await Promise.race([new Promise(resolve => { killer.once('close', resolve); killer.once('error', resolve); }), delay(5000)]);
    } else {
        try { process.kill(-expectedPid, 'SIGKILL'); }
        catch (error) { if (error.code !== 'ESRCH') return false; }
    }
    await Promise.race([closePromise || new Promise(resolve => child.once('close', resolve)), delay(5000)]);
    return processExited(child);
}

function record(report, name, detail = {}) { report.checks.push({ name, status: 'PASS', ...detail }); }

async function boundedJson(response) {
    let bytes = 0; const chunks = [];
    for await (const chunk of response.body) {
        bytes += chunk.length;
        insist(bytes <= MAX_RESPONSE_BYTES, 'MULTI_INSTANCE_RESPONSE_TOO_LARGE');
        chunks.push(Buffer.from(chunk));
    }
    try { return JSON.parse(Buffer.concat(chunks).toString('utf8')); }
    catch { throw new Error('MULTI_INSTANCE_RESPONSE_INVALID'); }
}

/** Execute against the currently-running, explicitly disposable loopback services. */
export async function runMultiInstanceAppSmoke(raw, { evidenceDir, runId, signal }) {
    const input = validateMultiInstanceInputs(raw);
    aborted(signal);
    insist(typeof evidenceDir === 'string' && path.isAbsolute(evidenceDir), 'MULTI_INSTANCE_EVIDENCE_REQUIRED');
    insist(typeof runId === 'string' && /^[a-f0-9-]{36}$/.test(runId), 'MULTI_INSTANCE_RUN_ID_INVALID');
    insist(fs.lstatSync(evidenceDir).isDirectory() && !fs.lstatSync(evidenceDir).isSymbolicLink(),
        'MULTI_INSTANCE_EVIDENCE_UNSAFE');
    const evidence = path.join(evidenceDir, 'two-app-processes');
    fs.mkdirSync(evidence, { mode: 0o700 });
    const report = { schemaVersion: 1, mode: 'two-app-processes-shared-mysql-redis', runId,
        startedAt: new Date().toISOString(), appJarSha256: hashFileStable(input.jar),
        databaseSchema: input.schema, checks: [], status: 'FAIL', releaseEligible: false, scope: [
            'cross-process MySQL user and conversation persistence',
            'cross-process Redis-backed session validation and revocation',
            'one application process killed and restarted while its peer remains available',
            'zero external model requests'
        ], excludes: ['task-claim correctness', 'stale-worker fencing', 'database or Redis outage recovery',
            'production TLS, secrets, deployment, HA and backup restore'] };
    const jwtSecret = crypto.randomBytes(48).toString('base64');
    const encryptionKey = crypto.randomBytes(32).toString('base64');
    const dummyKey = 'miniagent-local-multi-instance-no-billing-dummy-key';
    const secrets = [input.mysqlPassword, input.redisPassword, jwtSecret, encryptionKey, dummyKey];
    const controller = new AbortController();
    const onAbort = () => controller.abort(new Error('MULTI_INSTANCE_CANCELLED'));
    signal?.addEventListener('abort', onAbort, { once: true });
    if (signal?.aborted) onAbort();
    const workSignal = controller.signal;
    const captures = new Map(), childError = new Map(), childClose = new Map();
    let childA, childB, trapRequests = 0;
    const trap = http.createServer((request, response) => {
        trapRequests++; request.resume();
        response.writeHead(503, { 'Content-Type': 'application/json' });
        response.end('{"error":"MULTI_INSTANCE_EXTERNAL_MODEL_FORBIDDEN"}');
    });
    try {
    aborted(workSignal);
    const trapPort = await listen(trap), portA = await unusedPort(), portB = await unusedPort();
    insist(portA !== portB, 'MULTI_INSTANCE_PORT_COLLISION');
    const modelBase = `http://127.0.0.1:${trapPort}/v1`;
    const homes = [path.join(evidence, 'replica-a'), path.join(evidence, 'replica-b')];
    for (const home of homes) fs.mkdirSync(home, { mode: 0o700 });
    const childSpec = (home, port) => ({ command: input.java, args: ['-Xmx768m', '-Dfile.encoding=UTF-8',
        `-Duser.home=${home}`, '-jar', input.jar,
        '--spring.profiles.active=dev', '--spring.config.import=', '--server.address=127.0.0.1', `--server.port=${port}`,
        '--spring.lifecycle.timeout-per-shutdown-phase=5s', '--management.endpoint.shutdown.enabled=true',
        '--management.endpoints.web.exposure.include=health,info,shutdown', '--agent.replica.mode=redis',
        '--agent.auth.cloud.base-url=', '--agent.auth.cloud.internal-key=', '--agent.auth.cloud.billing-key=',
        '--agent.auth.cloud.admin-key=', '--agent.auth.registration-enabled=true', '--agent.desktop.enabled=false',
        '--agent.tools.exec-policy=block', '--agent.tools.local-filesystem-access=false',
        '--agent.tools.allow-absolute-write=false', '--agent.mcp.enabled=false', '--agent.memory.vector.enabled=false',
        '--agent.codebase.embedding-enabled=false', '--memory.evolution.enabled=false', '--agent.goals.enabled=false',
        '--agent.browser.evaluate-enabled=false', '--image.gen.pollinations-enabled=false'],
    env: safeEnvironment({ MINI_AGENT_HOME: home, HOME: home, USERPROFILE: home,
        DB_URL: `jdbc:mysql://127.0.0.1:${input.mysqlPort}/${input.schema}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC`,
        DB_USERNAME: 'root', DB_PASSWORD: input.mysqlPassword,
        SPRING_DATA_REDIS_HOST: '127.0.0.1', SPRING_DATA_REDIS_PORT: String(input.redisPort),
        REDIS_PASSWORD: input.redisPassword, JWT_SECRET: jwtSecret, MODEL_CONFIG_ENCRYPTION_KEY: encryptionKey,
        LLM_API_KEY: dummyKey, LLM_BASE_URL: modelBase, LLM_MODEL: 'local-no-billing-multi-instance-smoke',
        CLOUD_AUTH_BASE_URL: '', ACCOUNT_BASE_URL: '', ACCOUNT_INTERNAL_KEY: '', MEMORY_SERVICE_BASE_URL: '',
        MEMORY_EVOLUTION_ENABLED: 'false', MINI_AGENT_MODELS_DIR: path.join(home, 'disabled-models'),
        PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD: '1', PLAYWRIGHT_BROWSERS_PATH: path.join(home, 'disabled-browsers') }) });
    const start = (home, port) => spawn(input.java, childSpec(home, port).args, {
        cwd: home, env: childSpec(home, port).env, shell: false, windowsHide: true,
        detached: process.platform !== 'win32', stdio: ['ignore', 'pipe', 'pipe']
    });
    const launch = (name, home, port) => {
        aborted(workSignal);
        const child = start(home, port); childError.set(child, null);
        childClose.set(child, new Promise(resolve => child.once('close', resolve)));
        const capture = createStartupCapture();
        captures.set(child, { name, capture });
        child.stdout.on('data', chunk => capture.append(chunk));
        child.stderr.on('data', chunk => capture.append(chunk));
        child.once('error', () => childError.set(child, true));
        return child;
    };
    const waitHealthy = (child, port) => waitForAppHealthy(child, port, { timeoutMs: input.timeoutMs,
        signal: workSignal, spawnFailed: () => childError.get(child) });
    const api = async (port, route, { method = 'GET', body, bearer } = {}) => {
        let response;
        try {
            aborted(workSignal);
            response = await fetch(`http://127.0.0.1:${port}${route}`, { method, redirect: 'error',
                signal: requestSignal(workSignal, 10_000), headers: { ...(bearer ? { Authorization: `Bearer ${bearer}` } : {}),
                    ...(body ? { 'Content-Type': 'application/json' } : {}) }, ...(body ? { body: JSON.stringify(body) } : {}) });
            return { status: response.status, value: await boundedJson(response) };
        } catch (error) { aborted(workSignal); throw new Error(error?.message === 'MULTI_INSTANCE_RESPONSE_TOO_LARGE'
            ? error.message : 'MULTI_INSTANCE_API_UNAVAILABLE'); }
    };
    const ok = async (port, route, options) => {
        const result = await api(port, route, options);
        insist(result.status >= 200 && result.status < 300 && result.value?.success === true,
            'MULTI_INSTANCE_API_FAILED_' + route.split('/')[2]?.replace(/[^a-z0-9]/gi, '_').toUpperCase());
        return result.value;
    };
        childA = launch('a', homes[0], portA); childB = launch('b', homes[1], portB);
        await waitForStartupGroup([() => waitHealthy(childA, portA), () => waitHealthy(childB, portB)], controller);
        record(report, 'two-independent-app-processes-healthy', { ports: [portA, portB] });

        const username = 'multi-' + crypto.randomBytes(12).toString('hex');
        const password = crypto.randomBytes(32).toString('base64url');
        secrets.push(password);
        const registered = await ok(portA, '/api/users', { method: 'POST', body: { username, password,
            displayName: 'Disposable multi-instance acceptance' } });
        const userId = registered.data?.userId, tokenA = registered.data?.token;
        insist(Number.isSafeInteger(userId) && typeof tokenA === 'string' && tokenA.length > 20,
            'MULTI_INSTANCE_REGISTER_INVALID');
        record(report, 'mysql-registration-on-process-a');

        const login = await ok(portB, '/api/tokens', { method: 'POST', body: { username, password } });
        const tokenB = login.data?.token;
        insist(login.data?.userId === userId && typeof tokenB === 'string' && tokenB.length > 20,
            'MULTI_INSTANCE_MYSQL_USER_NOT_SHARED');
        const crossSession = await ok(portB, '/api/tokens/current', { bearer: tokenA });
        insist(crossSession.data?.authenticated === true && crossSession.data?.userId === userId,
            'MULTI_INSTANCE_REDIS_SESSION_NOT_SHARED');
        record(report, 'mysql-user-and-redis-session-shared-across-processes');

        const created = await ok(portA, '/api/conversations', { method: 'POST', bearer: tokenA });
        const sessionId = created.data?.sessionId;
        insist(typeof sessionId === 'string' && /^[A-Za-z0-9_-]{12,100}$/.test(sessionId), 'MULTI_INSTANCE_SESSION_CREATE_FAILED');
        const conversation = await ok(portB, '/api/conversations/' + encodeURIComponent(sessionId), { bearer: tokenB });
        insist(conversation.data && conversation.data.id === sessionId, 'MULTI_INSTANCE_CONVERSATION_NOT_SHARED');
        record(report, 'mysql-conversation-shared-across-processes');

        await ok(portB, '/api/tokens', { method: 'DELETE', bearer: tokenA });
        const revoked = await ok(portA, '/api/tokens/current', { bearer: tokenA });
        insist(revoked.data?.authenticated === false, 'MULTI_INSTANCE_REDIS_REVOCATION_NOT_SHARED');
        record(report, 'redis-session-revocation-shared-across-processes');

        const oldPid = childA.pid;
        insist(await stopOwnedChild(childA, oldPid), 'MULTI_INSTANCE_PROCESS_A_KILL_UNCONFIRMED');
        record(report, 'process-a-killed-and-exit-confirmed');
        const afterKill = await ok(portB, '/api/conversations/' + encodeURIComponent(sessionId), { bearer: tokenB });
        insist(afterKill.data?.id === sessionId, 'MULTI_INSTANCE_PEER_FAILED_AFTER_PROCESS_LOSS');
        record(report, 'process-b-kept-serving-shared-state-after-a-killed');

        childA = launch('a-restarted', homes[0], portA);
        await waitHealthy(childA, portA);
        const recoveredLogin = await ok(portA, '/api/tokens', { method: 'POST', body: { username, password } });
        insist(recoveredLogin.data?.userId === userId && typeof recoveredLogin.data?.token === 'string',
            'MULTI_INSTANCE_MYSQL_STATE_NOT_RECOVERED_AFTER_RESTART');
        const recoveredSession = await ok(portA, '/api/tokens/current', { bearer: tokenB });
        insist(recoveredSession.data?.authenticated === true && recoveredSession.data?.userId === userId,
            'MULTI_INSTANCE_REDIS_SESSION_NOT_RECOVERED_AFTER_RESTART');
        const recoveredConversation = await ok(portA, '/api/conversations/' + encodeURIComponent(sessionId),
            { bearer: recoveredLogin.data.token });
        insist(recoveredConversation.data?.id === sessionId, 'MULTI_INSTANCE_CONVERSATION_NOT_RECOVERED_AFTER_RESTART');
        record(report, 'process-a-restarted-and-recovered-mysql-redis-state');
        insist(trapRequests === 0, 'MULTI_INSTANCE_UNEXPECTED_MODEL_REQUEST');
        record(report, 'zero-external-model-requests');
        report.status = 'PASS';
    } catch (error) {
        report.failureCode = /^[A-Z][A-Z0-9_]+$/.test(error?.message) ? error.message : 'MULTI_INSTANCE_UNEXPECTED_FAILURE';
    } finally {
        controller.abort(new Error('MULTI_INSTANCE_WORK_FINISHED'));
        signal?.removeEventListener('abort', onAbort);
        let cleanupOkay = true;
        for (const child of [childA, childB]) {
            if (!child) continue;
            const pid = child.pid;
            try { if (!(await stopOwnedChild(child, pid, childClose.get(child)))) cleanupOkay = false; }
            catch { cleanupOkay = false; }
        }
        if (!(await closeServerBounded(trap))) cleanupOkay = false;
        report.startupDiagnostics = [...captures.entries()].map(([child, { name, capture }]) => ({ replica: name,
            exitCode: Number.isInteger(child.exitCode) ? child.exitCode : null,
            spawnFailed: Boolean(childError.get(child)), ...summarizeStartupOutput(capture, secrets) }));
        for (const { capture } of captures.values()) capture.clear();
        report.modelRequests = trapRequests;
        report.processesExited = [childA, childB].every(child => !child || processExited(child));
        if (!cleanupOkay || !report.processesExited) {
            report.status = 'FAIL'; report.failureCode = 'MULTI_INSTANCE_PROCESS_CLEANUP_FAILED';
        }
        try {
            report.finalAppJarSha256 = hashFileStable(input.jar);
            report.jarUnchanged = report.appJarSha256 === report.finalAppJarSha256;
            if (!report.jarUnchanged) { report.status = 'FAIL'; report.failureCode = 'MULTI_INSTANCE_JAR_CHANGED'; }
        } catch {
            report.status = 'FAIL'; report.jarUnchanged = false; report.failureCode = 'MULTI_INSTANCE_JAR_READ_FAILED';
        }
        report.finishedAt = new Date().toISOString();
        fs.writeFileSync(path.join(evidence, 'report.json'), JSON.stringify(report, null, 2) + '\n', { flag: 'wx', mode: 0o600 });
    }
    return report;
}
