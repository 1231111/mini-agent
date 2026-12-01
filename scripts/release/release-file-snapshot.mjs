import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';

const FILE_TYPE_MASK = BigInt(fs.constants.S_IFMT);
const REGULAR_FILE_TYPE = BigInt(fs.constants.S_IFREG);
const DIRECTORY_TYPE = BigInt(fs.constants.S_IFDIR);

function samePath(left, right) {
  const a = path.resolve(left), b = path.resolve(right);
  // Exact canonical spelling also fails closed on Windows directories that
  // enable case sensitivity; lowercase comparison would conflate two files.
  return a === b;
}

function statVersion(stat) {
  return [stat.dev, stat.ino, stat.mode & FILE_TYPE_MASK, stat.nlink, stat.size,
    stat.mtimeNs ?? BigInt(Math.round(stat.mtimeMs * 1_000_000)),
    stat.ctimeNs ?? BigInt(Math.round(stat.ctimeMs * 1_000_000))].map(String).join(':');
}

function statObject(stat) {
  return [stat.dev, stat.ino, stat.mode & FILE_TYPE_MASK].map(String).join(':');
}

function fail(code) { throw new Error(code); }

function hashOpenDescriptor(fd, maximumBytes, errorCode) {
  const digest = crypto.createHash('sha256');
  const buffer = Buffer.alloc(1024 * 1024);
  let bytes = 0;
  while (true) {
    const count = fs.readSync(fd, buffer, 0, buffer.length, bytes);
    if (count === 0) break;
    bytes += count;
    if (bytes > maximumBytes) fail(errorCode);
    digest.update(buffer.subarray(0, count));
  }
  return { size: bytes, sha256: digest.digest('hex') };
}

function pathSnapshot(filename, code) {
  const absolute = path.resolve(filename);
  const root = path.parse(absolute).root;
  if (!root || !samePath(absolute, filename)) fail(code);
  let current = root;
  const components = absolute.slice(root.length).split(path.sep).filter(Boolean);
  const chain = [];
  try {
    for (let index = 0; index < components.length; index++) {
      current = path.join(current, components[index]);
      const stat = fs.lstatSync(current, { bigint: true });
      if (stat.isSymbolicLink() || (stat.mode & FILE_TYPE_MASK) === 0n) fail(code);
      const resolved = fs.realpathSync(current);
      // On Windows this also rejects junctions and other reparse aliases whose
      // final path differs. On POSIX the same check supplements O_NOFOLLOW.
      if (!samePath(resolved, current)) fail(code);
      const final = index === components.length - 1;
      if (final) {
        if ((stat.mode & FILE_TYPE_MASK) !== REGULAR_FILE_TYPE || stat.nlink !== 1n) fail(code);
      } else if ((stat.mode & FILE_TYPE_MASK) !== DIRECTORY_TYPE) fail(code);
      chain.push({ path: current, object: statObject(stat), version: final ? statVersion(stat) : null });
    }
  } catch (error) {
    if (error?.message === code) throw error;
    fail(code);
  }
  if (!chain.length) fail(code);
  return { absolute, chain };
}

function samePathSnapshot(before, after, code) {
  if (before.chain.length !== after.chain.length) fail(code);
  for (let index = 0; index < before.chain.length; index++) {
    const first = before.chain[index], second = after.chain[index];
    if (!samePath(first.path, second.path) || first.object !== second.object
        || (first.version !== null && first.version !== second.version)) fail(code);
  }
}

export function createPrivateSnapshotDirectory() {
  const base = fs.realpathSync(os.tmpdir());
  const directory = fs.mkdtempSync(path.join(base, 'miniagent-release-snapshot-'));
  try {
    if (process.platform !== 'win32') fs.chmodSync(directory, 0o700);
    const stat = fs.lstatSync(directory, { bigint: true });
    if (!stat.isDirectory() || stat.isSymbolicLink() || !samePath(fs.realpathSync(directory), directory))
      fail('RELEASE_SNAPSHOT_STORAGE_UNSAFE');
    return directory;
  } catch (error) {
    try { fs.rmdirSync(directory); } catch { /* Preserve the primary failure. */ }
    if (/^[A-Z][A-Z0-9_]+$/.test(error?.message)) throw error;
    fail('RELEASE_SNAPSHOT_STORAGE_UNAVAILABLE');
  }
}

/**
 * Captures bytes from one open regular-file handle. Hashes are computed over the
 * captured stream, never by reopening the candidate path. The path, file ID,
 * link count and version are compared before/after; replacement or mutation
 * fails closed. Large release files are also copied into a private snapshot dir.
 */
export function captureFileSnapshot(filename, { maximumBytes, errorCode, snapshotDirectory,
  keepBytes = true, onCheckpoint } = {}) {
  if (!Number.isSafeInteger(maximumBytes) || maximumBytes < 0
      || typeof errorCode !== 'string' || !/^[A-Z][A-Z0-9_]+$/.test(errorCode)) fail('RELEASE_SNAPSHOT_ARGUMENT_INVALID');
  let opened;
  let snapshotFd;
  let snapshotPath;
  try {
    const before = pathSnapshot(filename, errorCode);
    const pathStat = fs.lstatSync(before.absolute, { bigint: true });
    if (pathStat.size > BigInt(maximumBytes)) fail(errorCode);
    onCheckpoint?.('before-open');
    const noFollow = process.platform === 'win32' ? 0 : (fs.constants.O_NOFOLLOW ?? 0);
    const nonBlocking = process.platform === 'win32' ? 0 : (fs.constants.O_NONBLOCK ?? 0);
    if (process.platform !== 'win32' && (!noFollow || !nonBlocking)) fail(errorCode);
    const closeOnExec = fs.constants.O_CLOEXEC ?? 0;
    opened = fs.openSync(before.absolute, fs.constants.O_RDONLY | noFollow | nonBlocking | closeOnExec);
    const sourceBefore = fs.fstatSync(opened, { bigint: true });
    if ((sourceBefore.mode & FILE_TYPE_MASK) !== REGULAR_FILE_TYPE
        || sourceBefore.nlink !== 1n || sourceBefore.size !== pathStat.size
        || statVersion(sourceBefore) !== statVersion(pathStat)) fail(errorCode);
    samePathSnapshot(before, pathSnapshot(before.absolute, errorCode), errorCode);
    onCheckpoint?.('after-open');

    const chunks = keepBytes ? [] : null;
    if (!keepBytes) {
      if (typeof snapshotDirectory !== 'string' || !path.isAbsolute(snapshotDirectory)) fail('RELEASE_SNAPSHOT_STORAGE_UNAVAILABLE');
      snapshotPath = path.join(snapshotDirectory, crypto.randomBytes(24).toString('hex') + '.snapshot');
      snapshotFd = fs.openSync(snapshotPath, fs.constants.O_CREAT | fs.constants.O_EXCL
        | fs.constants.O_WRONLY | closeOnExec, 0o600);
    }
    const digest = crypto.createHash('sha256');
    const buffer = Buffer.alloc(1024 * 1024);
    let bytesRead = 0;
    while (true) {
      const count = fs.readSync(opened, buffer, 0, buffer.length, bytesRead);
      if (count === 0) break;
      bytesRead += count;
      if (bytesRead > maximumBytes) fail(errorCode);
      const chunk = buffer.subarray(0, count);
      digest.update(chunk);
      if (keepBytes) chunks.push(Buffer.from(chunk));
      else {
        let written = 0;
        while (written < count) {
          const countWritten = fs.writeSync(snapshotFd, chunk, written, count - written);
          if (!Number.isSafeInteger(countWritten) || countWritten <= 0)
            fail('RELEASE_SNAPSHOT_STORAGE_UNAVAILABLE');
          written += countWritten;
        }
      }
      onCheckpoint?.('after-chunk');
    }
    if (bytesRead !== Number(sourceBefore.size)) fail(errorCode);
    onCheckpoint?.('before-final-check');
    const sha256 = digest.digest('hex');
    const capturedContent = hashOpenDescriptor(opened, maximumBytes, errorCode);
    if (capturedContent.size !== bytesRead || capturedContent.sha256 !== sha256) fail(errorCode);
    const sourceAfter = fs.fstatSync(opened, { bigint: true });
    if (statVersion(sourceBefore) !== statVersion(sourceAfter) || sourceAfter.nlink !== 1n
        || sourceAfter.size !== BigInt(bytesRead)) fail(errorCode);
    samePathSnapshot(before, pathSnapshot(before.absolute, errorCode), errorCode);
    const bytes = keepBytes ? Buffer.concat(chunks, bytesRead) : undefined;
    if (keepBytes && bytes.length !== bytesRead) fail(errorCode);
    if (snapshotFd !== undefined) {
      fs.fsyncSync(snapshotFd);
      const frozen = fs.fstatSync(snapshotFd, { bigint: true });
      if (!frozen.isFile() || frozen.nlink !== 1n || frozen.size !== BigInt(bytesRead)) fail('RELEASE_SNAPSHOT_STORAGE_UNAVAILABLE');
    }
    const result = { path: before.absolute, size: bytesRead, sha256, bytes,
      snapshotPath, verifyCurrent() {
        if (opened === undefined) fail(errorCode);
        const verifiedContent = hashOpenDescriptor(opened, maximumBytes, errorCode);
        if (verifiedContent.size !== bytesRead || verifiedContent.sha256 !== sha256
            || statVersion(fs.fstatSync(opened, { bigint: true })) !== statVersion(sourceBefore))
          fail(errorCode);
        samePathSnapshot(before, pathSnapshot(before.absolute, errorCode), errorCode);
      }, close() {
        if (snapshotFd !== undefined) { fs.closeSync(snapshotFd); snapshotFd = undefined; }
        if (opened !== undefined) { fs.closeSync(opened); opened = undefined; }
        if (snapshotPath) { fs.unlinkSync(snapshotPath); snapshotPath = undefined; }
      } };
    return result;
  } catch (error) {
    if (snapshotFd !== undefined) { try { fs.closeSync(snapshotFd); } catch { /* Preserve primary failure. */ } }
    if (opened !== undefined) { try { fs.closeSync(opened); } catch { /* Preserve primary failure. */ } }
    if (snapshotPath) { try { fs.unlinkSync(snapshotPath); } catch { /* Preserve primary failure. */ } }
    if (error?.message === errorCode || error?.message === 'RELEASE_SNAPSHOT_STORAGE_UNAVAILABLE'
        || error?.message === 'RELEASE_SNAPSHOT_STORAGE_UNSAFE') throw error;
    fail(errorCode);
  }
}

