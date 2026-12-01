#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { spawn } from 'node:child_process';
import { setTimeout as delay } from 'node:timers/promises';
import { mavenInvocation } from './lib/browser-contracts.mjs';
import { parseXmlDocument } from './lib/strict-xml.mjs';
import { appSmokeSchemaForRun, runMultiInstanceAppSmoke } from './multi-instance-app-smoke.mjs';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const OWNER_LABEL = 'io.miniagent.data-integration.run';
const ROLE_LABEL = 'io.miniagent.data-integration.role';
const TARGETS = [
    { module: 'mini-agent-app', source: 'com/miniagent/config/service/DbActionJournalMySqlConcurrencyTest.java' },
    { module: 'mini-agent-app', source: 'com/miniagent/config/service/DbSharedAskPersistenceMySqlIntegrationTest.java' },
    { module: 'mini-agent-app', source: 'com/miniagent/replica/RedisTaskConcurrencyRedisIntegrationTest.java' },
    { module: 'mini-agent-account', source: 'com/miniagent/account/migration/ProductionMySqlAccountMigrationTest.java' },
];
const INSPECTION_TEMPLATE = '{"id":{{json .Id}},"name":{{json .Name}},"image":{{json .Image}},"labels":{{json .Config.Labels}},"ports":{{json .NetworkSettings.Ports}}}';

const requireValue = (condition, code) => { if (!condition) throw new Error(code); };
const RUN_PROPERTY = 'miniagent.data-integration.run-id';
const hashFile = filename => createHash('sha256').update(fs.readFileSync(filename)).digest('hex');

export function pinDirectory(directory) {
    const absolute = path.resolve(directory), attributes = fs.lstatSync(absolute);
    requireValue(attributes.isDirectory() && !attributes.isSymbolicLink(), 'UNSAFE_DATA_REPORT_DIRECTORY');
    return { path: absolute, real: fs.realpathSync(absolute), dev: attributes.dev, ino: attributes.ino };
}

function verifyDirectoryPin(pin) {
    const actual = fs.lstatSync(pin.path);
    requireValue(actual.isDirectory() && !actual.isSymbolicLink() && actual.dev === pin.dev && actual.ino === pin.ino
        && fs.realpathSync(pin.path) === pin.real, 'DATA_REPORT_ROOT_REPLACED');
}

/** Walk every parent without following links; the pinned owner-only root is rechecked on each access. */
export function safeEvidenceFile(pin, segments) {
    verifyDirectoryPin(pin);
    requireValue(segments.length > 0 && segments.every(segment => typeof segment === 'string'
        && segment.length > 0 && segment !== '.' && segment !== '..' && !/[\\/\0]/.test(segment)), 'INVALID_DATA_REPORT_PATH');
    let current = pin.real;
    for (let index = 0; index < segments.length; index++) {
        current = path.join(current, segments[index]);
        const stat = fs.lstatSync(current);
        requireValue(!stat.isSymbolicLink() && fs.realpathSync(current) === current, 'UNSAFE_DATA_REPORT_LINK');
        if (index < segments.length - 1) requireValue(stat.isDirectory(), 'INVALID_DATA_REPORT_PARENT');
        else requireValue(stat.isFile() && stat.nlink === 1, 'UNSAFE_DATA_REPORT_FILE');
    }
    verifyDirectoryPin(pin);
    return current;
}

function sourceIdentity(root) {
    const files = ['pom.xml'];
    const visit = (directory, relative) => {
        if (!fs.existsSync(directory)) return;
        for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
            const name = path.join(relative, entry.name), absolute = path.join(directory, entry.name);
            requireValue(!entry.isSymbolicLink(), 'UNSAFE_DATA_SOURCE_LINK');
            if (entry.isDirectory()) visit(absolute, name);
            else if (entry.isFile()) files.push(name);
        }
    };
    for (const module of ['mini-agent-common', 'mini-agent-memory', 'mini-agent-tools', 'mini-agent-planner', 'mini-agent-app', 'mini-agent-account']) {
        files.push(module + '/pom.xml'); visit(path.join(root, module, 'src'), module + '/src');
    }
    return files.map(value => value.replaceAll('\\', '/')).sort()
        .map(source => ({ source, sha256: hashFile(path.join(root, source)) }));
}

/** Parsing and report validation are exported for tests; importing this file never starts Docker. */
export function parseArguments(argv, root = repository) {
    const options = { mysqlImage: 'mysql:8.4', redisImage: 'redis:7.4-alpine', timeoutMs: 1_800_000,
        evidenceParent: path.join(root, '.verify', '_data-integration'), appJar: null, appJava: null,
        appTimeoutMs: 120_000, help: false, list: false };
    const seen = new Set();
    for (let index = 0; index < argv.length; index++) {
        const argument = argv[index];
        if (argument === '--help' || argument === '--list') {
            requireValue(!seen.has(argument), 'DUPLICATE_DATA_INTEGRATION_ARGUMENT');
            seen.add(argument); options[argument.slice(2)] = true; continue;
        }
        const separator = argument.indexOf('=');
        const name = separator < 0 ? argument : argument.slice(0, separator);
        requireValue(['--mysql-image', '--redis-image', '--timeout-ms', '--evidence-parent',
            '--app-jar', '--java', '--app-start-timeout-ms'].includes(name),
            'UNKNOWN_DATA_INTEGRATION_ARGUMENT');
        requireValue(!seen.has(name), 'DUPLICATE_DATA_INTEGRATION_ARGUMENT'); seen.add(name);
        const value = separator < 0 ? argv[++index] : argument.slice(separator + 1);
        requireValue(typeof value === 'string' && value.length > 0 && !value.startsWith('--'), 'MISSING_DATA_INTEGRATION_ARGUMENT');
        if (name.endsWith('-image')) {
            // No shell is involved, but reject flags, whitespace and credentials in an image reference.
            requireValue(value.length <= 512 && /^[a-zA-Z0-9][a-zA-Z0-9._:/@-]*$/.test(value), 'INVALID_TEST_IMAGE_REFERENCE');
            options[name === '--mysql-image' ? 'mysqlImage' : 'redisImage'] = value;
        } else if (name === '--timeout-ms') {
            requireValue(/^\d+$/.test(value) && Number.isSafeInteger(Number(value))
                && Number(value) >= 60_000 && Number(value) <= 3_600_000, 'INVALID_DATA_INTEGRATION_TIMEOUT');
            options.timeoutMs = Number(value);
        } else if (name === '--app-start-timeout-ms') {
            requireValue(/^\d+$/.test(value) && Number.isSafeInteger(Number(value))
                && Number(value) >= 30_000 && Number(value) <= 300_000, 'INVALID_MULTI_INSTANCE_TIMEOUT');
            options.appTimeoutMs = Number(value);
        } else if (name === '--app-jar') {
            options.appJar = path.resolve(value);
            requireValue(fs.statSync(options.appJar).isFile() && options.appJar.toLowerCase().endsWith('.jar'),
                'MULTI_INSTANCE_JAR_REQUIRED');
        } else if (name === '--java') {
            options.appJava = path.resolve(value);
            requireValue(fs.statSync(options.appJava).isFile(), 'MULTI_INSTANCE_JAVA_REQUIRED');
        } else options.evidenceParent = path.resolve(value);
    }
    requireValue(!options.appJar || options.appJava, 'MULTI_INSTANCE_JAVA_REQUIRED');
    requireValue(!options.appJava || options.appJar, 'MULTI_INSTANCE_JAR_REQUIRED');
    return options;
}

export function discoverDataTests(root) {
    return TARGETS.map(target => {
        const source = fs.readFileSync(path.join(root, target.module, 'src/test/java', target.source), 'utf8');
        const packageName = source.match(/^\s*package\s+([\w.]+)\s*;/m)?.[1];
        const className = path.basename(target.source, '.java');
        const methods = [...source.matchAll(/@Test\s+(?:@[\w.]+(?:\([^\n]*\))?\s+)*(?:public\s+)?void\s+([A-Za-z_$][\w$]*)\s*\(/g)]
            .map(match => match[1]);
        requireValue(packageName && methods.length > 0 && new Set(methods).size === methods.length
            && !/@(?:ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b/.test(source), 'UNSUPPORTED_DATA_TEST_STRUCTURE');
        requireValue((source.match(/@Test\b/g) || []).length === methods.length, 'UNPARSED_DATA_TEST_METHOD');
        return { module: target.module, className: packageName + '.' + className, methods,
            source: target.module + '/src/test/java/' + target.source };
    });
}

export function mavenArguments(module, tests, evidenceDir, manifest) {
    requireValue(tests.length > 0 && tests.every(test => test.module === module), 'INVALID_DATA_TEST_MODULE');
    requireValue(manifest?.schemaVersion === 1 && /^[a-f0-9-]{36}$/.test(manifest.runId || ''), 'DATA_RUN_MANIFEST_REQUIRED');
    return ['-B', '-ntp', '-pl', module, '-am', 'test',
        '-Dtest=' + tests.map(test => test.className).join(','), '-Dsurefire.failIfNoSpecifiedTests=false',
        '-D' + RUN_PROPERTY + '=' + manifest.runId,
        '-Dminiagent.test.reports-directory=' + path.join(evidenceDir, 'reports', module)];
}

/** A fresh nonce and source identity bind all subsequent Maven reports to one invocation. */
export function prepareDataManifest(root, filename, { runId = randomUUID(), now = Date.now() } = {}) {
    requireValue(/^[a-f0-9-]{36}$/.test(runId), 'INVALID_DATA_RUN_ID');
    const tests = discoverDataTests(root);
    const manifest = { schemaVersion: 1, runId, startedAtEpochMillis: now, sources: sourceIdentity(root),
        tests: tests.map(test => ({ ...test, sourceSha256: hashFile(path.join(root, test.source)) })) };
    fs.mkdirSync(path.dirname(filename), { recursive: true });
    fs.writeFileSync(filename, JSON.stringify(manifest, null, 2) + '\n', { flag: 'wx' });
    return manifest;
}

export function readDataManifest(root, filename) {
    requireValue(fs.existsSync(filename) && fs.lstatSync(filename).isFile() && !fs.lstatSync(filename).isSymbolicLink()
        && fs.statSync(filename).size <= 1024 * 1024, 'DATA_RUN_MANIFEST_REQUIRED');
    const manifest = JSON.parse(fs.readFileSync(filename, 'utf8'));
    requireValue(manifest.schemaVersion === 1 && /^[a-f0-9-]{36}$/.test(manifest.runId || '')
        && Number.isSafeInteger(manifest.startedAtEpochMillis) && manifest.startedAtEpochMillis > 0
        && manifest.startedAtEpochMillis <= Date.now(), 'INVALID_DATA_RUN_MANIFEST');
    const actual = discoverDataTests(root).map(test => ({ ...test, sourceSha256: hashFile(path.join(root, test.source)) }));
    requireValue(JSON.stringify(manifest.tests) === JSON.stringify(actual), 'DATA_TEST_SOURCE_CHANGED');
    requireValue(JSON.stringify(manifest.sources) === JSON.stringify(sourceIdentity(root)), 'DATA_SOURCE_CHANGED');
    return manifest;
}

/** Require the exact selected method set, including when a lifecycle assumption produced zero tests. */
export function validateDataReports(tests, evidenceDir, { layout = 'isolated', manifest,
    rootPin = pinDirectory(evidenceDir), requireCompleted = false } = {}) {
    requireValue(['isolated', 'module-target'].includes(layout), 'INVALID_DATA_REPORT_LAYOUT');
    requireValue(manifest?.schemaVersion === 1 && /^[a-f0-9-]{36}$/.test(manifest.runId || '')
        && Number.isSafeInteger(manifest.startedAtEpochMillis), 'DATA_RUN_MANIFEST_REQUIRED');
    requireValue(JSON.stringify(tests) === JSON.stringify(manifest.tests.map(({ sourceSha256, ...test }) => test)),
        'DATA_MANIFEST_TEST_SET_MISMATCH');
    const summaryPath = path.join(rootPin.real, 'summary.json');
    if (fs.existsSync(summaryPath)) {
        const summary = JSON.parse(fs.readFileSync(safeEvidenceFile(rootPin, ['summary.json']), 'utf8'));
        requireValue(summary.runId === manifest.runId
            && (summary.status === 'PASS' || !requireCompleted && summary.status === 'RUNNING'), 'DATA_RUN_ALREADY_FAILED');
        const requiresApp = summary.mode === 'local-disposable-data-and-two-app-process-integration';
        requireValue(!requireCompleted || !requiresApp || summary.twoAppProcessAcceptance != null,
            'MULTI_INSTANCE_ACCEPTANCE_REPORT_REQUIRED');
        if (summary.twoAppProcessAcceptance != null)
            validateTwoAppProcessAcceptance(summary, rootPin, manifest);
    }
    let total = 0;
    const classes = [];
    for (const test of tests) {
        const segments = layout === 'module-target'
            ? [test.module, 'target', 'surefire-reports', 'TEST-' + test.className + '.xml']
            : ['reports', test.module, 'TEST-' + test.className + '.xml'];
        let filename;
        try { filename = safeEvidenceFile(rootPin, segments); }
        catch (error) { if (error.code === 'ENOENT') throw new Error('MISSING_DATA_TEST_REPORT: ' + test.className); throw error; }
        requireValue(fs.statSync(filename).size <= 32 * 1024 * 1024, 'OVERSIZED_DATA_TEST_REPORT');
        requireValue(fs.statSync(filename).mtimeMs >= manifest.startedAtEpochMillis, 'STALE_DATA_TEST_REPORT');
        const xml = fs.readFileSync(filename, 'utf8');
        const document = parseXmlDocument(xml);
        requireValue(document.name === 'testsuite', 'INVALID_DATA_TEST_REPORT');
        const suite = document.attributes;
        const propertyGroups = document.children.filter(node => node.name === 'properties');
        requireValue(propertyGroups.length === 1, 'DATA_REPORT_PROPERTIES_REQUIRED');
        const properties = propertyGroups[0].children.filter(node => node.name === 'property')
            .map(node => node.attributes).filter(item => item.get('name') === RUN_PROPERTY);
        requireValue(properties.length === 1 && properties[0].get('value') === manifest.runId, 'DATA_REPORT_RUN_ID_MISMATCH');
        const count = name => {
            const raw = suite.get(name);
            requireValue(/^\d+$/.test(raw || '') && Number.isSafeInteger(Number(raw)), 'INVALID_DATA_REPORT_COUNT');
            return Number(raw);
        };
        requireValue(suite.get('name') === test.className && count('tests') === test.methods.length
            && count('skipped') === 0 && count('failures') === 0 && count('errors') === 0,
        'DATA_TEST_NOT_EXECUTED_OR_FAILED: ' + test.className);
        const cases = document.children.filter(node => node.name === 'testcase').map(node => node.attributes);
        requireValue(cases.length === test.methods.length && cases.every(item => item.get('classname') === test.className)
            && cases.map(item => item.get('name')).sort().join('\n') === [...test.methods].sort().join('\n'),
        'DATA_TEST_METHOD_SET_MISMATCH: ' + test.className);
        // Suite counters cannot hide a skipped or failed testcase.
        const hasFailure = node => ['skipped', 'failure', 'error'].includes(node.name) || node.children.some(hasFailure);
        requireValue(!hasFailure(document), 'DATA_TEST_NOT_PASSED: ' + test.className);
        total += cases.length;
        classes.push({ className: test.className, module: test.module, tests: cases.length });
    }
    return { classes, tests: total, skipped: 0, failures: 0, errors: 0 };
}

const APP_SMOKE_SCOPE = [
    'cross-process MySQL user and conversation persistence',
    'cross-process Redis-backed session validation and revocation',
    'one application process killed and restarted while its peer remains available',
    'zero external model requests'
];
const APP_SMOKE_CHECKS = [
    'two-independent-app-processes-healthy', 'mysql-registration-on-process-a',
    'mysql-user-and-redis-session-shared-across-processes', 'mysql-conversation-shared-across-processes',
    'redis-session-revocation-shared-across-processes', 'process-a-killed-and-exit-confirmed',
    'process-b-kept-serving-shared-state-after-a-killed', 'process-a-restarted-and-recovered-mysql-redis-state',
    'zero-external-model-requests'
];

/** Optional app evidence is checked structurally; local unsigned reports are not attestation. */
export function validateTwoAppProcessAcceptance(summary, rootPin, manifest) {
    const acceptance = summary?.twoAppProcessAcceptance;
    requireValue(acceptance && typeof acceptance === 'object' && acceptance.status === 'PASS'
        && acceptance.releaseEligible === false && acceptance.evidence === 'two-app-processes/report.json',
    'MULTI_INSTANCE_ACCEPTANCE_SUMMARY_INVALID');
    requireValue(summary.runId === manifest.runId && /^miniagent_data_test_[a-f0-9]{32}$/.test(summary.appDatabaseSchema || '')
        && summary.appDatabaseSchema === appSmokeSchemaForRun(manifest.runId), 'MULTI_INSTANCE_SCHEMA_BINDING_INVALID');
    const filename = safeEvidenceFile(rootPin, ['two-app-processes', 'report.json']);
    requireValue(fs.statSync(filename).size > 0 && fs.statSync(filename).size <= 512 * 1024,
        'MULTI_INSTANCE_REPORT_SIZE_INVALID');
    let report;
    try { report = JSON.parse(fs.readFileSync(filename, 'utf8')); }
    catch { throw new Error('MULTI_INSTANCE_REPORT_INVALID'); }
    requireValue(report && report.schemaVersion === 1
        && report.mode === 'two-app-processes-shared-mysql-redis' && report.runId === manifest.runId
        && report.status === 'PASS' && report.releaseEligible === false
        && report.databaseSchema === summary.appDatabaseSchema
        && Array.isArray(report.scope) && report.scope.length === APP_SMOKE_SCOPE.length
        && APP_SMOKE_SCOPE.every((item, index) => report.scope[index] === item)
        && Array.isArray(report.checks) && report.checks.length === APP_SMOKE_CHECKS.length
        && report.checks.every((check, index) => check?.name === APP_SMOKE_CHECKS[index] && check.status === 'PASS')
        && report.processesExited === true && report.modelRequests === 0
        && /^[a-f0-9]{64}$/.test(report.appJarSha256 || '')
        && report.appJarSha256 === report.finalAppJarSha256 && report.jarUnchanged === true,
    'MULTI_INSTANCE_REPORT_NOT_PASSED');
    requireValue(acceptance.checks === report.checks.length && acceptance.appJarSha256 === report.appJarSha256
        && acceptance.finalAppJarSha256 === report.finalAppJarSha256 && acceptance.jarUnchanged === true,
    'MULTI_INSTANCE_ACCEPTANCE_SUMMARY_MISMATCH');
    return report;
}

export function validateLocalDockerEndpoint(endpoint) {
    requireValue(typeof endpoint === 'string' && endpoint.length <= 2048 && !/[\r\n\0]/.test(endpoint)
        && (/^unix:\/\/\/[^\s]+$/.test(endpoint)
            || /^npipe:\/\/\/\/\.\/pipe\/[A-Za-z0-9_.-]+$/.test(endpoint)), 'LOCAL_DOCKER_ENDPOINT_REQUIRED');
    return endpoint;
}

export function validateOwnedContainer(actual, expected, requirePort = false) {
    requireValue(actual && /^[a-f0-9]{64}$/.test(actual.id || '') && actual.name === '/' + expected.name
        && (!expected.id || actual.id === expected.id) && actual.image === expected.image
        && actual.labels?.[OWNER_LABEL] === expected.runId && actual.labels?.[ROLE_LABEL] === expected.role,
    'DATA_CONTAINER_OWNERSHIP_MISMATCH');
    if (!requirePort) return actual.id;
    const bindings = actual.ports?.[expected.containerPort + '/tcp'];
    requireValue(Array.isArray(bindings) && bindings.length === 1 && bindings[0].HostIp === '127.0.0.1'
        && /^\d+$/.test(bindings[0].HostPort || '')
        && Number(bindings[0].HostPort) >= 1 && Number(bindings[0].HostPort) <= 65535, 'DATA_CONTAINER_NOT_LOOPBACK_BOUND');
    return Number(bindings[0].HostPort);
}

export function redact(value, secrets) {
    let text = String(value);
    for (const secret of secrets.filter(Boolean)) {
        for (const representation of new Set([secret, encodeURIComponent(secret), Buffer.from(secret).toString('base64')])) {
            text = text.replaceAll(representation, '[REDACTED]');
        }
    }
    return text;
}

export function sanitizeDataReports(tests, rootPin, secrets) {
    for (const test of tests) {
        for (const name of ['TEST-' + test.className + '.xml', test.className + '.txt']) {
            let filename;
            try { filename = safeEvidenceFile(rootPin, ['reports', test.module, name]); }
            catch (error) { if (error.code === 'ENOENT') continue; throw error; }
            const expected = fs.lstatSync(filename);
            requireValue(expected.size <= 32 * 1024 * 1024, 'OVERSIZED_DATA_REPORT');
            const fd = fs.openSync(filename, fs.constants.O_RDWR | (fs.constants.O_NOFOLLOW || 0));
            try {
                const actual = fs.fstatSync(fd);
                requireValue(actual.isFile() && actual.nlink === 1 && actual.dev === expected.dev && actual.ino === expected.ino,
                    'DATA_REPORT_FILE_REPLACED');
                const content = fs.readFileSync(fd, 'utf8');
                const sanitized = redact(content, secrets);
                // Recheck the complete no-follow path before modifying the verified handle.
                requireValue(safeEvidenceFile(rootPin, ['reports', test.module, name]) === filename, 'DATA_REPORT_FILE_REPLACED');
                if (sanitized !== content) {
                    fs.ftruncateSync(fd, 0); fs.writeSync(fd, sanitized, 0, 'utf8');
                }
            } finally { fs.closeSync(fd); }
        }
    }
}

async function killProcessTree(child) {
    if (!child.pid) return false;
    if (process.platform !== 'win32') {
        // The group can outlive its leader while descendants keep stdout/stderr open.
        try { process.kill(-child.pid, 'SIGKILL'); return true; }
        catch (error) { if (error.code === 'ESRCH') return true; throw error; }
    }
    return await new Promise(resolve => {
        const killer = spawn('taskkill', ['/PID', String(child.pid), '/T', '/F'],
            { shell: false, windowsHide: true, stdio: 'ignore' });
        const timer = setTimeout(() => { killer.kill(); resolve(false); }, 5000);
        killer.once('error', () => { clearTimeout(timer); resolve(false); });
        killer.once('close', code => { clearTimeout(timer); resolve(code === 0); });
    });
}

/** Bounded capture; no raw process output or arguments are emitted to the terminal. */
export async function runProcess(command, args, { cwd, env, signal, timeoutMs = 30_000,
    maxBytes = 32 * 1024 * 1024, terminationGraceMs = 1000 } = {}) {
    requireValue(Number.isSafeInteger(timeoutMs) && timeoutMs > 0 && timeoutMs <= 3_600_000
        && Number.isSafeInteger(terminationGraceMs) && terminationGraceMs >= 0 && terminationGraceMs <= 10_000
        && Number.isSafeInteger(maxBytes) && maxBytes > 0 && maxBytes <= 64 * 1024 * 1024, 'INVALID_CONTROLLED_PROCESS_LIMITS');
    signal?.throwIfAborted();
    const child = spawn(command, args, { cwd, env, shell: false, windowsHide: true,
        detached: process.platform !== 'win32', stdio: ['ignore', 'pipe', 'pipe'] });
    const stdout = [], stderr = [];
    let bytes = 0, timedOut = false, limited = false, spawnFailed = false, killing, closed = false,
        pipeTeardown = false, treeTerminationConfirmed = true, finish, forcedCompletion;
    const kill = () => {
        killing ??= (async () => {
            treeTerminationConfirmed = await killProcessTree(child).catch(() => false);
            if (!closed) {
                forcedCompletion = setTimeout(() => {
                    // A failed tree kill or escaped descendant must not hold the runner forever.
                    treeTerminationConfirmed = false; pipeTeardown = true;
                    child.stdout.destroy(); child.stderr.destroy(); child.unref(); finish();
                }, terminationGraceMs);
            }
        })();
    };
    const collect = target => chunk => {
        bytes += chunk.length;
        if (bytes > maxBytes) { limited = true; kill(); return; }
        target.push(chunk);
    };
    child.stdout.on('data', collect(stdout)); child.stderr.on('data', collect(stderr));
    const timer = setTimeout(() => { timedOut = true; kill(); }, timeoutMs);
    try {
        await new Promise(resolve => {
            finish = resolve;
            child.once('error', () => { spawnFailed = true; resolve(); });
            child.once('close', () => { closed = true; resolve(); });
            signal?.addEventListener('abort', kill, { once: true });
            if (signal?.aborted) kill();
        });
    } finally {
        clearTimeout(timer); signal?.removeEventListener('abort', kill);
        if (killing) await killing; clearTimeout(forcedCompletion);
    }
    return { status: child.exitCode, signal: child.signalCode, timedOut, limited, spawnFailed, pipeTeardown,
        treeTerminationConfirmed,
        cancelled: Boolean(signal?.aborted), stdout: Buffer.concat(stdout).toString('utf8'),
        stderr: Buffer.concat(stderr).toString('utf8') };
}

export async function runDataIntegration(options, root = repository) {
    const tests = discoverDataTests(root);
    const runId = randomUUID();
    const passwords = { mysql: randomBytes(32).toString('hex'), redis: randomBytes(32).toString('hex') };
    const secrets = Object.values(passwords);
    const schema = 'miniagent_data_test_' + runId.replaceAll('-', '');
    fs.mkdirSync(options.evidenceParent, { recursive: true, mode: 0o700 });
    const evidenceDir = path.join(pinDirectory(options.evidenceParent).real, runId);
    fs.mkdirSync(evidenceDir, { mode: 0o700 });
    const evidencePin = pinDirectory(evidenceDir);
    const manifestPath = path.join(evidenceDir, 'manifest.json');
    const manifest = prepareDataManifest(root, manifestPath, { runId });
    const controller = new AbortController();
    const abort = () => controller.abort(new Error('DATA_INTEGRATION_CANCELLED'));
    process.once('SIGINT', abort); process.once('SIGTERM', abort);
    const timer = setTimeout(() => controller.abort(new Error('DATA_INTEGRATION_DEADLINE_EXCEEDED')), options.timeoutMs);
    const heartbeat = setInterval(() => console.log('Data integration is running; evidence: ' + evidenceDir), 30_000);
    const report = { schemaVersion: 1, mode: options.appJar ? 'local-disposable-data-and-two-app-process-integration'
            : 'local-disposable-data-integration', runId,
        startedAt: new Date().toISOString(), status: 'RUNNING', releaseEligible: false,
        tests, images: {}, containers: [], cleanup: [] };
    const containers = [];
    const dockerEnv = { ...process.env };
    delete dockerEnv.DOCKER_HOST; delete dockerEnv.DOCKER_CONTEXT;
    delete dockerEnv.DOCKER_TLS_VERIFY; delete dockerEnv.DOCKER_CERT_PATH;
    let endpoint;
    const save = () => fs.writeFileSync(path.join(evidenceDir, 'summary.json'), JSON.stringify(report, null, 2) + '\n');
    const docker = (args, env = dockerEnv, signal = controller.signal, timeoutMs = 30_000) =>
        runProcess('docker', endpoint ? ['--host', endpoint, ...args] : args,
            { cwd: root, env, signal, timeoutMs });
    const checked = (result, code) => {
        requireValue(!result.cancelled && !result.timedOut && !result.limited && !result.spawnFailed
            && !result.pipeTeardown && result.treeTerminationConfirmed && result.status === 0, code);
        return result.stdout.trim();
    };
    const inspect = async (container, signal = controller.signal) => {
        const result = await docker(['container', 'inspect', '--format', INSPECTION_TEMPLATE, container.id || container.name], dockerEnv, signal);
        return { result, actual: result.status === 0 ? JSON.parse(result.stdout) : null };
    };
    const resolveImage = async (image, role) => {
        let result = await docker(['image', 'inspect', '--format', '{{.Id}}', image]);
        if (result.status !== 0) {
            const pull = await docker(['image', 'pull', image], dockerEnv, controller.signal, 180_000);
            fs.writeFileSync(path.join(evidenceDir, role + '-image-pull.log'), redact(pull.stdout + pull.stderr, secrets));
            checked(pull, 'TEST_IMAGE_PULL_FAILED');
            result = await docker(['image', 'inspect', '--format', '{{.Id}}', image]);
        }
        const id = checked(result, 'TEST_IMAGE_INSPECTION_FAILED');
        requireValue(/^sha256:[a-f0-9]{64}$/.test(id), 'TEST_IMAGE_ID_INVALID');
        report.images[role] = { reference: image, id };
        save();
        return id;
    };
    const create = async (role, image, containerPort) => {
        const container = { role, image, containerPort, runId, name: 'miniagent-data-it-' + runId + '-' + role };
        containers.push(container); // Track uncertain dispatch before create begins.
        report.containers.push({ role, name: container.name, image }); save();
        const common = ['container', 'create', '--name', container.name, '--label', OWNER_LABEL + '=' + runId,
            '--label', ROLE_LABEL + '=' + role, '--publish', '127.0.0.1::' + containerPort,
            '--network', 'bridge', '--memory', '2g', '--cpus', '2', '--pids-limit', '256'];
        const env = { ...dockerEnv };
        let args;
        if (role === 'mysql') {
            Object.assign(env, { MYSQL_ROOT_PASSWORD: passwords.mysql, MYSQL_ROOT_HOST: '%', MYSQL_DATABASE: schema });
            args = [...common, '--env', 'MYSQL_ROOT_PASSWORD', '--env', 'MYSQL_ROOT_HOST', '--env', 'MYSQL_DATABASE',
                '--tmpfs', '/var/lib/mysql:rw,nosuid,nodev,size=1073741824', image];
        } else {
            env.MINIAGENT_REDIS_PASSWORD = passwords.redis;
            // The secret reaches redis through stdin, never through a host or Redis argv or a config file.
            const start = 'printf \'bind 0.0.0.0\\nprotected-mode yes\\nsave ""\\nappendonly no\\nrequirepass %s\\n\' "$MINIAGENT_REDIS_PASSWORD" | exec redis-server -';
            args = [...common, '--env', 'MINIAGENT_REDIS_PASSWORD', image, 'sh', '-c', start];
        }
        const result = await docker(args, env);
        const id = checked(result, 'TEST_CONTAINER_CREATE_FAILED');
        requireValue(/^[a-f0-9]{64}$/.test(id), 'TEST_CONTAINER_ID_INVALID'); container.id = id;
        report.containers.find(value => value.role === role).id = id; save();
        validateOwnedContainer((await inspect(container)).actual, container);
        checked(await docker(['container', 'start', id]), 'TEST_CONTAINER_START_FAILED');
        container.port = validateOwnedContainer((await inspect(container)).actual, container, true);
        report.containers.find(value => value.role === role).port = container.port; save();
        return container;
    };
    const waitReady = async container => {
        const deadline = performance.now() + 180_000;
        const command = container.role === 'mysql'
            ? ['sh', '-c', 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --protocol=tcp --host=127.0.0.1 --user=root --batch --skip-column-names --execute="SELECT 1"']
            : ['sh', '-c', 'REDISCLI_AUTH="$MINIAGENT_REDIS_PASSWORD" exec redis-cli --no-auth-warning ping'];
        while (performance.now() < deadline) {
            controller.signal.throwIfAborted();
            const result = await docker(['exec', container.id, ...command], dockerEnv, controller.signal, 5000);
            if (result.status === 0 && result.stdout.trim() === (container.role === 'mysql' ? '1' : 'PONG')) return;
            await delay(1000, undefined, { signal: controller.signal });
        }
        throw new Error('TEST_SERVICE_READINESS_TIMEOUT: ' + container.role);
    };
    try {
        console.log('Running disposable MySQL/Redis integration. Evidence: ' + evidenceDir);
        if (process.env.DOCKER_CONTEXT) {
            const context = checked(await runProcess('docker', ['context', 'inspect', process.env.DOCKER_CONTEXT,
                '--format', '{{json .Endpoints.docker.Host}}'], { cwd: root, env: dockerEnv, signal: controller.signal }), 'DOCKER_CONTEXT_UNAVAILABLE');
            endpoint = validateLocalDockerEndpoint(JSON.parse(context));
        } else if (process.env.DOCKER_HOST) endpoint = validateLocalDockerEndpoint(process.env.DOCKER_HOST);
        else {
            const result = checked(await runProcess('docker', ['context', 'inspect', '--format', '{{json .Endpoints.docker.Host}}'],
                { cwd: root, env: dockerEnv, signal: controller.signal }), 'DOCKER_CONTEXT_UNAVAILABLE');
            endpoint = validateLocalDockerEndpoint(JSON.parse(result));
        }
        const mysql = await create('mysql', await resolveImage(options.mysqlImage, 'mysql'), 3306);
        const redis = await create('redis', await resolveImage(options.redisImage, 'redis'), 6379);
        await waitReady(mysql); await waitReady(redis);
        const dbQuery = '?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC';
        const env = { ...process.env, MINIAGENT_SCHEMA_TEST: 'true', MINIAGENT_REDIS_TEST: 'true',
            SCHEMA_DB_URL: `jdbc:mysql://127.0.0.1:${mysql.port}/${schema}${dbQuery}`,
            SCHEMA_DB_USERNAME: 'root', SCHEMA_DB_PASSWORD: passwords.mysql,
            SCHEMA_DB_ADMIN_URL: `jdbc:mysql://127.0.0.1:${mysql.port}/${dbQuery}`,
            SCHEMA_DB_ADMIN_USERNAME: 'root', SCHEMA_DB_ADMIN_PASSWORD: passwords.mysql,
            SCHEMA_REDIS_TEST_HOST: '127.0.0.1', SCHEMA_REDIS_TEST_PORT: String(redis.port),
            SCHEMA_REDIS_TEST_PASSWORD: passwords.redis };
        // Personal Maven options can print environment/configuration or select other tests.
        delete env.MAVEN_ARGS; delete env.MAVEN_OPTS; delete env.JAVA_TOOL_OPTIONS; delete env.JDK_JAVA_OPTIONS;
        for (const module of [...new Set(tests.map(test => test.module))]) {
            const selected = tests.filter(test => test.module === module);
            const invocation = mavenInvocation(root, mavenArguments(module, selected, evidenceDir, manifest));
            const result = await runProcess(invocation.command, invocation.args,
                { cwd: root, env, signal: controller.signal, timeoutMs: options.timeoutMs, maxBytes: 64 * 1024 * 1024 });
            fs.writeFileSync(path.join(evidenceDir, module + '-maven.log'), redact(result.stdout + result.stderr, secrets));
            checked(result, 'DATA_INTEGRATION_MAVEN_FAILED: ' + module);
        }
        report.results = validateDataReports(tests, evidenceDir,
            { manifest: readDataManifest(root, safeEvidenceFile(evidencePin, ['manifest.json'])), rootPin: evidencePin });
        if (options.appJar) {
            const appSchema = appSmokeSchemaForRun(runId);
            requireValue(/^miniagent_data_test_[a-f0-9]{32}$/.test(appSchema) && appSchema !== schema,
                'MULTI_INSTANCE_DISPOSABLE_SCHEMA_REQUIRED');
            // Ownership is rechecked immediately before this fixed command. The
            // validated schema appears in one mysql argv value, never shell code.
            validateOwnedContainer((await inspect(mysql)).actual, mysql);
            checked(await docker(['exec', mysql.id, 'sh', '-c',
                'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --protocol=tcp --host=127.0.0.1 --user=root --batch --skip-column-names "$@"',
                'miniagent-owned-app-schema', '--execute=CREATE DATABASE `' + appSchema
                    + '` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci']), 'MULTI_INSTANCE_APP_SCHEMA_CREATE_FAILED');
            report.appDatabaseSchema = appSchema;
            save();
            const appReport = await runMultiInstanceAppSmoke({ jar: options.appJar, java: options.appJava,
                mysqlPort: mysql.port, redisPort: redis.port, mysqlPassword: passwords.mysql,
                redisPassword: passwords.redis, schema: appSchema, timeoutMs: options.appTimeoutMs },
                { evidenceDir, runId, signal: controller.signal });
            report.twoAppProcessAcceptance = { status: appReport.status, evidence: 'two-app-processes/report.json',
                checks: appReport.checks.length, failureCode: appReport.failureCode,
                appJarSha256: appReport.appJarSha256, finalAppJarSha256: appReport.finalAppJarSha256,
                jarUnchanged: appReport.jarUnchanged, releaseEligible: false };
            requireValue(appReport.status === 'PASS', appReport.failureCode || 'MULTI_INSTANCE_ACCEPTANCE_FAILED');
        }
        report.status = 'PASS';
    } catch (error) {
        report.status = 'FAIL';
        // Do not persist arbitrary error bodies from tools or dependencies.
        report.reason = /^([A-Z][A-Z0-9_]*)(?:: [A-Za-z0-9_.-]+)?$/.test(error.message) ? error.message : 'DATA_INTEGRATION_FAILED';
    } finally {
        clearTimeout(timer); clearInterval(heartbeat);
        // Cleanup ignores the cancelled work signal, but each operation remains bounded.
        for (const container of containers.reverse()) {
            try {
                const { result, actual } = await inspect(container, null);
                if (result.status !== 0) {
                    const missing = /No such (?:object|container)/i.test(result.stderr);
                    requireValue(missing, 'CLEANUP_INSPECTION_FAILED');
                    report.cleanup.push({ role: container.role, status: 'ABSENT' }); continue;
                }
                const id = validateOwnedContainer(actual, container);
                if (report.status !== 'PASS') {
                    try {
                        const logs = await docker(['container', 'logs', '--tail', '500', id], dockerEnv, null, 10_000);
                        fs.writeFileSync(path.join(evidenceDir, container.role + '-container.log'), redact(logs.stdout + logs.stderr, secrets));
                    } catch { report.diagnosticsFailure = true; }
                }
                checked(await docker(['container', 'rm', '--force', '--volumes', id], dockerEnv, null), 'CLEANUP_REMOVE_FAILED');
                report.cleanup.push({ role: container.role, status: 'REMOVED' });
            } catch (error) {
                report.status = 'FAIL';
                report.cleanup.push({ role: container.role, status: 'FAILED', reason: /^[A-Z_]+$/.test(error.message)
                    ? error.message : 'CLEANUP_FAILED' });
            }
        }
        process.removeListener('SIGINT', abort); process.removeListener('SIGTERM', abort);
        // Only the fixed selected reports are retained/sanitized, never an unbounded tree.
        try { sanitizeDataReports(tests, evidencePin, secrets); }
        catch { report.status = 'FAIL'; report.reason = 'REPORT_SANITIZATION_FAILED'; }
        if (report.diagnosticsFailure) { report.status = 'FAIL'; report.reason ||= 'DIAGNOSTICS_WRITE_FAILED'; }
        report.finishedAt = new Date().toISOString();
        verifyDirectoryPin(evidencePin); save();
    }
    console.log(JSON.stringify({ status: report.status, evidence: evidenceDir,
        tests: report.results?.tests || 0, cleanup: report.cleanup, reason: report.reason }));
    return report.status === 'PASS' ? 0 : 1;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    try {
        const options = parseArguments(process.argv.slice(2));
        if (options.help) console.log('Usage: node scripts/run-data-integration.mjs [--mysql-image mysql:8.4] [--redis-image redis:7.4-alpine] [--timeout-ms 1800000] [--evidence-parent <directory>] [--app-jar <built-fat-jar> --java <JDK-java-executable> [--app-start-timeout-ms 120000]] [--list]\nThe default runs DB-client integration tests only. --app-jar adds a two-app-process MySQL/Redis smoke on the same disposable loopback services; it does not claim task-claim or stale-worker fencing acceptance. No real model credentials are used.');
        else if (options.list) console.log(JSON.stringify(discoverDataTests(repository), null, 2));
        else process.exitCode = await runDataIntegration(options);
    } catch (error) { console.error(/^[A-Z_]+$/.test(error.message) ? error.message : 'DATA_INTEGRATION_CONFIGURATION_FAILED'); process.exitCode = 2; }
}
