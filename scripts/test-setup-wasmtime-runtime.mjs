import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { extractPinnedZip, installWasmtimeRuntime, parseArguments, selectRuntimeManifest, validateTarInventory } from './setup-wasmtime-runtime.mjs';
import { WASMTIME_RUNTIME_MANIFEST } from './lib/wasmtime-runtime-manifest.mjs';

const hash = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
function fixture(t) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'miniagent-runtime-setup-')));
  t.after(() => {
    assert.equal(path.dirname(root), fs.realpathSync(os.tmpdir()));
    assert.ok(path.basename(root).startsWith('miniagent-runtime-setup-'));
    fs.rmSync(root, { recursive: true, force: true });
  });
  return root;
}

function crc32(bytes) {
  let value = 0xffffffff;
  for (const byte of bytes) {
    value ^= byte;
    for (let index = 0; index < 8; index++) value = (value >>> 1) ^ ((value & 1) ? 0xedb88320 : 0);
  }
  return (value ^ 0xffffffff) >>> 0;
}

/** Small stored ZIP fixtures; the setup script never invokes an external unzip tool. */
function zip(entries) {
  const local = [], central = [];
  let offset = 0;
  for (const entry of entries) {
    const name = Buffer.from(entry.name), content = Buffer.from(entry.content ?? '');
    const first = Buffer.alloc(30), second = Buffer.alloc(46);
    first.writeUInt32LE(0x04034b50); first.writeUInt16LE(20, 4);
    first.writeUInt32LE(crc32(content), 14); first.writeUInt32LE(content.length, 18);
    first.writeUInt32LE(content.length, 22); first.writeUInt16LE(name.length, 26);
    second.writeUInt32LE(0x02014b50); second.writeUInt16LE(entry.unixMode ? 0x0314 : 20, 4);
    second.writeUInt16LE(20, 6); second.writeUInt32LE(crc32(content), 16);
    second.writeUInt32LE(content.length, 20); second.writeUInt32LE(content.length, 24);
    second.writeUInt16LE(name.length, 28); second.writeUInt32LE(offset, 42);
    if (entry.unixMode) second.writeUInt32LE((entry.unixMode << 16) >>> 0, 38);
    local.push(first, name, content); central.push(second, name);
    offset += first.length + name.length + content.length;
  }
  const directory = Buffer.concat(central), end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50); end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10); end.writeUInt32LE(directory.length, 12); end.writeUInt32LE(offset, 16);
  return Buffer.concat([...local, directory, end]);
}

function installInputs(t) {
  const parent = fixture(t);
  const library = Buffer.from('trusted library fixture'), module = Buffer.from('trusted wasm fixture');
  const wasmtimeLicense = Buffer.from('wasmtime license'), pythonLicense = Buffer.from('python license');
  const archive = zip([{ name: 'runtime/lib/wasmtime.dll', content: library },
    { name: 'runtime/LICENSE', content: wasmtimeLicense }, { name: 'runtime/include/unused.h', content: 'not extracted' }]);
  const entry = { archiveUrl: 'https://github.com/bytecodealliance/wasmtime/releases/download/v51.0.0/fixture.zip',
    archiveSha256: hash(archive), archiveMaximumBytes: 100000,
    libraryPath: 'runtime/lib/wasmtime.dll', librarySha256: hash(library), libraryMaximumBytes: 1024,
    wasmtimeLicensePath: 'runtime/LICENSE', wasmtimeLicenseSha256: hash(wasmtimeLicense) };
  const pythonArtifact = { url: 'https://github.com/vmware-labs/runtime/releases/download/test/python.wasm',
    sha256: hash(module), maximumBytes: 1024 };
  const pythonLicenseArtifact = { url: 'https://raw.githubusercontent.com/python/cpython/v3.12.0/LICENSE',
    sha256: hash(pythonLicense) };
  const responses = new Map([[entry.archiveUrl, archive], [pythonArtifact.url, module], [pythonLicenseArtifact.url, pythonLicense]]);
  return { parent, entry, archive, module, library, responses,
    options: { parent, platform: 'win32', architecture: 'x64', manifest: { win32: { x64: entry } },
      pythonArtifact, pythonLicenseArtifact, fetchImpl: async url => new Response(responses.get(String(url))) } };
}

test('CLI accepts only a parent directory and never accepts arbitrary URLs or hash overrides', () => {
  assert.equal(parseArguments(['--parent', 'with spaces']).parent, path.resolve('with spaces'));
  for (const argumentsValue of [['--url', 'https://malicious.example'], ['--sha256', 'a'.repeat(64)],
    ['--parent', 'x', '--parent', 'y'], ['--parent']]) assert.throws(() => parseArguments(argumentsValue));
});

test('all four Wasmtime release archives have explicit reviewed pins; no platform uses an operator-provided digest', async t => {
  assert.equal(selectRuntimeManifest('win32', 'x64').librarySha256,
    'f16bb1d2d866d927d62f39fc316a74eb1fbc16be6e203436872e99b30c57ab56');
  assert.equal(selectRuntimeManifest('linux', 'x64').librarySha256,
    'e3b6f82a76730979875b0c336e573583e1bd9deb052ac44be771e19b1dc51e00');
  assert.equal(selectRuntimeManifest('linux', 'arm64').librarySha256,
    'ed81f5ae191b0215640b9ea6df1ea16205240e70f2c238333065badca78cd3c2');
  assert.equal(selectRuntimeManifest('darwin', 'x64').librarySha256,
    'fb86673b93e96b16402b2172153edb573e53802295245ed068e7875199d8fe3b');
  assert.equal(selectRuntimeManifest('darwin', 'arm64').librarySha256,
    '630a2ffb03cd3b07b9a7f0056b338c08d588e5afc4fdf91cee6ee61fd4a33aa7');
  assert.throws(() => selectRuntimeManifest('linux', 'ia32'), /WASMTIME_UNSUPPORTED_PLATFORM/);
  const parent = path.join(fixture(t), 'never-created');
  await assert.rejects(installWasmtimeRuntime({ parent, platform: 'linux', architecture: 'x64',
    manifest: { linux: { x64: { ...WASMTIME_RUNTIME_MANIFEST.linux.x64, archiveSha256: null } } },
    fetchImpl: async () => assert.fail('an unpinned platform must not download') }), /WASMTIME_SHA256_PIN_REQUIRED:linux-x64/);
  assert.equal(fs.existsSync(parent), false);
});

test('tar inventory permits regular files only and rejects traversal, links, duplicates and type drift', () => {
  const root = 'wasmtime/libwasmtime.so';
  const names = ['package/', 'package/lib/', root, 'package/LICENSE'].join('\n') + '\n';
  const details = ['drwxr-xr-x 0/0 package/', 'drwxr-xr-x 0/0 package/lib/',
    '-rw-r--r-- 0/0 ' + root, '-rw-r--r-- 0/0 package/LICENSE'].join('\n') + '\n';
  assert.deepEqual(validateTarInventory(names, details, [root]), [root]);
  assert.throws(() => validateTarInventory('../escape.so\n', '-rw-r--r-- 0/0 ../escape.so\n', ['../escape.so']),
    /WASMTIME_ARCHIVE_ENTRY_REJECTED/);
  assert.throws(() => validateTarInventory('link.so\n', 'lrwxrwxrwx 0/0 link.so -> target\n', ['link.so']),
    /WASMTIME_ARCHIVE_LINK_REJECTED/);
  assert.throws(() => validateTarInventory('lib.so\nlib.so\n', '-rw-r--r-- 0/0 lib.so\n-rw-r--r-- 0/0 lib.so\n', ['lib.so']),
    /WASMTIME_ARCHIVE_ENTRY_REJECTED/);
  assert.throws(() => validateTarInventory('lib.so\n', 'hrw-r--r-- 0/0 lib.so link to other\n', ['lib.so']),
    /WASMTIME_ARCHIVE_LINK_REJECTED/);
});

test('valid ZIP extracts only exact reviewed files without executing or copying other entries', t => {
  const root = path.join(fixture(t), 'new-root');
  const bytes = zip([{ name: 'package/lib.dll', content: 'trusted' }, { name: 'package/unwanted.exe', content: 'do not run' }]);
  const files = extractPinnedZip(bytes, { root, allowedFiles: ['package/lib.dll'], maximumExtractedBytes: 100 });
  assert.deepEqual(files, ['package/lib.dll']);
  assert.equal(fs.readFileSync(path.join(root, 'package/lib.dll'), 'utf8'), 'trusted');
  assert.equal(fs.existsSync(path.join(root, 'package/unwanted.exe')), false);
});

test('ZIP traversal, absolute names, backslashes, duplicates, symlinks and device entries are rejected', t => {
  const parent = fixture(t);
  const unsafe = [
    [{ name: '../outside.dll' }], [{ name: '/outside.dll' }], [{ name: 'C:/outside.dll' }],
    [{ name: 'package\\outside.dll' }], [{ name: 'package/a.dll' }, { name: 'package/A.dll' }],
    [{ name: 'package/a.dll', unixMode: 0xa000 }], [{ name: 'package/a.dll', unixMode: 0x2000 }]
  ];
  for (let index = 0; index < unsafe.length; index++) {
    const root = path.join(parent, 'case-' + index);
    assert.throws(() => extractPinnedZip(zip(unsafe[index]), { root, allowedFiles: ['package/a.dll'], maximumExtractedBytes: 100 }),
      /WASMTIME_ARCHIVE_/);
    assert.equal(fs.existsSync(root), false);
  }
});

test('ZIP checksum, declared extraction budget and missing reviewed files fail before publication', t => {
  const parent = fixture(t), good = zip([{ name: 'library.dll', content: '12345678' }]);
  const corrupt = Buffer.from(good); corrupt[30 + Buffer.byteLength('library.dll')] ^= 1;
  assert.throws(() => extractPinnedZip(corrupt, { root: path.join(parent, 'corrupt'),
    allowedFiles: ['library.dll'], maximumExtractedBytes: 100 }), /WASMTIME_ARCHIVE_INVALID/);
  assert.throws(() => extractPinnedZip(good, { root: path.join(parent, 'budget'),
    allowedFiles: ['library.dll'], maximumExtractedBytes: 7 }), /WASMTIME_ARCHIVE_/);
  assert.throws(() => extractPinnedZip(good, { root: path.join(parent, 'missing'),
    allowedFiles: ['absent.dll'], maximumExtractedBytes: 100 }), /WASMTIME_ARCHIVE_ENTRIES_MISMATCH/);
});

test('install publishes reviewed bytes, licenses and explicit absolute environment configuration', async t => {
  const setup = installInputs(t);
  const report = await installWasmtimeRuntime(setup.options);
  assert.equal(report.status, 'READY'); assert.equal(report.releaseEligible, false);
  assert.equal(report.environment.MINI_AGENT_WASMTIME_ENABLED, 'true');
  assert.equal(path.isAbsolute(report.library.path), true);
  assert.deepEqual(fs.readFileSync(report.library.path), setup.library);
  assert.deepEqual(fs.readFileSync(report.pythonModule.path), setup.module);
  assert.equal(fs.existsSync(path.join(path.dirname(report.library.path), 'runtime-manifest.json')), true);
  assert.equal(fs.readdirSync(setup.parent).some(name => name.startsWith('.wasmtime-stage-')), false);
});

test('an existing versioned installation is preserved and rejected before any network access', async t => {
  const setup = installInputs(t), installed = await installWasmtimeRuntime(setup.options);
  const marker = path.join(path.dirname(installed.library.path), 'operator-file.txt');
  fs.writeFileSync(marker, 'keep existing material');
  await assert.rejects(installWasmtimeRuntime({ ...setup.options,
    fetchImpl: async () => assert.fail('existing target must reject before network') }), /WASMTIME_TARGET_EXISTS/);
  assert.equal(fs.readFileSync(marker, 'utf8'), 'keep existing material');
});

test('wrong hashes and oversized bodies never publish runtime files', async t => {
  const setup = installInputs(t);
  const entry = { ...setup.entry, archiveSha256: '0'.repeat(64) };
  await assert.rejects(installWasmtimeRuntime({ ...setup.options, manifest: { win32: { x64: entry } } }),
    /WASMTIME_ARTIFACT_HASH_MISMATCH/);
  assert.deepEqual(fs.readdirSync(setup.parent), []);
  const huge = new Response(Buffer.alloc(1025), { headers: { 'content-length': '1025' } });
  await assert.rejects(installWasmtimeRuntime({ ...setup.options,
    fetchImpl: async url => String(url).endsWith('python.wasm') ? huge : new Response(setup.responses.get(String(url))) }),
  /WASMTIME_ARTIFACT_TOO_LARGE/);
  assert.deepEqual(fs.readdirSync(setup.parent), []);
});

test('download redirects cannot leave the fixed official hosts', async t => {
  const setup = installInputs(t);
  await assert.rejects(installWasmtimeRuntime({ ...setup.options,
    fetchImpl: async () => new Response(null, { status: 302, headers: { location: 'https://untrusted.example/payload' } }) }),
  /WASMTIME_ARTIFACT_URL_INVALID/);
  assert.deepEqual(fs.readdirSync(setup.parent), []);
});

test('linked output parents are rejected without replacing the link or target', async t => {
  const setup = installInputs(t), outer = fixture(t), alias = path.join(outer, 'alias');
  try { fs.symlinkSync(setup.parent, alias, process.platform === 'win32' ? 'junction' : 'dir'); }
  catch { return t.skip('host cannot create a directory link fixture'); }
  await assert.rejects(installWasmtimeRuntime({ ...setup.options, parent: alias }), /WASMTIME_OUTPUT_PARENT_UNSAFE/);
  assert.equal(fs.lstatSync(alias).isSymbolicLink(), true);
  assert.deepEqual(fs.readdirSync(setup.parent), []);
});
