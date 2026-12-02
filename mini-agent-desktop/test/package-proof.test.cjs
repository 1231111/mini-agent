const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { BUILD_INFO_FILE, fingerprintFile, resourceDirectory, verifyPackagedJar,
  recordPackagedContext, recordCompletedArtifact, verifyBuilderArtifacts, createBuildJournal,
  backendLaunchIdentity } = require('../src/package-proof.cjs');

function fixture(t) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'miniagent-package-proof-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const sourceJar = path.join(root, 'source.jar'), resources = path.join(root, 'resources');
  fs.mkdirSync(resources);
  fs.writeFileSync(sourceJar, 'current backend');
  return { root, sourceJar, resources, packaged: path.join(resources, 'mini-agent-app.jar') };
}

test('rejects an old packaged backend even when both jars exist and have the same length', t => {
  const f = fixture(t);
  fs.writeFileSync(f.packaged, 'ancient backend');
  assert.equal(fs.statSync(f.sourceJar).size, fs.statSync(f.packaged).size);
  assert.throws(() => verifyPackagedJar(f), /打包 jar 与本次输入不一致/);
  assert.equal(fs.existsSync(path.join(f.resources, BUILD_INFO_FILE)), false);
});

test('binds packaged bytes to the source frozen before electron-builder', t => {
  const f = fixture(t), expected = fingerprintFile(f.sourceJar);
  fs.writeFileSync(f.sourceJar, 'another backend');
  fs.copyFileSync(f.sourceJar, f.packaged);
  assert.throws(() => verifyPackagedJar({ ...f, expected }), /源 jar 已改变/);
});

test('matching jars produce a receipt containing the actual package digest and build identity', t => {
  const f = fixture(t), expected = fingerprintFile(f.sourceJar);
  fs.copyFileSync(f.sourceJar, f.packaged);
  const proof = verifyPackagedJar({ ...f, expected, buildId: 'fixture-build' });
  assert.equal(proof.source.sha256, expected.sha256);
  assert.equal(proof.packaged.sha256, expected.sha256);
  assert.equal(proof.buildId, 'fixture-build');
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(f.resources, BUILD_INFO_FILE))), proof);
});

function builderFixture(t, targets = ['portable']) {
  const f = fixture(t), sourceJar = fingerprintFile(f.sourceJar), buildId = 'fixture-build';
  fs.copyFileSync(f.sourceJar, f.packaged);
  const proof = verifyPackagedJar({ ...f, buildId });
  const packager = {}, arch = 1, eventFile = path.join(f.root, 'builder-events.jsonl');
  const context = { electronPlatformName: 'linux', arch, packager, targets: targets.map(name => ({ name })) };
  const record = recordPackagedContext(context, proof, eventFile);
  return { ...f, packager, arch, context, proof, record, eventFile, verify: () => verifyBuilderArtifacts(eventFile, { buildId, sourceJar }),
    complete(name, file = name + '.bin') {
      const filename = path.join(f.root, file);
      fs.writeFileSync(filename, 'fixture installer for ' + name);
      return recordCompletedArtifact({ packager, arch, target: { name }, file: filename });
    } };
}

test('new unrelated zip and old installers cannot replace actual builder completion events', t => {
  const f = builderFixture(t);
  fs.writeFileSync(path.join(f.root, 'unrelated.zip'), 'new unrelated bytes');
  fs.writeFileSync(path.join(f.root, 'old-installer.exe'), 'old bytes');
  assert.throws(f.verify, /未报告目标产物完成：portable/);
  const completed = f.complete('portable', 'actual.exe');
  const { artifacts } = f.verify();
  assert.equal(artifacts.length, 1);
  assert.equal(artifacts[0].path, completed.artifact.path);
  assert.equal(artifacts[0].sha256, completed.artifact.sha256);
});

test('every actual Linux target must complete; AppImage alone cannot substitute for deb', t => {
  const f = builderFixture(t, ['appImage', 'deb']);
  f.complete('appImage', 'fixture.AppImage');
  assert.throws(f.verify, /未报告目标产物完成：deb/);
  f.complete('deb', 'fixture.deb');
  assert.deepEqual(f.verify().artifacts.map(item => item.target), ['appImage', 'deb']);
});

test('auxiliary blockmap with null architecture cannot satisfy a main target', t => {
  const f = builderFixture(t, ['zip']);
  assert.equal(recordCompletedArtifact({ packager: f.packager, arch: null, target: { name: 'zip' }, file: 'unused.blockmap' }), null);
  assert.throws(f.verify, /未报告目标产物完成：zip/);
  f.complete('zip', 'fixture.zip');
  assert.equal(f.verify().artifacts.length, 1);
});

test('direct directory builds record their backend without requiring an artifact event', t => {
  const f = builderFixture(t, ['dir']);
  assert.deepEqual(f.record.targets, []);
  assert.equal(recordCompletedArtifact({ packager: f.packager, arch: f.arch, target: { name: 'dir' } }), null);
  // The outer installer entrypoint still cannot call this an installer success.
  assert.throws(f.verify, /目录构建不能声明整包成功/);
});

test('wrong build identity, unregistered target and modified installers cannot pass', t => {
  const f = builderFixture(t);
  assert.throws(() => recordCompletedArtifact({ packager: {}, arch: f.arch, target: { name: 'portable' } }), /缺少对应/);
  const receipt = f.complete('portable');
  fs.writeFileSync(receipt.artifact.path, 'changed after hook');
  assert.throws(f.verify, /安装包已改变/);
  assert.throws(() => verifyBuilderArtifacts(f.eventFile, { buildId: 'other-build', sourceJar: fingerprintFile(f.sourceJar) }), /构建身份不一致/);
});

test('artifact completion hook is wired to builder events and backend proof for each package context', t => {
  const f = builderFixture(t, ['zip']);
  const hook = require('../artifact-built.cjs').default;
  const file = path.join(f.root, 'hook.zip');
  fs.writeFileSync(file, 'completed by fixture builder');
  return hook({ packager: f.packager, arch: f.arch, target: { name: 'zip' }, file }).then(() => {
    assert.equal(f.verify().artifacts[0].path, file);
    const config = require('../package.json').build;
    assert.equal(config.artifactBuildCompleted, './artifact-built.cjs');
  });
});

test('locates resources on Windows, Linux and macOS using the electron product name', () => {
  const context = { appOutDir: '/fixture/out', packager: { appInfo: { productFilename: 'MiniAgent' } } };
  assert.equal(resourceDirectory({ ...context, electronPlatformName: 'win32' }), path.join('/fixture/out', 'resources'));
  assert.equal(resourceDirectory({ ...context, electronPlatformName: 'linux' }), path.join('/fixture/out', 'resources'));
  assert.equal(resourceDirectory({ ...context, electronPlatformName: 'darwin' }), path.join('/fixture/out', 'MiniAgent.app', 'Contents', 'Resources'));
});

test('a failed build preserves its failing phase and cannot reuse a previous success receipt', t => {
  const f = fixture(t);
  const previous = createBuildJournal(f.root, {});
  previous.update({ status: 'VERIFIED', phase: '打包安装包' });
  const current = createBuildJournal(f.root, { sourceJarPath: f.sourceJar });
  current.update({ phase: '下载 Chromium' });
  current.update({ status: 'FAILED', error: 'fixture material download failure' });
  const read = file => JSON.parse(fs.readFileSync(file, 'utf8'));
  const latest = read(path.join(f.root, 'last-build.json'));
  assert.equal(latest.buildId, current.receipt.buildId);
  assert.equal(latest.status, 'FAILED');
  assert.equal(latest.phase, '下载 Chromium');
  assert.equal(latest.error, 'fixture material download failure');
  assert.equal(read(previous.receipt.receiptPath).status, 'VERIFIED');
});

test('startup identifies the actual jar and reads only small packaging metadata', t => {
  const f = fixture(t);
  fs.copyFileSync(f.sourceJar, f.packaged);
  const bare = backendLaunchIdentity(f.packaged, true);
  assert.equal(bare.path, f.packaged);
  assert.equal(bare.buildId, undefined);
  const proof = verifyPackagedJar({ ...f, buildId: 'fixture-build' });
  const identity = backendLaunchIdentity(f.packaged, true);
  assert.equal(identity.buildId, proof.buildId);
  assert.equal(identity.packageVerifiedSha256, proof.packaged.sha256);
  // Package metadata is never treated as runtime hash verification.
  assert.equal(identity.sha256, undefined);
  fs.writeFileSync(path.join(f.resources, BUILD_INFO_FILE), 'bad metadata');
  assert.deepEqual(backendLaunchIdentity(f.packaged, true), bare);
});
