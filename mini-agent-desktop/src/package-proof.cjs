const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const BUILD_INFO_FILE = 'desktop-build.json';
const packagedContexts = new WeakMap();

// Hash large jars in bounded memory; source and packaged bytes must agree.
function fingerprintFile(filename) {
  const fd = fs.openSync(filename, 'r');
  try {
    const before = fs.fstatSync(fd);
    if (!before.isFile() || before.size === 0) throw new Error(`构建输入不是非空文件：${filename}`);
    const hash = crypto.createHash('sha256');
    const buffer = Buffer.alloc(1024 * 1024);
    let length;
    while ((length = fs.readSync(fd, buffer, 0, buffer.length, null)) > 0) hash.update(buffer.subarray(0, length));
    const after = fs.fstatSync(fd);
    if (before.size !== after.size || before.mtimeMs !== after.mtimeMs || before.ctimeMs !== after.ctimeMs) {
      throw new Error(`计算校验和时文件发生变化：${filename}`);
    }
    return { path: path.resolve(filename), size: after.size, sha256: hash.digest('hex'), modifiedAt: after.mtime.toISOString() };
  } finally { fs.closeSync(fd); }
}

function resourceDirectory(context) {
  return context.electronPlatformName === 'darwin'
    ? path.join(context.appOutDir, `${context.packager.appInfo.productFilename}.app`, 'Contents', 'Resources')
    : path.join(context.appOutDir, 'resources');
}

function verifyPackagedJar({ sourceJar, resources, expected, buildId, startedAt }) {
  const source = fingerprintFile(sourceJar);
  if (expected && (source.sha256 !== expected.sha256 || source.size !== Number(expected.size))) {
    throw new Error('打包期间源 jar 已改变，拒绝发布混合版本；请重新运行完整构建。');
  }
  const packaged = fingerprintFile(path.join(resources, 'mini-agent-app.jar'));
  if (source.sha256 !== packaged.sha256 || source.size !== packaged.size) {
    throw new Error(`打包 jar 与本次输入不一致，拒绝把旧后端当作成功产物。\n源：${source.path}\n包：${packaged.path}`);
  }
  const proof = { schemaVersion: 1, buildId: buildId || crypto.randomUUID(),
    startedAt: startedAt || new Date().toISOString(), verifiedAt: new Date().toISOString(), source, packaged };
  fs.writeFileSync(path.join(resources, BUILD_INFO_FILE), JSON.stringify(proof, null, 2) + '\n');
  return proof;
}

function appendBuilderEvent(file, event) {
  if (file) fs.appendFileSync(file, JSON.stringify(event) + '\n');
}

function recordPackagedContext(context, proof, eventFile) {
  const record = { kind: 'package', schemaVersion: 1, buildId: proof.buildId, packageId: crypto.randomUUID(),
    platform: context.electronPlatformName, arch: context.arch,
    // Capture actual builder objects; do not duplicate platform target defaults.
    targets: [...new Set(context.targets.map(target => target.name).filter(name => name !== 'dir'))],
    source: proof.source, packaged: proof.packaged };
  let records = packagedContexts.get(context.packager);
  if (!records) { records = new Map(); packagedContexts.set(context.packager, records); }
  records.set(context.arch, { record, eventFile });
  appendBuilderEvent(eventFile, record);
  return record;
}

function recordCompletedArtifact(event) {
  // electron-builder also reports .blockmap with arch=null. Such auxiliaries
  // must not satisfy coverage for the installer's target.
  if (event.arch == null || !event.target || event.target.name === 'dir') return null;
  const registered = packagedContexts.get(event.packager)?.get(event.arch);
  if (!registered || !registered.record.targets.includes(event.target.name)) {
    throw new Error('产物完成事件缺少对应的已核验后端目标，拒绝记录成功。');
  }
  const { record, eventFile } = registered;
  const artifact = fingerprintFile(event.file);
  const receipt = { kind: 'artifact', schemaVersion: 1, buildId: record.buildId,
    packageId: record.packageId, platform: record.platform, arch: event.arch, target: event.target.name,
    backendSha256: record.packaged.sha256, artifact };
  appendBuilderEvent(eventFile, receipt);
  return receipt;
}

function verifyBuilderArtifacts(eventFile, { buildId, sourceJar }) {
  if (!fs.existsSync(eventFile) || fs.statSync(eventFile).size > 1024 * 1024) {
    throw new Error('缺少有效的本次 electron-builder 完成回执。');
  }
  const events = fs.readFileSync(eventFile, 'utf8').split(/\r?\n/).filter(Boolean).map(line => JSON.parse(line));
  if (events.some(event => event.schemaVersion !== 1 || event.buildId !== buildId
      || !['package', 'artifact'].includes(event.kind))) throw new Error('打包回执与本次构建身份不一致。');
  const packages = new Map(), artifacts = [];
  for (const event of events.filter(item => item.kind === 'package')) {
    if (!event.packageId || packages.has(event.packageId) || event.source?.sha256 !== sourceJar.sha256
        || event.packaged?.sha256 !== sourceJar.sha256 || event.source?.size !== sourceJar.size
        || event.packaged?.size !== sourceJar.size || !Array.isArray(event.targets)) {
      throw new Error('后端回执与本次输入不一致。');
    }
    const current = fingerprintFile(event.packaged.path);
    if (current.sha256 !== sourceJar.sha256) throw new Error('afterPack 之后打包 jar 已改变。');
    packages.set(event.packageId, { ...event, covered: new Set() });
  }
  if (!packages.size) throw new Error('缺少本次 afterPack 后端校验回执。');
  const seen = new Set();
  for (const event of events.filter(item => item.kind === 'artifact')) {
    const packaged = packages.get(event.packageId);
    if (!packaged || event.platform !== packaged.platform || event.arch !== packaged.arch
        || !packaged.targets.includes(event.target) || event.backendSha256 !== sourceJar.sha256
        || !event.artifact?.path || seen.has(event.artifact.path)) throw new Error('产物回执未绑定本次已核验的后端目标。');
    const current = fingerprintFile(event.artifact.path);
    if (current.sha256 !== event.artifact.sha256 || current.size !== event.artifact.size) {
      throw new Error('产物完成回执之后安装包已改变。');
    }
    seen.add(event.artifact.path);
    packaged.covered.add(event.target);
    artifacts.push({ ...current, target: event.target, packageId: event.packageId });
  }
  for (const packaged of packages.values()) {
    const missing = packaged.targets.filter(target => !packaged.covered.has(target));
    if (missing.length) throw new Error(`electron-builder 未报告目标产物完成：${missing.join(', ')}`);
  }
  if (!artifacts.length) throw new Error('本次构建没有报告安装包产物；目录构建不能声明整包成功。');
  return { artifacts, packagedJars: [...packages.values()].map(item => item.packaged) };
}

function createBuildJournal(directory, details) {
  const buildId = crypto.randomUUID();
  const receipt = { ...details, schemaVersion: 1, buildId, startedAt: new Date().toISOString(), status: 'RUNNING',
    phase: 'preflight', outputDirectory: directory, receiptPath: path.join(directory, 'build-receipts', `${buildId}.json`) };
  return { receipt, update(fields) {
    Object.assign(receipt, fields, { updatedAt: new Date().toISOString() });
    const body = JSON.stringify(receipt, null, 2) + '\n';
    fs.mkdirSync(path.dirname(receipt.receiptPath), { recursive: true });
    fs.writeFileSync(receipt.receiptPath, body);
    fs.writeFileSync(path.join(directory, 'last-build.json'), body);
  } };
}

// Startup logs read only small metadata, never hash a 500 MB jar on the UI thread.
function backendLaunchIdentity(jarPath, packaged) {
  const stat = fs.statSync(jarPath);
  const identity = { path: path.resolve(jarPath), size: stat.size, modifiedAt: stat.mtime.toISOString() };
  if (!packaged) return identity;
  try {
    const file = path.join(path.dirname(jarPath), BUILD_INFO_FILE);
    if (fs.statSync(file).size > 16384) return identity;
    const proof = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (proof.schemaVersion === 1 && typeof proof.buildId === 'string' && proof.buildId.length <= 128
        && proof.packaged?.size === stat.size && /^[a-f0-9]{64}$/.test(proof.packaged?.sha256)) {
      identity.buildId = proof.buildId;
      identity.packageVerifiedSha256 = proof.packaged.sha256;
    }
  } catch { /* Older packages have no receipt; always log the actual jar path. */ }
  return identity;
}

module.exports = { BUILD_INFO_FILE, fingerprintFile, resourceDirectory, verifyPackagedJar,
  recordPackagedContext, recordCompletedArtifact, verifyBuilderArtifacts, createBuildJournal, backendLaunchIdentity };
