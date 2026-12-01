import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import test from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';
import { appSmokeSchemaForRun, closeServerBounded, createStartupCapture, hashFileStable, summarizeStartupOutput,
    validateMultiInstanceInputs, waitForAppHealthy, waitForStartupGroup } from './multi-instance-app-smoke.mjs';
import { discoverDataTests, mavenArguments, parseArguments, pinDirectory, prepareDataManifest, readDataManifest,
    redact, runProcess, sanitizeDataReports, validateDataReports, validateLocalDockerEndpoint,
    validateOwnedContainer } from './run-data-integration.mjs';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const selected = [{ module: 'mini-agent-app', className: 'fixture.RequiredTest', methods: ['claimOnce', 'preserveUnknown'] }];
const runId = '12345678-abcd-1234-abcd-123456789abc';
const manifestFor = (tests = selected) => ({ schemaVersion: 1, runId, startedAtEpochMillis: Date.now() - 10000,
    tests: tests.map(value => ({ ...value, sourceSha256: 'a'.repeat(64) })) });

function fixture(t) {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'miniagent-data-runner-'));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    return root;
}

function report(root, { tests = 2, skipped = 0, failures = 0, errors = 0, methods = selected[0].methods,
    body = '', layout = 'isolated', nonce = runId } = {}) {
    const directory = layout === 'module-target' ? path.join(root, 'mini-agent-app/target/surefire-reports')
        : path.join(root, 'reports/mini-agent-app');
    fs.mkdirSync(directory, { recursive: true });
    const filename = path.join(directory, 'TEST-fixture.RequiredTest.xml');
    fs.writeFileSync(filename, `<testsuite name="fixture.RequiredTest" tests="${tests}" skipped="${skipped}" failures="${failures}" errors="${errors}">`
        + `<properties><property name="miniagent.data-integration.run-id" value="${nonce}"/></properties>`
        + methods.map(name => `<testcase classname="fixture.RequiredTest" name="${name}"/>`).join('') + body + '</testsuite>');
    return filename;
}

test('CLI image and timeout options accept explicit operator settings and reject ambiguous flags', () => {
    const defaults = parseArguments([], repository);
    assert.equal(defaults.mysqlImage, 'mysql:8.4');
    assert.equal(defaults.redisImage, 'redis:7.4-alpine');
    assert.match(defaults.evidenceParent, /[\\/]\.verify[\\/]_data-integration$/);
    const configured = parseArguments(['--mysql-image=mysql@sha256:' + 'a'.repeat(64), '--redis-image', 'redis:7.4',
        '--timeout-ms', '60000', '--evidence-parent', 'evidence with spaces']);
    assert.equal(configured.timeoutMs, 60000);
    assert.equal(configured.evidenceParent, path.resolve('evidence with spaces'));
    for (const argv of [['--mysql-image', '--list'], ['--mysql-image=x', '--mysql-image=y'],
        ['--timeout-ms=1'], ['--timeout-ms=Infinity'], ['--redis-image=x;whoami'], ['--unknown']]) {
        assert.throws(() => parseArguments(argv));
    }
});

test('optional app-process acceptance requires an explicit built JAR and JDK and fails closed on invalid paths', t => {
    const root = fixture(t), jar = path.join(root, 'app.jar'), java = path.join(root, 'java.exe');
    fs.writeFileSync(jar, 'fixture'); fs.writeFileSync(java, 'fixture');
    const configured = parseArguments(['--app-jar', jar, '--java', java, '--app-start-timeout-ms', '30000']);
    assert.equal(configured.appJar, fs.realpathSync(jar));
    assert.equal(configured.appJava, fs.realpathSync(java));
    assert.equal(configured.appTimeoutMs, 30000);
    assert.throws(() => parseArguments(['--app-jar', jar]), /MULTI_INSTANCE_JAVA_REQUIRED/);
    assert.throws(() => parseArguments(['--java', java]), /MULTI_INSTANCE_JAR_REQUIRED/);
    assert.throws(() => parseArguments(['--app-jar', jar, '--java', java, '--app-start-timeout-ms', '1']),
        /INVALID_MULTI_INSTANCE_TIMEOUT/);
});

test('two-process smoke accepts only explicitly disposable schema and loopback service coordinates', t => {
    const root = fixture(t), jar = path.join(root, 'app.jar'), java = path.join(root, 'java.exe');
    fs.writeFileSync(jar, 'fixture'); fs.writeFileSync(java, 'fixture');
    const inputs = { jar, java, mysqlPort: 33061, redisPort: 36379,
        mysqlPassword: 'temporary-test-password-1', redisPassword: 'temporary-test-password-2',
        schema: 'miniagent_data_test_1234567890abcdef1234567890abcdef', timeoutMs: 30000 };
    assert.equal(validateMultiInstanceInputs(inputs).schema, inputs.schema);
    assert.throws(() => validateMultiInstanceInputs({ ...inputs, schema: 'mini_agent' }),
        /MULTI_INSTANCE_DISPOSABLE_SCHEMA_REQUIRED/);
    assert.throws(() => validateMultiInstanceInputs({ ...inputs, mysqlPort: 0 }),
        /MULTI_INSTANCE_MYSQL_PORT_INVALID/);
    assert.throws(() => validateMultiInstanceInputs({ ...inputs, redisPassword: '' }),
        /MULTI_INSTANCE_REDIS_CREDENTIAL_REQUIRED/);
    assert.match(appSmokeSchemaForRun(runId), /^miniagent_data_test_[a-f0-9]{32}$/);
    assert.equal(appSmokeSchemaForRun(runId), appSmokeSchemaForRun(runId));
    assert.notEqual(appSmokeSchemaForRun(runId), 'miniagent_data_test_' + runId.replaceAll('-', ''));
});

test('app startup capture is bounded and emits only fixed classifications and allow-listed exceptions', () => {
    const capture = createStartupCapture(1024);
    const secret = 'temporary-database-password-9';
    capture.append('old '.repeat(1000));
    capture.append(`APPLICATION FAILED TO START BeanCreationException ${secret} `
        + 'org.springframework.beans.factory.BeanCreationException: NoSuchBeanDefinitionException');
    const summary = summarizeStartupOutput(capture, [secret]);
    assert.equal(summary.outputTruncated, true);
    assert.ok(summary.retainedBytes <= 1024);
    assert.ok(summary.capturedBytes > summary.retainedBytes);
    assert.ok(summary.failureCodes.includes('SPRING_REQUIRED_BEAN_MISSING'));
    assert.ok(summary.exceptions.includes('BeanCreationException'));
    assert.equal(JSON.stringify(summary).includes(secret), false);
    assert.equal(Object.hasOwn(summary, 'text'), false);
    capture.clear();
    assert.equal(capture.snapshot().bytes, 0);
});

test('Hibernate startup differences retain only bounded schema identifiers and type structure', () => {
    const capture = createStartupCapture();
    capture.append('Schema-validation: missing table [agent_test_table]\n'
        + 'Schema-validation: missing column [new_column] in table [agent_test_table]\n'
        + 'Schema-validation: wrong column type encountered in column [duration] in table [agent_test_table]; '
        + 'found [int (Types#INTEGER)], but expecting [bigint (Types#BIGINT)]\n'
        + 'password=should-never-appear arbitrary exception body');
    const summary = summarizeStartupOutput(capture);
    assert.deepEqual(summary.schemaDifferences, [
        { kind: 'MISSING_TABLE', table: 'agent_test_table' },
        { kind: 'MISSING_COLUMN', table: 'agent_test_table', column: 'new_column' },
        { kind: 'WRONG_COLUMN_TYPE', table: 'agent_test_table', column: 'duration',
            foundType: 'int (Types#INTEGER)', expectedType: 'bigint (Types#BIGINT)' }
    ]);
    assert.equal(JSON.stringify(summary).includes('should-never-appear'), false);
});

test('healthy polling aborts its in-flight fetch and readiness peer failure cancels siblings', async () => {
    const controller = new AbortController();
    let fetchStarted = false;
    const child = { exitCode: null, signalCode: null };
    const polling = waitForAppHealthy(child, 8080, { timeoutMs: 30000, signal: controller.signal,
        fetchImpl: (_url, { signal }) => new Promise((_resolve, reject) => {
            fetchStarted = true;
            signal.addEventListener('abort', () => reject(new Error('aborted')), { once: true });
        }) });
    while (!fetchStarted) await delay(1);
    controller.abort();
    await assert.rejects(polling, /MULTI_INSTANCE_CANCELLED/);

    const groupController = new AbortController();
    let siblingCancelled = false;
    await assert.rejects(waitForStartupGroup([
        async () => { throw new Error('MULTI_INSTANCE_APP_EXITED_DURING_STARTUP'); },
        async () => new Promise((_resolve, reject) => groupController.signal.addEventListener('abort', () => {
            siblingCancelled = true; reject(new Error('sibling stopped'));
        }, { once: true }))
    ], groupController), /MULTI_INSTANCE_APP_EXITED_DURING_STARTUP/);
    assert.equal(siblingCancelled, true);
});

test('trap shutdown is bounded and stable JAR hashing detects changes', async t => {
    const root = fixture(t), jar = path.join(root, 'app.jar');
    fs.writeFileSync(jar, 'known app bytes');
    const digest = hashFileStable(jar);
    assert.equal(digest, hashFileStable(jar));
    fs.appendFileSync(jar, 'changed');
    assert.notEqual(digest, hashFileStable(jar));

    const server = http.createServer((_request, _response) => { });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    assert.equal(await closeServerBounded(server, 1000), true);
    assert.equal(server.listening, false);

    const stalled = { listening: true, close() { }, unrefCalled: false, unref() { this.unrefCalled = true; } };
    assert.equal(await closeServerBounded(stalled, 5), false);
    assert.equal(stalled.unrefCalled, true);
});

test('test selection discovers the shipped simple methods and isolates Maven reports by module', () => {
    const tests = discoverDataTests(repository);
    assert.equal(tests.length, 4);
    assert.ok(tests.every(value => value.methods.length > 0 && value.className.endsWith('Test')));
    const classes = new Set(tests.map(value => value.className));
    assert.ok(classes.has('com.miniagent.config.service.DbSharedAskPersistenceMySqlIntegrationTest'));
    assert.ok(classes.has('com.miniagent.replica.RedisTaskConcurrencyRedisIntegrationTest'));
    const args = mavenArguments('mini-agent-app', tests.filter(value => value.module === 'mini-agent-app'), '/isolated evidence', manifestFor(tests));
    assert.ok(args.includes('-Dsurefire.failIfNoSpecifiedTests=false'));
    assert.ok(args.includes('-Dminiagent.test.reports-directory=' + path.join('/isolated evidence/reports/mini-agent-app')));
    assert.ok(args.includes('-Dminiagent.data-integration.run-id=' + runId));
    assert.throws(() => mavenArguments('mini-agent-account', tests, '/evidence', manifestFor(tests)), /INVALID_DATA_TEST_MODULE/);
});

test('zero, skipped and missing-method reports cannot satisfy the real data integration gate', t => {
    const root = fixture(t);
    const manifest = manifestFor();
    assert.throws(() => validateDataReports(selected, root), /DATA_RUN_MANIFEST_REQUIRED/);
    assert.throws(() => validateDataReports(selected, root, { manifest }), /MISSING_DATA_TEST_REPORT/);
    report(root);
    assert.equal(validateDataReports(selected, root, { manifest }).tests, 2);
    for (const counts of [{ tests: 0, methods: [] }, { skipped: 1 }, { failures: 1 }, { errors: 1 }]) {
        report(root, counts);
        assert.throws(() => validateDataReports(selected, root, { manifest }), /DATA_TEST_NOT_EXECUTED_OR_FAILED/);
    }
    report(root, { methods: ['claimOnce', 'claimOnce'] });
    assert.throws(() => validateDataReports(selected, root, { manifest }), /DATA_TEST_METHOD_SET_MISMATCH/);
    report(root, { body: '<skipped/>' });
    assert.throws(() => validateDataReports(selected, root, { manifest }), /DATA_TEST_NOT_PASSED/);
    report(root, { layout: 'module-target' });
    assert.equal(validateDataReports(selected, root, { layout: 'module-target', manifest }).tests, 2);
});

test('another nonce, old file timestamp, or failed run summary cannot be replayed as a pass', t => {
    const root = fixture(t), manifest = manifestFor();
    report(root, { nonce: 'aaaaaaaa-abcd-1234-abcd-123456789abc' });
    assert.throws(() => validateDataReports(selected, root, { manifest }), /RUN_ID_MISMATCH/);
    const filename = report(root);
    fs.utimesSync(filename, new Date(manifest.startedAtEpochMillis - 2000), new Date(manifest.startedAtEpochMillis - 2000));
    assert.throws(() => validateDataReports(selected, root, { manifest }), /STALE_DATA_TEST_REPORT/);
    report(root); fs.writeFileSync(path.join(root, 'summary.json'), JSON.stringify({ runId, status: 'FAIL' }));
    assert.throws(() => validateDataReports(selected, root, { manifest }), /DATA_RUN_ALREADY_FAILED/);
});

test('optional two-app acceptance must match its safely read report, run ID, complete checks and JAR identity', t => {
    const root = fixture(t), manifest = manifestFor();
    report(root);
    const appDirectory = path.join(root, 'two-app-processes');
    fs.mkdirSync(appDirectory);
    const checks = ['two-independent-app-processes-healthy', 'mysql-registration-on-process-a',
        'mysql-user-and-redis-session-shared-across-processes', 'mysql-conversation-shared-across-processes',
        'redis-session-revocation-shared-across-processes', 'process-a-killed-and-exit-confirmed',
        'process-b-kept-serving-shared-state-after-a-killed', 'process-a-restarted-and-recovered-mysql-redis-state',
        'zero-external-model-requests'].map(name => ({ name, status: 'PASS' }));
    const app = { schemaVersion: 1, runId, mode: 'two-app-processes-shared-mysql-redis', status: 'PASS',
        releaseEligible: false, databaseSchema: appSmokeSchemaForRun(runId), checks,
        scope: ['cross-process MySQL user and conversation persistence',
            'cross-process Redis-backed session validation and revocation',
            'one application process killed and restarted while its peer remains available', 'zero external model requests'],
        processesExited: true, modelRequests: 0, appJarSha256: 'a'.repeat(64), finalAppJarSha256: 'a'.repeat(64), jarUnchanged: true };
    const summary = { runId, status: 'PASS', mode: 'local-disposable-data-and-two-app-process-integration',
        appDatabaseSchema: app.databaseSchema, twoAppProcessAcceptance: { status: 'PASS', releaseEligible: false,
            evidence: 'two-app-processes/report.json', checks: checks.length,
            appJarSha256: app.appJarSha256, finalAppJarSha256: app.finalAppJarSha256, jarUnchanged: true } };
    const save = (nextApp = app, nextSummary = summary) => {
        fs.writeFileSync(path.join(appDirectory, 'report.json'), JSON.stringify(nextApp));
        fs.writeFileSync(path.join(root, 'summary.json'), JSON.stringify(nextSummary));
    };
    save();
    assert.equal(validateDataReports(selected, root, { manifest, requireCompleted: true }).tests, 2);
    for (const change of [{ status: 'FAIL' }, { runId: 'aaaaaaaa-abcd-1234-abcd-123456789abc' },
        { checks: checks.slice(1) }, { processesExited: false }, { modelRequests: 1 },
        { finalAppJarSha256: 'b'.repeat(64) }, { jarUnchanged: false }, { releaseEligible: true }, { scope: [] }]) {
        save({ ...app, ...change });
        assert.throws(() => validateDataReports(selected, root, { manifest, requireCompleted: true }),
            /MULTI_INSTANCE_REPORT_NOT_PASSED/);
    }
    save(app, { ...summary, twoAppProcessAcceptance: undefined });
    assert.throws(() => validateDataReports(selected, root, { manifest, requireCompleted: true }),
        /MULTI_INSTANCE_ACCEPTANCE_REPORT_REQUIRED/);
    save(app, { ...summary, status: 'RUNNING' });
    assert.throws(() => validateDataReports(selected, root, { manifest, requireCompleted: true }), /DATA_RUN_ALREADY_FAILED/);
    save();
    const outside = fixture(t), externalDirectory = path.join(outside, 'two-app-processes');
    fs.mkdirSync(externalDirectory);
    fs.writeFileSync(path.join(externalDirectory, 'report.json'), JSON.stringify(app));
    fs.rmSync(appDirectory, { recursive: true });
    fs.symlinkSync(externalDirectory, appDirectory, process.platform === 'win32' ? 'junction' : 'dir');
    assert.throws(() => validateDataReports(selected, root, { manifest, requireCompleted: true }), /UNSAFE_DATA_REPORT_LINK/);
});

test('XML comments and CDATA cannot supply the document root or missing direct testcase elements', t => {
    const root = fixture(t), manifest = manifestFor();
    const filename = report(root), good = fs.readFileSync(filename, 'utf8');
    for (const bad of ['<other><!--' + good + '--></other>', '<other><![CDATA[' + good + ']]></other>',
        good.replace('<testcase classname="fixture.RequiredTest" name="claimOnce"/>',
            '<system-out><![CDATA[<testcase classname="fixture.RequiredTest" name="claimOnce"/>]]></system-out>'),
        good.replace('</testsuite>', ''), good + '<extra/>', '<!DOCTYPE testsuite SYSTEM "https://not-allowed.invalid/">' + good]) {
        fs.writeFileSync(filename, bad);
        assert.throws(() => validateDataReports(selected, root, { manifest }));
    }
    fs.writeFileSync(filename, good.replace('</testsuite>', '<system-out><![CDATA[<skipped/> & arbitrary log <testsuite>]]></system-out></testsuite>'));
    assert.equal(validateDataReports(selected, root, { manifest }).tests, 2);
});

test('report root and module directory links never read or rewrite external reports', t => {
    const root = fixture(t), outside = fixture(t), manifest = manifestFor();
    const external = report(outside, { body: '<system-out>secret-to-preserve</system-out>' });
    const original = fs.readFileSync(external, 'utf8'), pin = pinDirectory(root);
    const linkType = process.platform === 'win32' ? 'junction' : 'dir';
    fs.symlinkSync(path.join(outside, 'reports'), path.join(root, 'reports'), linkType);
    assert.throws(() => validateDataReports(selected, root, { manifest, rootPin: pin }), /UNSAFE_DATA_REPORT_LINK/);
    assert.throws(() => sanitizeDataReports(selected, pin, ['secret-to-preserve']), /UNSAFE_DATA_REPORT_LINK/);
    fs.unlinkSync(path.join(root, 'reports')); fs.mkdirSync(path.join(root, 'reports'));
    fs.symlinkSync(path.join(outside, 'reports/mini-agent-app'), path.join(root, 'reports/mini-agent-app'), linkType);
    assert.throws(() => validateDataReports(selected, root, { manifest, rootPin: pin }), /UNSAFE_DATA_REPORT_LINK/);
    assert.throws(() => sanitizeDataReports(selected, pin, ['secret-to-preserve']), /UNSAFE_DATA_REPORT_LINK/);
    assert.equal(fs.readFileSync(external, 'utf8'), original);
});

test('sanitization only visits selected known reports and preserves unrelated files', t => {
    const root = fixture(t), filename = report(root, { body: '<system-out>secret-to-remove</system-out>' });
    const unrelated = path.join(root, 'reports/mini-agent-app/unrelated.txt');
    fs.writeFileSync(unrelated, 'secret-to-remove');
    sanitizeDataReports(selected, pinDirectory(root), ['secret-to-remove']);
    assert.ok(fs.readFileSync(filename, 'utf8').includes('[REDACTED]'));
    assert.equal(fs.readFileSync(unrelated, 'utf8'), 'secret-to-remove');
});

test('container ownership requires exact resource ID, image, labels and loopback-only port bindings', () => {
    const expected = { id: 'a'.repeat(64), name: 'miniagent-data-it-owned-mysql', role: 'mysql', runId: 'owned-run',
        image: 'sha256:' + 'b'.repeat(64), containerPort: 3306 };
    const actual = { id: expected.id, name: '/' + expected.name, image: expected.image,
        labels: { 'io.miniagent.data-integration.run': expected.runId, 'io.miniagent.data-integration.role': expected.role },
        ports: { '3306/tcp': [{ HostIp: '127.0.0.1', HostPort: '45678' }] } };
    assert.equal(validateOwnedContainer(actual, expected), expected.id);
    assert.equal(validateOwnedContainer(actual, expected, true), 45678);
    for (const changes of [{ id: 'c'.repeat(64) }, { name: '/other-resource' }, { image: 'sha256:' + 'd'.repeat(64) },
        { labels: {} }, { labels: { ...actual.labels, 'io.miniagent.data-integration.run': 'another-run' } }]) {
        assert.throws(() => validateOwnedContainer({ ...actual, ...changes }, expected), /OWNERSHIP_MISMATCH/);
    }
    for (const bindings of [[{ HostIp: '0.0.0.0', HostPort: '45678' }], [{ HostIp: '::1', HostPort: '45678' }],
        [{ HostIp: '127.0.0.1', HostPort: '0' }], actual.ports['3306/tcp'].concat(actual.ports['3306/tcp'])]) {
        assert.throws(() => validateOwnedContainer({ ...actual, ports: { '3306/tcp': bindings } }, expected, true), /NOT_LOOPBACK_BOUND/);
    }
});

test('remote Docker daemons and shell-sensitive endpoints are never accepted as local test infrastructure', () => {
    assert.equal(validateLocalDockerEndpoint('unix:///var/run/docker.sock'), 'unix:///var/run/docker.sock');
    assert.equal(validateLocalDockerEndpoint('npipe:////./pipe/dockerDesktopLinuxEngine'), 'npipe:////./pipe/dockerDesktopLinuxEngine');
    for (const endpoint of ['tcp://127.0.0.1:2375', 'ssh://runner', 'unix://remote/socket',
        'npipe:////server/pipe/docker', 'unix:///tmp/socket\nother']) {
        assert.throws(() => validateLocalDockerEndpoint(endpoint), /LOCAL_DOCKER_ENDPOINT_REQUIRED/);
    }
});

test('diagnostic redaction removes raw and encoded credentials without a chunk boundary leak', () => {
    const secret = 'generated-test-password';
    const output = ['before', secret, encodeURIComponent(secret), Buffer.from(secret).toString('base64'), 'after'].join(' ');
    const safe = redact(output, [secret]);
    assert.equal(safe, 'before [REDACTED] [REDACTED] [REDACTED] after');
});

test('bounded subprocesses terminate on timeout and cancellation', async () => {
    const timeout = await runProcess(process.execPath, ['-e', 'setInterval(() => {}, 1000)'], { timeoutMs: 100 });
    assert.equal(timeout.timedOut, true);
    assert.notEqual(timeout.status, 0);
    const controller = new AbortController();
    const running = runProcess(process.execPath, ['-e', 'setInterval(() => {}, 1000)'], { timeoutMs: 10000, signal: controller.signal });
    setTimeout(() => controller.abort(), 100);
    const cancelled = await running;
    assert.equal(cancelled.cancelled, true);
    assert.notEqual(cancelled.status, 0);
});

test('a parent exit with a descendant holding its pipes still returns within the termination bound', async t => {
    const script = "const {spawn}=require('node:child_process'); const child=spawn(process.execPath,['-e','setInterval(() => {}, 1000)'],{stdio:['ignore','inherit','inherit']}); console.log('DESCENDANT='+child.pid); child.unref();";
    const start = performance.now();
    const result = await runProcess(process.execPath, ['-e', script], { timeoutMs: 500, terminationGraceMs: 300 });
    const descendant = result.stdout.match(/DESCENDANT=(\d+)/)?.[1];
    assert.ok(descendant);
    t.after(() => {
        if (process.platform === 'win32') spawnSync('taskkill', ['/PID', descendant, '/T', '/F'],
            { windowsHide: true, stdio: 'ignore', timeout: 5000 });
        else { try { process.kill(Number(descendant), 'SIGKILL'); } catch (error) { if (error.code !== 'ESRCH') throw error; } }
    });
    assert.equal(result.status, 0, 'the leader exited naturally before its descendant');
    if (process.platform !== 'win32') assert.equal(result.timedOut, true);
    // Windows can close inherited pipe endpoints with the original process;
    // where it does, a natural bounded close is also a valid observed result.
    assert.ok(performance.now() - start < 7000, 'failed tree termination must still tear down pipes and return');
    if (result.pipeTeardown) assert.equal(result.treeTerminationConfirmed, false);
});

test('prepared manifest cannot be overwritten or reused after source changes', t => {
    const root = fixture(t);
    fs.copyFileSync(path.join(repository, 'pom.xml'), path.join(root, 'pom.xml'));
    for (const module of ['mini-agent-common', 'mini-agent-memory', 'mini-agent-tools', 'mini-agent-planner', 'mini-agent-app', 'mini-agent-account']) {
        fs.mkdirSync(path.join(root, module), { recursive: true });
        fs.copyFileSync(path.join(repository, module, 'pom.xml'), path.join(root, module, 'pom.xml'));
    }
    for (const selected of discoverDataTests(repository)) {
        fs.mkdirSync(path.dirname(path.join(root, selected.source)), { recursive: true });
        fs.copyFileSync(path.join(repository, selected.source), path.join(root, selected.source));
    }
    const filename = path.join(root, 'manifest.json');
    const manifest = prepareDataManifest(root, filename);
    assert.equal(readDataManifest(root, filename).runId, manifest.runId);
    assert.throws(() => prepareDataManifest(root, filename), /EEXIST/);
    fs.appendFileSync(path.join(root, 'mini-agent-tools/pom.xml'), '\n<!-- source changed -->');
    assert.throws(() => readDataManifest(root, filename), /DATA_SOURCE_CHANGED/);
});

test('list CLI is read-only and does not invoke Docker or Maven', () => {
    const result = spawnSync(process.execPath, ['scripts/run-data-integration.mjs', '--list'],
        { cwd: repository, encoding: 'utf8', windowsHide: true, timeout: 10000 });
    assert.equal(result.status, 0, result.stderr);
    assert.equal(JSON.parse(result.stdout).length, 4);
});
