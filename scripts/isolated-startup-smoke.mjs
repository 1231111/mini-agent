#!/usr/bin/env node
/**
 * One-shot packaged desktop smoke. No Maven, existing instance, operator home or
 * provider credentials are used. It never sends a chat/task request. Evidence is
 * retained under a newly created .verify/isolated-startup-* directory.
 */
import fs from 'node:fs';
import path from 'node:path';
import net from 'node:net';
import http from 'node:http';
import crypto from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { compareFlywayMigrationSets, discoverJarMigrationVersions, parseDesktopBaselineVersion,
    parseFlywayHistoryOutput } from './flyway-migration-set.mjs';

const repository = fs.realpathSync(path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..'));
const requireThat = (condition, code) => { if (!condition) throw new Error(code); };
const MAX_BYTES = 2 * 1024 * 1024;
const DUMMY_KEY = 'smoke-no-billing-dummy-key-never-use-with-a-provider';
const SMOKE_MODEL = 'isolated-smoke-no-model';

export function parseStartupSmokeArguments(argv) {
    const result = { timeoutMs: 120_000, billingMode: 'byok' };
    for (let i = 0; i < argv.length; i++) {
        if (argv[i] === '--help') return { help: true };
        const key = { '--jar': 'jar', '--java': 'java', '--timeout-ms': 'timeoutMs', '--billing-mode': 'billingMode' }[argv[i]];
        requireThat(key && argv[i + 1] && !argv[i + 1].startsWith('--'), 'SMOKE_INVALID_ARGUMENTS');
        result[key] = argv[++i];
    }
    requireThat(result.billingMode === 'byok' || result.billingMode === 'account', 'SMOKE_INVALID_BILLING_MODE');
    requireThat(typeof result.jar === 'string', 'SMOKE_JAR_REQUIRED');
    result.jar = fs.realpathSync(result.jar);
    requireThat(fs.statSync(result.jar).isFile() && result.jar.endsWith('.jar'), 'SMOKE_INVALID_JAR');
    result.timeoutMs = Number(result.timeoutMs);
    requireThat(Number.isInteger(result.timeoutMs) && result.timeoutMs >= 30_000 && result.timeoutMs <= 300_000,
        'SMOKE_INVALID_TIMEOUT');
    const bundledJava = path.join(repository, 'mini-agent-desktop/jre/bin', process.platform === 'win32' ? 'java.exe' : 'java');
    result.java ??= fs.existsSync(bundledJava) ? bundledJava : 'java';
    if (result.java === 'java') {
        try {
            const command = process.platform === 'win32' ? 'where.exe' : 'which';
            result.java = execFileSync(command, ['java'], { encoding: 'utf8', windowsHide: true })
                .split(/\r?\n/).map(value => value.trim()).find(Boolean);
        } catch { throw new Error('SMOKE_JAVA_NOT_FOUND'); }
    }
    try { result.java = fs.realpathSync(result.java); }
    catch { throw new Error('SMOKE_INVALID_JAVA'); }
    requireThat(fs.statSync(result.java).isFile(), 'SMOKE_INVALID_JAVA');
    result.jarTool = path.join(path.dirname(result.java), process.platform === 'win32' ? 'jar.exe' : 'jar');
    requireThat(fs.existsSync(result.jarTool) && fs.statSync(result.jarTool).isFile(), 'SMOKE_JAR_TOOL_NOT_FOUND');
    return result;
}

/** This smoke disables account services; do not confuse that branch with BYOK. */
export function assertLocalQuotaContract(quota, billingMode) {
    requireThat(billingMode === 'byok' || billingMode === 'account', 'SMOKE_INVALID_BILLING_MODE');
    requireThat(quota?.available === true && quota.availableTokens === null
        && quota.usedTokens === 0 && quota.reservedTokens === 0, 'SMOKE_LOCAL_QUOTA_CONTRACT_FAILED');
    if (billingMode === 'byok') {
        requireThat(quota.source === 'byok' && quota.dailyLimitTokens === null
            && typeof quota.message === 'string' && quota.message.includes('API Key')
            && quota.message.includes('模型提供商'), 'SMOKE_BYOK_QUOTA_CONTRACT_FAILED');
    } else {
        requireThat(quota.source === 'none' && quota.dailyLimitTokens === 0,
            'SMOKE_ACCOUNT_LOCAL_QUOTA_CONTRACT_FAILED');
    }
    return { billingMode, source: quota.source, available: true, availableTokens: null,
        dailyLimitTokens: quota.dailyLimitTokens, usedTokens: 0, reservedTokens: 0,
        scope: billingMode === 'byok' ? 'provider-key-quota-display-contract-only'
            : 'account-mode-without-configured-account-service' };
}

/** Save only a synthetic credential in the newly registered isolated user's settings. */
export async function configureStartupSmokeModel(api, { billingMode, modelBase }) {
    requireThat(billingMode === 'byok' || billingMode === 'account', 'SMOKE_INVALID_BILLING_MODE');
    let endpoint;
    try { endpoint = new URL(modelBase); } catch { throw new Error('SMOKE_MODEL_TRAP_INVALID'); }
    requireThat(endpoint.protocol === 'http:' && endpoint.hostname === '127.0.0.1'
        && endpoint.port !== '' && endpoint.pathname === '/v1' && !endpoint.username
        && !endpoint.password && !endpoint.search && !endpoint.hash, 'SMOKE_MODEL_TRAP_INVALID');
    const initial = (await api('/api/model')).value;
    if (billingMode === 'byok') {
        requireThat(initial.current?.configurationValid === false && initial.current.hasApiKey === false
            && initial.current.apiKeySource === 'none' && initial.current.baseUrl === ''
            && initial.current.modelName === '', 'SMOKE_BYOK_MUST_NOT_INHERIT_GLOBAL_KEY');
        requireThat(typeof initial.defaultPreset === 'string' && initial.defaultPreset.length > 0
            && initial.customBaseUrlAllowed === true, 'SMOKE_USER_MODEL_CONFIGURATION_UNAVAILABLE');
        const saved = (await api('/api/model', { method: 'PUT', body: {
            presetId: initial.defaultPreset, baseUrl: modelBase, modelName: SMOKE_MODEL,
            apiKey: DUMMY_KEY, contextWindowTokens: 8192
        } })).value;
        requireThat(saved.success === true && saved.customBaseUrlRejected === false
            && saved.current?.configurationValid === true && saved.current.apiKeySource === 'user',
            'SMOKE_USER_MODEL_SAVE_FAILED');
    }
    const model = billingMode === 'byok' ? (await api('/api/model')).value : initial;
    requireThat(model.success === true && model.current?.configurationValid === true
        && model.current.hasApiKey === true && model.current.modelName === SMOKE_MODEL
        && String(model.current.baseUrl).replace(/\/$/, '') === modelBase
        && model.current.apiKeySource === (billingMode === 'byok' ? 'user' : 'global'),
        'SMOKE_MODEL_MUST_USE_LOCAL_TRAP');
    if (billingMode === 'byok') {
        requireThat(model.current.hasCustomApiKey === true && model.current.customBaseUrl === modelBase
            && model.current.customModelName === SMOKE_MODEL && model.current.contextWindowTokens === 8192
            && model.current.customContextWindowTokens === 8192
            && typeof model.current.apiKeyMasked === 'string' && model.current.apiKeyMasked.length > 0
            && !JSON.stringify(model).includes(DUMMY_KEY), 'SMOKE_USER_MODEL_READBACK_FAILED');
    }
    return { billingMode, providerKeyConfigured: true, apiKeySource: model.current.apiKeySource,
        userConfigurationSaved: billingMode === 'byok' };
}

function isolatedEnvironment(extra) {
    const allowed = new Set(['path', 'systemroot', 'windir', 'temp', 'tmp', 'lang', 'lc_all']);
    return { ...Object.fromEntries(Object.entries(process.env).filter(([key]) => allowed.has(key.toLowerCase()))), ...extra };
}

async function listen(server) {
    await new Promise((resolve, reject) => { server.once('error', reject); server.listen(0, '127.0.0.1', resolve); });
    return server.address().port;
}

async function unusedPort() {
    const server = net.createServer();
    const port = await listen(server);
    await new Promise(resolve => server.close(resolve));
    return port;
}

async function fileDigest(file) {
    const hash = crypto.createHash('sha256');
    for await (const chunk of fs.createReadStream(file)) hash.update(chunk);
    return hash.digest('hex');
}

async function boundedJson(response) {
    const chunks = []; let size = 0;
    for await (const chunk of response.body) {
        size += chunk.length;
        requireThat(size <= MAX_BYTES, 'SMOKE_RESPONSE_TOO_LARGE');
        chunks.push(Buffer.from(chunk));
    }
    try { return JSON.parse(Buffer.concat(chunks).toString('utf8')); }
    catch { throw new Error('SMOKE_INVALID_JSON'); }
}

async function stopChild(child) {
    if (!child?.pid || child.exitCode !== null || child.signalCode !== null) return;
    const exited = new Promise(resolve => child.once('exit', resolve));
    if (process.platform === 'win32') {
        const killer = spawn('taskkill', ['/PID', String(child.pid), '/T', '/F'],
            { windowsHide: true, shell: false, stdio: 'ignore' });
        await Promise.race([new Promise(resolve => { killer.once('exit', resolve); killer.once('error', resolve); }), delay(5000)]);
    } else child.kill('SIGTERM');
    await Promise.race([exited, delay(4000)]);
    if (child.exitCode === null && child.signalCode === null) {
        child.kill('SIGKILL');
        await Promise.race([exited, delay(1000)]);
    }
    requireThat(child.exitCode !== null || child.signalCode !== null, 'SMOKE_PROCESS_CLEANUP_FAILED');
}

async function artifactMigrationSet(configuration, evidence) {
    let listing;
    try {
        listing = execFileSync(configuration.jarTool, ['tf', configuration.jar],
            { encoding: 'utf8', windowsHide: true, timeout: 30_000, maxBuffer: 16 * 1024 * 1024 });
    } catch { throw new Error('SMOKE_JAR_MIGRATION_SCAN_FAILED'); }
    const discovered = discoverJarMigrationVersions(listing.split(/\r?\n/));
    requireThat(discovered.versions.length > 0, 'SMOKE_JAR_MIGRATIONS_NOT_FOUND');

    const inspectionRoot = path.join(evidence, 'artifact-inspection');
    fs.mkdirSync(inspectionRoot, { mode: 0o700 });
    try {
        execFileSync(configuration.jarTool,
            ['xf', configuration.jar, 'BOOT-INF/classes/application-desktop.yml'],
            { cwd: inspectionRoot, windowsHide: true, timeout: 30_000, stdio: 'ignore' });
    } catch { throw new Error('SMOKE_JAR_DESKTOP_CONFIG_EXTRACTION_FAILED'); }
    const desktopConfiguration = path.join(inspectionRoot, 'BOOT-INF/classes/application-desktop.yml');
    requireThat(fs.existsSync(desktopConfiguration) && fs.statSync(desktopConfiguration).isFile(),
        'SMOKE_JAR_DESKTOP_CONFIG_MISSING');
    const baseline = parseDesktopBaselineVersion(fs.readFileSync(desktopConfiguration, 'utf8'));
    requireThat(baseline, 'SMOKE_FLYWAY_BASELINE_UNAVAILABLE');
    const expected = compareFlywayMigrationSets(discovered.versions, baseline, [], discovered.duplicates);
    requireThat(discovered.duplicates.length === 0, 'SMOKE_JAR_MIGRATION_VERSION_DUPLICATE');
    fs.writeFileSync(path.join(evidence, 'artifact-migrations.json'),
        JSON.stringify({ baselineVersion: baseline, jarMigrationVersions: discovered.versions,
            expectedDatabaseVersions: expected.expectedVersions, duplicateVersions: discovered.duplicates }, null, 2) + '\n',
        { flag: 'wx', mode: 0o600 });
    return { baselineVersion: baseline, jarMigrationVersions: discovered.versions,
        expectedDatabaseVersions: expected.expectedVersions, duplicateVersions: discovered.duplicates };
}

async function inspectMigrations(configuration, home, env, evidence, artifactMigrations) {
    const sql = `SELECT 'SMOKE_FLYWAY_HISTORY_BEGIN' AS marker;
        SELECT 'SMOKE_FLYWAY_ROW|' || COALESCE(CAST("version" AS VARCHAR), '') || '|'
            || COALESCE("type", '') || '|' || CASE WHEN "success" THEN '1' ELSE '0' END AS marker
        FROM "flyway_schema_history" ORDER BY "installed_rank";
        SELECT 'SMOKE_FLYWAY_HISTORY_END' AS marker;`;
    const url = `jdbc:h2:file:${path.join(home, 'data/miniagent').replaceAll('\\', '/')};MODE=MySQL;IFEXISTS=TRUE;ACCESS_MODE_DATA=r`;
    const args = ['-Dloader.main=org.h2.tools.Shell', '-cp', configuration.jar,
        'org.springframework.boot.loader.launch.PropertiesLauncher', '-url', url, '-user', 'sa', '-password', '', '-sql', sql];
    const child = spawn(configuration.java, args, { cwd: home, env, windowsHide: true, shell: false,
        stdio: ['ignore', 'pipe', 'pipe'] });
    let output = '', tooLarge = false, timedOut = false;
    const consume = chunk => { output += chunk.toString('utf8'); if (Buffer.byteLength(output) > MAX_BYTES) { tooLarge = true; child.kill(); } };
    child.stdout.on('data', consume); child.stderr.on('data', consume);
    const timer = setTimeout(() => { timedOut = true; child.kill(); }, 30_000);
    let exitCode;
    try {
        exitCode = await new Promise((resolve, reject) => { child.once('error', reject); child.once('exit', resolve); });
    } finally { clearTimeout(timer); await stopChild(child); }
    fs.writeFileSync(path.join(evidence, 'migration-check.log'), output, { flag: 'wx', mode: 0o600 });
    requireThat(!tooLarge && !timedOut && exitCode === 0
        && output.includes('SMOKE_FLYWAY_HISTORY_BEGIN') && output.includes('SMOKE_FLYWAY_HISTORY_END')
        && !/Exception|Error:/.test(output), 'SMOKE_MIGRATION_HISTORY_READ_FAILED');
    const actual = compareFlywayMigrationSets(artifactMigrations.jarMigrationVersions,
        artifactMigrations.baselineVersion, parseFlywayHistoryOutput(output), artifactMigrations.duplicateVersions);
    fs.writeFileSync(path.join(evidence, 'migration-set-comparison.json'),
        JSON.stringify({ ...actual, source: 'jar-migrations-vs-fresh-flyway-history' }, null, 2) + '\n',
        { flag: 'wx', mode: 0o600 });
    return { ...actual, source: 'jar-migrations-vs-fresh-flyway-history' };
}

async function run(configuration) {
    const verify = path.join(repository, '.verify');
    fs.mkdirSync(verify, { recursive: true });
    requireThat(!fs.lstatSync(verify).isSymbolicLink() && fs.realpathSync(verify) === verify, 'SMOKE_UNSAFE_EVIDENCE_ROOT');
    const evidence = fs.mkdtempSync(path.join(verify, 'isolated-startup-'));
    const home = path.join(evidence, 'agent-home'), userHome = path.join(evidence, 'runtime-home');
    fs.mkdirSync(home); fs.mkdirSync(userHome);
    const report = { schemaVersion: 1, mode: 'isolated-offline-startup', startedAt: new Date().toISOString(),
        targetArtifact: configuration.jar, targetSha256: await fileDigest(configuration.jar), evidence,
        isolatedHome: home, billingMode: configuration.billingMode, artifactMigrations: null,
        checks: [], status: 'FAILED', modelRequests: 0,
        excludes: ['real-LLM-quality', 'cloud-account-billing', 'MySQL', 'Redis', 'Milvus', 'native-desktop', 'exec', 'production-egress'] };
    let child, token, token2, spawnError, gracefulShutdown = false, artifactMigrations;
    const trap = http.createServer((request, response) => {
        report.modelRequests++;
        request.resume();
        response.writeHead(503, { 'Content-Type': 'application/json' });
        response.end('{"error":"SMOKE_MODEL_REQUEST_FORBIDDEN"}');
    });
    const trapPort = await listen(trap), port = await unusedPort();
    const modelBase = `http://127.0.0.1:${trapPort}/v1`, base = `http://127.0.0.1:${port}`;
    const env = isolatedEnvironment({ MINI_AGENT_HOME: home, HOME: userHome, USERPROFILE: userHome,
        JWT_SECRET: crypto.randomBytes(48).toString('base64'), MODEL_CONFIG_ENCRYPTION_KEY: crypto.randomBytes(32).toString('base64'),
        LLM_API_KEY: DUMMY_KEY, LLM_BASE_URL: modelBase, LLM_MODEL: SMOKE_MODEL,
        CLOUD_AUTH_BASE_URL: '', ACCOUNT_BASE_URL: '', ACCOUNT_INTERNAL_KEY: '', MEMORY_SERVICE_BASE_URL: '',
        MEMORY_EVOLUTION_ENABLED: 'false', MINI_AGENT_MODELS_DIR: path.join(home, 'disabled-models'),
        PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD: '1', PLAYWRIGHT_BROWSERS_PATH: path.join(home, 'disabled-browsers') });
    const args = ['-Xmx768m', '-Dfile.encoding=UTF-8', `-Duser.home=${userHome}`, '-jar', configuration.jar,
        '--spring.profiles.active=desktop', '--spring.config.import=', '--server.address=127.0.0.1', `--server.port=${port}`,
        '--spring.lifecycle.timeout-per-shutdown-phase=5s', '--management.endpoint.shutdown.enabled=true',
        '--management.endpoints.web.exposure.include=health,info,shutdown', '--agent.auth.cloud.base-url=',
        '--agent.auth.cloud.internal-key=', '--agent.auth.cloud.billing-key=', '--agent.auth.cloud.admin-key=',
        '--agent.auth.registration-enabled=true', `--agent.quota.billing-mode=${configuration.billingMode}`,
        '--agent.desktop.enabled=false', '--agent.tools.exec-policy=block',
        '--agent.tools.local-filesystem-access=false', '--agent.tools.allow-absolute-write=false', '--agent.mcp.enabled=false',
        '--agent.memory.vector.enabled=false', '--agent.codebase.embedding-enabled=false', '--agent.memory.service.base-url=',
        '--memory.evolution.enabled=false', '--agent.goals.enabled=false', '--agent.browser.evaluate-enabled=false',
        '--image.gen.pollinations-enabled=false', '--logging.level.org.flywaydb=INFO'];
    const api = async (route, { method = 'GET', body, bearer = token, acceptFailure = false } = {}) => {
        const response = await fetch(base + route, { method, redirect: 'error', signal: AbortSignal.timeout(10_000),
            headers: { ...(bearer ? { Authorization: `Bearer ${bearer}` } : {}), ...(body ? { 'Content-Type': 'application/json' } : {}) },
            ...(body ? { body: JSON.stringify(body) } : {}) });
        const value = await boundedJson(response);
        if (!acceptFailure) requireThat(response.ok && value?.success === true, `SMOKE_API_FAILED_${route.split('/')[2]?.toUpperCase() ?? 'REQUEST'}`);
        return { status: response.status, value };
    };
    const check = (name, detail = {}) => report.checks.push({ name, status: 'PASS', ...detail });
    try {
        artifactMigrations = await artifactMigrationSet(configuration, evidence);
        report.artifactMigrations = artifactMigrations;
        const stdout = fs.openSync(path.join(evidence, 'backend-console.log'), 'wx', 0o600);
        try { child = spawn(configuration.java, args, { cwd: home, env, windowsHide: true, shell: false, stdio: ['ignore', stdout, stdout] }); }
        finally { fs.closeSync(stdout); }
        child.on('error', error => { spawnError = error; });
        const deadline = performance.now() + configuration.timeoutMs;
        let healthy = false;
        while (performance.now() < deadline) {
            requireThat(!spawnError && child.exitCode === null && child.signalCode === null, 'SMOKE_BACKEND_EXITED');
            try {
                const response = await fetch(base + '/actuator/health', { redirect: 'error', signal: AbortSignal.timeout(1000) });
                healthy = response.ok && (await boundedJson(response)).status === 'UP';
            } catch { /* Fresh Hibernate baseline and Flyway migrations may still be running. */ }
            if (healthy) break;
            await delay(200);
        }
        requireThat(healthy, 'SMOKE_HEALTH_TIMEOUT');
        check('packaged-jar-health-up');
        const cloud = (await api('/api/auth/cloud-status', { bearer: null })).value;
        requireThat(cloud.data?.enabled === false, 'SMOKE_CLOUD_MUST_BE_DISABLED');
        check('cloud-account-disabled');
        const anonymousQuota = await api('/api/me/token-quota', { bearer: null, acceptFailure: true });
        requireThat(anonymousQuota.status === 401, 'SMOKE_QUOTA_REQUIRES_LOGIN');
        check('quota-rejects-anonymous');
        const credentials = { username: 'smoke-' + crypto.randomBytes(6).toString('hex'), password: crypto.randomBytes(24).toString('base64url'),
            displayName: 'Isolated startup smoke' };
        const registered = (await api('/api/users', { method: 'POST', body: credentials, bearer: null })).value;
        requireThat(Number.isSafeInteger(registered.data?.userId) && typeof registered.data?.token === 'string', 'SMOKE_REGISTRATION_FAILED');
        check('local-registration');
        const login = (await api('/api/tokens', { method: 'POST', body: credentials, bearer: null })).value;
        token = login.data?.token;
        requireThat(login.data?.userId === registered.data.userId && typeof token === 'string' && token.length > 20, 'SMOKE_LOGIN_FAILED');
        check('local-password-login');
        const quota = (await api('/api/me/token-quota')).value.data;
        check('local-quota-view', assertLocalQuotaContract(quota, configuration.billingMode));
        check('model-config-pinned-to-local-no-billing-trap',
            await configureStartupSmokeModel(api, { billingMode: configuration.billingMode, modelBase }));
        const session = (await api('/api/conversations', { method: 'POST' })).value.data?.sessionId;
        requireThat(typeof session === 'string' && /^[A-Za-z0-9_-]+$/.test(session), 'SMOKE_SESSION_FAILED');
        const workspace = (await api(`/api/conversations/${session}/workspace`)).value.data;
        requireThat(typeof workspace?.defaultPath === 'string' && path.relative(home, workspace.defaultPath)
            && !path.relative(home, workspace.defaultPath).startsWith('..') && !path.isAbsolute(path.relative(home, workspace.defaultPath)), 'SMOKE_WORKSPACE_ESCAPED_HOME');
        const binding = path.join(workspace.defaultPath, 'smoke-project'); fs.mkdirSync(binding, { recursive: true });
        await api(`/api/conversations/${session}/workspace`, { method: 'PUT', body: { path: binding } });
        const bound = (await api(`/api/conversations/${session}/workspace`)).value.data;
        requireThat(fs.realpathSync(bound.effectivePath) === fs.realpathSync(binding) && bound.missing === false, 'SMOKE_WORKSPACE_BIND_FAILED');
        check('scoped-workspace-create-bind-read');
        const second = (await api('/api/users', { method: 'POST', bearer: null, body: {
            username: 'smoke-' + crypto.randomBytes(6).toString('hex'), password: crypto.randomBytes(24).toString('base64url') } })).value;
        token2 = second.data?.token; requireThat(typeof token2 === 'string', 'SMOKE_SECOND_OWNER_FAILED');
        const foreign = await api(`/api/conversations/${session}/workspace`, { bearer: token2, acceptFailure: true });
        requireThat((foreign.status === 403 || foreign.status === 404 || foreign.value?.success === false)
            && foreign.value?.data?.effectivePath === undefined, 'SMOKE_WORKSPACE_OWNER_BYPASS');
        check('workspace-rejects-other-owner');
        await api(`/api/conversations/${session}/workspace`, { method: 'DELETE' });
        const reset = (await api(`/api/conversations/${session}/workspace`)).value.data;
        requireThat(reset.path === null && fs.realpathSync(reset.effectivePath) === fs.realpathSync(workspace.defaultPath), 'SMOKE_WORKSPACE_RESET_FAILED');
        check('workspace-unbind');
        requireThat(report.modelRequests === 0, 'SMOKE_UNEXPECTED_MODEL_REQUEST');
        check('zero-model-requests');
        try {
            const response = await fetch(base + '/actuator/shutdown', { method: 'POST', redirect: 'error',
                headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(3000) });
            if (response.ok) {
                const stopped = new Promise(resolve => child.once('exit', resolve));
                await Promise.race([stopped, delay(10_000)]);
                gracefulShutdown = child.exitCode !== null || child.signalCode !== null;
            }
        } catch { /* Cleanup below remains restricted to our own child PID. */ }
        await stopChild(child);
        check('own-child-stopped', { gracefulShutdown });
        report.migrations = await inspectMigrations(configuration, home, env, evidence, artifactMigrations);
        requireThat(report.migrations.passed, 'SMOKE_MIGRATION_SET_MISMATCH');
        check('jar-migrations-match-successful-flyway-history', {
            expectedVersions: report.migrations.expectedVersions,
            actualVersions: report.migrations.successfulVersions
        });
        requireThat(report.modelRequests === 0, 'SMOKE_UNEXPECTED_MODEL_REQUEST');
        report.status = 'PASS';
    } catch (error) {
        report.failureCode = typeof error?.message === 'string' && /^SMOKE_[A-Z0-9_]+$/.test(error.message)
            ? error.message : 'SMOKE_UNEXPECTED_ERROR';
    } finally {
        token = undefined; token2 = undefined;
        try { await stopChild(child); report.processExited = true; }
        catch { report.processExited = false; report.status = 'FAILED'; report.failureCode = 'SMOKE_PROCESS_CLEANUP_FAILED'; }
        await new Promise(resolve => trap.close(resolve));
        report.finishedAt = new Date().toISOString();
        fs.writeFileSync(path.join(evidence, 'report.json'), JSON.stringify(report, null, 2) + '\n', { flag: 'wx', mode: 0o600 });
    }
    process.stdout.write(JSON.stringify({ status: report.status, failureCode: report.failureCode,
        evidence, checks: report.checks.length, modelRequests: report.modelRequests }) + '\n');
    if (report.status !== 'PASS') process.exitCode = 1;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    try {
        const configuration = parseStartupSmokeArguments(process.argv.slice(2));
        if (configuration.help) process.stdout.write('Usage: node scripts/isolated-startup-smoke.mjs --jar <built-fat-jar> [--java <java-executable>] [--timeout-ms 120000] [--billing-mode byok|account]\nDesktop billing defaults to byok. Account mode is checked independently with account services disabled.\nNo Maven, real model, operator settings or existing instance is used.\n');
        else await run(configuration);
    } catch (error) {
        const failureCode = typeof error?.message === 'string' && /^SMOKE_[A-Z0-9_]+$/.test(error.message) ? error.message : 'SMOKE_PREFLIGHT_FAILED';
        process.stderr.write(failureCode + '\n'); process.exitCode = 1;
    }
}
