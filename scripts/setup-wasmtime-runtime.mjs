#!/usr/bin/env node
/** Download and verify pinned Wasmtime/WASI runtime artifacts; never executes extracted code. */
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { WASI_PYTHON_ARTIFACT, WASI_PYTHON_VERSION, WASMTIME_RUNTIME_MANIFEST, WASMTIME_VERSION } from './lib/wasmtime-runtime-manifest.mjs';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const MAX_REDIRECTS = 4;
const MAX_ARCHIVE_ENTRIES = 2048;
const MAX_ARCHIVE_BYTES = 32 * 1024 * 1024;
const MAX_TEXT_BYTES = 64 * 1024;
const PYTHON_LICENSE_URL = 'https://raw.githubusercontent.com/python/cpython/v3.12.0/LICENSE';
const PYTHON_LICENSE_SHA256 = '3b2f81fe21d181c499c59a256c8e1968455d6689d269aa85373bfb6af41da3bf';
const fail = code => { throw new Error(code); };
const validHash = value => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);

export function parseArguments(argv) {
  let parent = path.join(repository, '.tools', 'wasmtime');
  let help = false;
  const seen = new Set();
  for (let index = 0; index < argv.length; index++) {
    const argument = argv[index];
    if (argument === '--help') {
      if (seen.has('help')) fail('DUPLICATE_ARGUMENT');
      seen.add('help'); help = true; continue;
    }
    const separator = argument.indexOf('=');
    const name = separator < 0 ? argument : argument.slice(0, separator);
    if (name !== '--parent' || seen.has(name)) fail('INVALID_ARGUMENTS');
    seen.add(name);
    const value = separator < 0 ? argv[++index] : argument.slice(separator + 1);
    if (typeof value !== 'string' || !value || value.startsWith('--')) fail('INVALID_ARGUMENTS');
    parent = path.resolve(value);
  }
  return { parent, help };
}

export function selectRuntimeManifest(platform, architecture, manifest = WASMTIME_RUNTIME_MANIFEST) {
  const entry = manifest?.[platform]?.[architecture];
  if (!entry) fail('WASMTIME_UNSUPPORTED_PLATFORM');
  const requiredPins = [entry.archiveSha256, entry.librarySha256, WASI_PYTHON_ARTIFACT.sha256];
  if (requiredPins.some(pin => !validHash(pin))) fail('WASMTIME_SHA256_PIN_REQUIRED');
  return entry;
}

function assertHttpsUrl(raw, allowedHosts) {
  let url;
  try { url = new URL(raw); } catch { fail('WASMTIME_ARTIFACT_URL_INVALID'); }
  if (url.protocol !== 'https:' || url.username || url.password || url.hash || !allowedHosts.has(url.hostname))
    fail('WASMTIME_ARTIFACT_URL_INVALID');
  return url;
}

async function downloadPinned(urlText, expectedHash, maximumBytes, fetchImpl) {
  if (!validHash(expectedHash) || !Number.isSafeInteger(maximumBytes) || maximumBytes <= 0)
    fail('WASMTIME_SHA256_PIN_REQUIRED');
  const allowedHosts = new Set(['github.com', 'release-assets.githubusercontent.com', 'raw.githubusercontent.com']);
  let url = assertHttpsUrl(urlText, allowedHosts);
  let response;
  for (let redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
    try { response = await fetchImpl(url, { redirect: 'manual', signal: AbortSignal.timeout(120_000) }); }
    catch { fail('WASMTIME_DOWNLOAD_NETWORK_FAILED'); }
    if ([301, 302, 303, 307, 308].includes(response.status)) {
      if (redirects === MAX_REDIRECTS) fail('WASMTIME_REDIRECT_LIMIT');
      const location = response.headers.get('location');
      if (!location) fail('WASMTIME_REDIRECT_INVALID');
      url = assertHttpsUrl(new URL(location, url).href, allowedHosts);
      continue;
    }
    break;
  }
  if (!response?.ok || !response.body) fail('WASMTIME_DOWNLOAD_FAILED');
  const declaredLength = response.headers.get('content-length');
  if (declaredLength && (!/^\d+$/.test(declaredLength) || Number(declaredLength) > maximumBytes))
    fail('WASMTIME_ARTIFACT_TOO_LARGE');
  const chunks = [];
  let size = 0;
  for await (const chunk of response.body) {
    size += chunk.length;
    if (size > maximumBytes) fail('WASMTIME_ARTIFACT_TOO_LARGE');
    chunks.push(Buffer.from(chunk));
  }
  const bytes = Buffer.concat(chunks, size);
  if (crypto.createHash('sha256').update(bytes).digest('hex') !== expectedHash)
    fail('WASMTIME_ARTIFACT_HASH_MISMATCH');
  return bytes;
}

function directoryIdentity(directory) {
  const stat = fs.lstatSync(directory, { bigint: true });
  if (!stat.isDirectory() || stat.isSymbolicLink() || fs.realpathSync(directory) !== directory)
    fail('WASMTIME_OUTPUT_PARENT_UNSAFE');
  return { path: directory, dev: stat.dev, ino: stat.ino };
}

function sameDirectory(identity) {
  const actual = directoryIdentity(identity.path);
  if (actual.dev !== identity.dev || actual.ino !== identity.ino) fail('WASMTIME_OUTPUT_PARENT_CHANGED');
}

/** Remove only known names from our own pinned staging directory; never recurse or follow links. */
function cleanupStage(staging, identity, files) {
  sameDirectory(identity);
  const folders = new Set();
  for (const relative of files) {
    const filename = path.join(staging, ...relative.split('/'));
    if (!filename.startsWith(staging + path.sep)) fail('WASMTIME_OUTPUT_PATH_INVALID');
    try {
      const stat = fs.lstatSync(filename);
      if (!stat.isFile() || stat.isSymbolicLink() || fs.realpathSync(filename) !== filename)
        fail('WASMTIME_STAGING_CHANGED');
      fs.unlinkSync(filename);
    } catch (error) { if (error.code !== 'ENOENT') throw error; }
    let folder = path.dirname(filename);
    while (folder !== staging && folder.startsWith(staging + path.sep)) {
      folders.add(folder); folder = path.dirname(folder);
    }
  }
  for (const directory of [...folders].sort((a, b) => b.length - a.length)) {
    try { fs.rmdirSync(directory); } catch (error) { if (error.code !== 'ENOENT') throw error; }
  }
  sameDirectory(identity);
  fs.rmdirSync(staging);
}

function crc32(bytes) {
  let crc = 0xffffffff;
  for (const byte of bytes) {
    crc ^= byte;
    for (let bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ ((crc & 1) ? 0xedb88320 : 0);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function validArchivePath(name) {
  if (!name || name.includes('\\') || name.includes('\0') || name.startsWith('/') || /^[a-z]:/i.test(name))
    return false;
  const directory = name.endsWith('/');
  const parts = name.split('/');
  if (directory) parts.pop();
  return parts.length > 0 && parts.every(part => part && part !== '.' && part !== '..' && !part.includes(':'));
}

function materializeReviewedFiles(root, found) {
  fs.mkdirSync(root, { recursive: false });
  for (const [name, content] of found) {
    const destination = path.join(root, ...name.split('/'));
    if (!destination.startsWith(root + path.sep)) fail('WASMTIME_ARCHIVE_ENTRY_REJECTED');
    fs.mkdirSync(path.dirname(destination), { recursive: true });
    const fd = fs.openSync(destination, fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_WRONLY, 0o600);
    try { fs.writeFileSync(fd, content); fs.fsyncSync(fd); }
    finally { fs.closeSync(fd); }
  }
  return [...found.keys()];
}

/** Checks names and native tar type inventory before asking tar to stream selected members. */
export function validateTarInventory(namesText, detailsText, allowedFiles) {
  if (typeof namesText !== 'string' || typeof detailsText !== 'string' || !Array.isArray(allowedFiles))
    fail('WASMTIME_ARCHIVE_INVALID');
  const lines = value => value.replaceAll('\r\n', '\n').split('\n').filter(line => line.length > 0);
  const names = lines(namesText), details = lines(detailsText);
  if (!names.length || names.length > MAX_ARCHIVE_ENTRIES || details.length !== names.length)
    fail('WASMTIME_ARCHIVE_INVALID');
  const seen = new Set();
  const selected = new Set();
  const allowed = new Set(allowedFiles);
  for (let index = 0; index < names.length; index++) {
    const name = names[index], detail = details[index];
    if (!validArchivePath(name) || /[\x00-\x20\x7f]/.test(name) || seen.has(name.toLowerCase()))
      fail('WASMTIME_ARCHIVE_ENTRY_REJECTED');
    seen.add(name.toLowerCase());
    if (!/^[d-][rwxstST-]{9}\s/.test(detail)) fail('WASMTIME_ARCHIVE_LINK_REJECTED');
    if (!detail.endsWith(' ' + name) || (detail[0] === 'd') !== name.endsWith('/'))
      fail('WASMTIME_ARCHIVE_INVALID');
    if (allowed.has(name)) {
      if (detail[0] !== '-') fail('WASMTIME_ARCHIVE_ENTRY_REJECTED');
      selected.add(name);
    }
  }
  if (selected.size !== allowed.size || [...allowed].some(name => !selected.has(name)))
    fail('WASMTIME_ARCHIVE_ENTRIES_MISMATCH');
  return [...selected];
}

function systemTar() {
  const candidates = process.platform === 'win32'
    ? [path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'tar.exe')]
    : ['/usr/bin/tar', '/bin/tar'];
  for (const candidate of candidates) {
    try {
      const resolved = fs.realpathSync(candidate);
      if (fs.statSync(resolved).isFile()) return resolved;
    } catch { /* Try another explicit system path; never search the project/PATH. */ }
  }
  fail('WASMTIME_SYSTEM_TAR_REQUIRED');
}

/** Streams bytes through the system tar parser only; never extracts archive paths onto the host. */
export function extractPinnedTarXz(bytes, { root, allowedFiles, maximumExtractedBytes, runTar = spawnSync } = {}) {
  if (!Buffer.isBuffer(bytes) || bytes.length > MAX_ARCHIVE_BYTES || !path.isAbsolute(root)
      || !Array.isArray(allowedFiles) || !Number.isSafeInteger(maximumExtractedBytes) || maximumExtractedBytes <= 0
      || !bytes.subarray(0, 6).equals(Buffer.from([0xfd, 0x37, 0x7a, 0x58, 0x5a, 0])))
    fail('WASMTIME_ARCHIVE_INVALID');
  const archive = path.join(path.dirname(root), '.reviewed-' + crypto.randomBytes(16).toString('hex') + '.tar.xz');
  const fd = fs.openSync(archive, fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_WRONLY, 0o600);
  try { fs.writeFileSync(fd, bytes); fs.fsyncSync(fd); }
  finally { fs.closeSync(fd); }
  const tar = systemTar();
  const safeEnvironment = Object.fromEntries(Object.entries(process.env).filter(([name]) =>
    ['systemroot', 'windir', 'temp', 'tmp'].includes(name.toLowerCase())));
  safeEnvironment.LC_ALL = 'C'; safeEnvironment.LANG = 'C';
  const invoke = (argumentsValue, maxBuffer) => {
    const result = runTar(tar, argumentsValue, { cwd: path.dirname(root), env: safeEnvironment,
      shell: false, windowsHide: true, timeout: 30_000, maxBuffer,
      encoding: 'buffer', stdio: ['ignore', 'pipe', 'pipe'] });
    if (result.error || result.status !== 0 || !Buffer.isBuffer(result.stdout)
        || !Buffer.isBuffer(result.stderr) || result.stderr.length !== 0) fail('WASMTIME_TAR_FAILED');
    return result.stdout;
  };
  try {
    const names = invoke(['-tf', archive], 1024 * 1024).toString('utf8');
    const details = invoke(['-tvf', archive], 1024 * 1024).toString('utf8');
    const selected = validateTarInventory(names, details, allowedFiles);
    const files = new Map();
    let extracted = 0;
    for (const member of selected) {
      const content = invoke(['-xOf', archive, '--', member], maximumExtractedBytes + 1);
      extracted += content.length;
      if (extracted > maximumExtractedBytes) fail('WASMTIME_ARCHIVE_TOO_LARGE');
      files.set(member, content);
    }
    return materializeReviewedFiles(root, files);
  } finally {
    const stat = fs.lstatSync(archive);
    if (!stat.isFile() || stat.isSymbolicLink()) fail('WASMTIME_STAGING_CHANGED');
    fs.unlinkSync(archive);
  }
}

/** Restricted ZIP reader: validate the whole central directory, inflate only allow-listed files. */
export function extractPinnedZip(bytes, { root, allowedFiles, maximumExtractedBytes }) {
  if (!Buffer.isBuffer(bytes) || bytes.length > MAX_ARCHIVE_BYTES || !path.isAbsolute(root)
      || !Array.isArray(allowedFiles) || !Number.isSafeInteger(maximumExtractedBytes) || maximumExtractedBytes <= 0)
    fail('WASMTIME_ARCHIVE_INVALID');
  let eocd = -1;
  const minimum = Math.max(0, bytes.length - 65_557);
  for (let offset = bytes.length - 22; offset >= minimum; offset--) {
    if (bytes.readUInt32LE(offset) === 0x06054b50) { eocd = offset; break; }
  }
  if (eocd < 0) fail('WASMTIME_ARCHIVE_INVALID');
  const disk = bytes.readUInt16LE(eocd + 4), directoryDisk = bytes.readUInt16LE(eocd + 6);
  const diskEntries = bytes.readUInt16LE(eocd + 8), entryCount = bytes.readUInt16LE(eocd + 10);
  const directorySize = bytes.readUInt32LE(eocd + 12), directoryOffset = bytes.readUInt32LE(eocd + 16);
  const commentLength = bytes.readUInt16LE(eocd + 20);
  if (disk !== 0 || directoryDisk !== 0 || diskEntries !== entryCount || entryCount > MAX_ARCHIVE_ENTRIES
      || directoryOffset + directorySize !== eocd || eocd + 22 + commentLength !== bytes.length)
    fail('WASMTIME_ARCHIVE_INVALID');
  const allow = new Set(allowedFiles);
  const found = new Map();
  const allNames = new Set();
  let cursor = directoryOffset;
  let extracted = 0;
  for (let index = 0; index < entryCount; index++) {
    if (cursor + 46 > eocd || bytes.readUInt32LE(cursor) !== 0x02014b50) fail('WASMTIME_ARCHIVE_INVALID');
    const madeBy = bytes.readUInt16LE(cursor + 4) >>> 8;
    const flags = bytes.readUInt16LE(cursor + 8), method = bytes.readUInt16LE(cursor + 10);
    const expectedCrc = bytes.readUInt32LE(cursor + 16), compressedSize = bytes.readUInt32LE(cursor + 20);
    const uncompressedSize = bytes.readUInt32LE(cursor + 24);
    const nameLength = bytes.readUInt16LE(cursor + 28), extraLength = bytes.readUInt16LE(cursor + 30);
    const entryCommentLength = bytes.readUInt16LE(cursor + 32), externalAttributes = bytes.readUInt32LE(cursor + 38);
    const localOffset = bytes.readUInt32LE(cursor + 42);
    const end = cursor + 46 + nameLength + extraLength + entryCommentLength;
    if (end > eocd || flags & 0x0009 || ![0, 8].includes(method)
        || [compressedSize, uncompressedSize, localOffset].includes(0xffffffff)) fail('WASMTIME_ARCHIVE_INVALID');
    const nameBytes = bytes.subarray(cursor + 46, cursor + 46 + nameLength);
    let name;
    try { name = new TextDecoder('utf-8', { fatal: true }).decode(nameBytes); }
    catch { fail('WASMTIME_ARCHIVE_INVALID'); }
    if (!validArchivePath(name)) fail('WASMTIME_ARCHIVE_INVALID');
    const portableName = name.toLowerCase();
    if (allNames.has(portableName)) fail('WASMTIME_ARCHIVE_ENTRY_REJECTED');
    allNames.add(portableName);
    const unixMode = madeBy === 3 ? (externalAttributes >>> 16) & 0xf000 : 0;
    if (unixMode === 0xa000 || (unixMode !== 0 && unixMode !== 0x4000 && unixMode !== 0x8000))
      fail('WASMTIME_ARCHIVE_LINK_REJECTED');
    const isDirectory = name.endsWith('/');
    if (isDirectory) {
      if (uncompressedSize !== 0 || compressedSize !== 0 || method !== 0) fail('WASMTIME_ARCHIVE_INVALID');
      cursor = end;
      continue;
    }
    if (allow.has(name) && (found.has(name) || uncompressedSize > maximumExtractedBytes))
      fail('WASMTIME_ARCHIVE_ENTRY_REJECTED');
    if (!allow.has(name)) { cursor = end; continue; }
    extracted += uncompressedSize;
    if (extracted > maximumExtractedBytes) fail('WASMTIME_ARCHIVE_TOO_LARGE');
    if (localOffset + 30 > directoryOffset || bytes.readUInt32LE(localOffset) !== 0x04034b50)
      fail('WASMTIME_ARCHIVE_INVALID');
    const localFlags = bytes.readUInt16LE(localOffset + 6), localMethod = bytes.readUInt16LE(localOffset + 8);
    const localNameLength = bytes.readUInt16LE(localOffset + 26), localExtraLength = bytes.readUInt16LE(localOffset + 28);
    const localNameStart = localOffset + 30, dataOffset = localNameStart + localNameLength + localExtraLength;
    const dataEnd = dataOffset + compressedSize;
    if (localFlags !== flags || localMethod !== method || dataEnd > directoryOffset
        || localNameLength !== nameBytes.length || !bytes.subarray(localNameStart, localNameStart + localNameLength).equals(nameBytes))
      fail('WASMTIME_ARCHIVE_INVALID');
    const compressed = bytes.subarray(dataOffset, dataEnd);
    let content;
    try { content = method === 0 ? Buffer.from(compressed) : zlib.inflateRawSync(compressed, { maxOutputLength: uncompressedSize }); }
    catch { fail('WASMTIME_ARCHIVE_INVALID'); }
    if (content.length !== uncompressedSize || crc32(content) !== expectedCrc) fail('WASMTIME_ARCHIVE_INVALID');
    found.set(name, content);
    cursor = end;
  }
  if (cursor !== directoryOffset + directorySize || found.size !== allow.size
      || [...allow].some(name => !found.has(name))) fail('WASMTIME_ARCHIVE_ENTRIES_MISMATCH');
  return materializeReviewedFiles(root, found);
}

function assertSafeParent(parent) {
  const absolute = path.resolve(parent);
  if (absolute !== parent) fail('WASMTIME_OUTPUT_PATH_INVALID');
  const root = path.parse(absolute).root;
  let current = root;
  for (const component of absolute.slice(root.length).split(path.sep).filter(Boolean)) {
    current = path.join(current, component);
    try {
      const stat = fs.lstatSync(current);
      if (stat.isSymbolicLink() || !stat.isDirectory() || fs.realpathSync(current) !== current)
        fail('WASMTIME_OUTPUT_PARENT_UNSAFE');
    } catch (error) {
      if (error?.code !== 'ENOENT') throw error;
      fs.mkdirSync(current);
    }
  }
  return absolute;
}

function platformArchitecture(platform, architecture) {
  const platformName = ({ win32: 'win32', linux: 'linux', darwin: 'darwin' })[platform];
  const architectureName = ({ x64: 'x64', arm64: 'arm64' })[architecture];
  return platformName && architectureName ? `${platformName}-${architectureName}` : null;
}

export async function installWasmtimeRuntime({ parent, platform = process.platform, architecture = process.arch,
  fetchImpl = fetch, manifest = WASMTIME_RUNTIME_MANIFEST, pythonArtifact = WASI_PYTHON_ARTIFACT,
  pythonLicenseArtifact = { url: PYTHON_LICENSE_URL, sha256: PYTHON_LICENSE_SHA256 } } = {}) {
  const key = platformArchitecture(platform, architecture);
  if (!key) fail('WASMTIME_UNSUPPORTED_PLATFORM');
  const entry = manifest?.[platform]?.[architecture];
  if (!entry || !validHash(entry.archiveSha256) || !validHash(entry.librarySha256)
      || !validHash(pythonArtifact?.sha256)) fail(`WASMTIME_SHA256_PIN_REQUIRED:${key}`);
  const base = assertSafeParent(path.resolve(parent));
  const baseIdentity = directoryIdentity(base);
  const target = path.join(base, `${key}-v${WASMTIME_VERSION}-python${WASI_PYTHON_VERSION}`);
  if (fs.existsSync(target)) fail('WASMTIME_TARGET_EXISTS');
  const staging = fs.mkdtempSync(path.join(base, `.wasmtime-stage-${key}-`));
  const stagingIdentity = directoryIdentity(staging);
  const stagingFiles = new Set();
  try {
    const [archive, pythonModule, pythonLicense] = await Promise.all([
      downloadPinned(entry.archiveUrl, entry.archiveSha256, entry.archiveMaximumBytes ?? MAX_ARCHIVE_BYTES, fetchImpl),
      downloadPinned(pythonArtifact.url, pythonArtifact.sha256, pythonArtifact.maximumBytes ?? 32 * 1024 * 1024, fetchImpl),
      downloadPinned(pythonLicenseArtifact.url, pythonLicenseArtifact.sha256, MAX_TEXT_BYTES, fetchImpl)
    ]);
    if (!entry.libraryPath || !validHash(entry.librarySha256) || !validHash(entry.wasmtimeLicenseSha256))
      fail(`WASMTIME_SHA256_PIN_REQUIRED:${key}`);
    const extractor = entry.archiveFormat === 'tar.xz' ? extractPinnedTarXz : extractPinnedZip;
    const extracted = extractor(archive, { root: path.join(staging, 'archive'),
      allowedFiles: [entry.libraryPath, entry.wasmtimeLicensePath],
      maximumExtractedBytes: entry.libraryMaximumBytes + MAX_TEXT_BYTES });
    for (const name of extracted) stagingFiles.add('archive/' + name);
    const library = fs.readFileSync(path.join(staging, 'archive', entry.libraryPath));
    const wasmtimeLicense = fs.readFileSync(path.join(staging, 'archive', entry.wasmtimeLicensePath));
    if (crypto.createHash('sha256').update(library).digest('hex') !== entry.librarySha256
        || crypto.createHash('sha256').update(wasmtimeLicense).digest('hex') !== entry.wasmtimeLicenseSha256)
      fail('WASMTIME_ARTIFACT_HASH_MISMATCH');
    const libraryName = path.basename(entry.libraryPath);
    const files = [
      [libraryName, library],
      ['python-3.12.0.wasm', pythonModule],
      ['WASMTIME-LICENSE', wasmtimeLicense],
      ['PYTHON-LICENSE', pythonLicense]
    ];
    for (const [name, content] of files) {
      const fd = fs.openSync(path.join(staging, name), fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_WRONLY, 0o600);
      stagingFiles.add(name);
      try { fs.writeFileSync(fd, content); fs.fsyncSync(fd); }
      finally { fs.closeSync(fd); }
    }
    const result = {
      status: 'READY', releaseEligible: false, wasmtimeVersion: WASMTIME_VERSION,
      pythonVersion: WASI_PYTHON_VERSION, platform: key,
      library: { path: path.join(target, libraryName), sha256: entry.librarySha256 },
      pythonModule: { path: path.join(target, 'python-3.12.0.wasm'), sha256: pythonArtifact.sha256 },
      licenses: ['WASMTIME-LICENSE', 'PYTHON-LICENSE'].map(name => path.join(target, name)),
      environment: {
        MINI_AGENT_WASMTIME_ENABLED: 'true',
        MINI_AGENT_WASMTIME_LIBRARY: path.join(target, libraryName),
        MINI_AGENT_WASMTIME_LIBRARY_SHA256: entry.librarySha256,
        MINI_AGENT_WASI_PYTHON_MODULE: path.join(target, 'python-3.12.0.wasm'),
        MINI_AGENT_WASI_PYTHON_SHA256: pythonArtifact.sha256
      }
    };
    // Claim the final name exclusively. Never rename over an existing directory,
    // even if another process created an empty target while downloading.
    sameDirectory(baseIdentity);
    fs.mkdirSync(target);
    const targetIdentity = directoryIdentity(target);
    for (const [name] of files)
      fs.copyFileSync(path.join(staging, name), path.join(target, name), fs.constants.COPYFILE_EXCL);
    sameDirectory(targetIdentity);
    fs.writeFileSync(path.join(target, 'runtime-manifest.json'), JSON.stringify(result, null, 2) + '\n',
      { flag: 'wx', mode: 0o600 });
    cleanupStage(staging, stagingIdentity, stagingFiles);
    return result;
  } catch (error) {
    // This unique staging path is created by this invocation. No other path is deleted.
    try { cleanupStage(staging, stagingIdentity, stagingFiles); } catch { /* Preserve unknown entries for inspection. */ }
    throw error;
  }
}

async function main() {
  const options = parseArguments(process.argv.slice(2));
  if (options.help) {
    process.stdout.write('Usage: node scripts/setup-wasmtime-runtime.mjs [--parent <existing-or-new-directory>]\n'
      + 'Installs only checksum-pinned official runtime artifacts into a new versioned directory.\n'
      + 'No system installation, Docker, project files, user data, or existing runtime files are changed.\n'
      + 'Platform artifacts without a reviewed SHA-256 pin are refused before network access.\n');
    return;
  }
  const key = platformArchitecture(process.platform, process.arch);
  const result = await installWasmtimeRuntime({ parent: options.parent });
  process.stdout.write(JSON.stringify(result, null, 2) + '\n');
  process.stdout.write(`# PowerShell environment example (${key})\n`);
  for (const [name, value] of Object.entries(result.environment))
    process.stdout.write(`$env:${name} = '${value.replaceAll("'", "''")}'\n`);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => {
    process.stderr.write((/^[A-Z][A-Z0-9_:.-]+$/.test(error?.message) ? error.message : 'WASMTIME_SETUP_FAILED') + '\n');
    process.exitCode = 1;
  });
}
