package com.miniagent.agent.sandbox.artifact;

import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Deterministic, bounded, path-only manifest codec for immutable sandbox input bundles. */
public final class SandboxBundleCodec {
    public static final int FORMAT_VERSION = 1;
    public static final long DEFAULT_MAX_BUNDLE_BYTES = 64L * 1024 * 1024;
    public static final int DEFAULT_MAX_FILES = 1024;
    public static final int MAX_PATH_BYTES = 2048;
    public static final int MAX_PATH_DEPTH = 64;
    private static final byte[] MAGIC = "MABNDL01".getBytes(StandardCharsets.US_ASCII);
    private static final int SHA256_BYTES = 32;
    private static final int HASH_CHUNK_BYTES = 32 * 1024;
    private static final Set<String> WINDOWS_DEVICES = Set.of(
            "con", "prn", "aux", "nul", "clock$", "conin$", "conout$",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9",
            "com¹", "com²", "com³", "lpt¹", "lpt²", "lpt³");

    private final long maximumBundleBytes;
    private final int maximumFiles;

    public SandboxBundleCodec() {
        this(DEFAULT_MAX_BUNDLE_BYTES, DEFAULT_MAX_FILES);
    }

    public SandboxBundleCodec(long maximumBundleBytes, int maximumFiles) {
        if (maximumBundleBytes <= MAGIC.length + Integer.BYTES || maximumBundleBytes > DEFAULT_MAX_BUNDLE_BYTES
                || maximumFiles <= 0 || maximumFiles > DEFAULT_MAX_FILES) {
            throw new IllegalArgumentException("sandbox bundle limits are invalid");
        }
        this.maximumBundleBytes = maximumBundleBytes;
        this.maximumFiles = maximumFiles;
    }

    /** An immutable entry: constructor input and accessor output are both defensively copied. */
    public record Entry(String relativePath, byte[] content) {
        public Entry {
            if (relativePath == null || content == null) throw new IllegalArgumentException("bundle entry is incomplete");
            if (content.length > DEFAULT_MAX_BUNDLE_BYTES)
                throw new IllegalArgumentException("bundle entry exceeds the default byte limit");
            content = content.clone();
        }

        @Override public byte[] content() { return content.clone(); }
    }

    /** Packs a sorted, canonical bundle in memory, bounded by the configured wire-size ceiling. */
    public byte[] encode(List<Entry> entries) throws IOException {
        List<PreparedEntry> prepared = prepare(entries);
        long wireBytes = wireSize(prepared);
        if (wireBytes > maximumBundleBytes) throw new IOException("sandbox bundle exceeds its byte limit");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.toIntExact(wireBytes));
        writePrepared(prepared, bytes);
        return bytes.toByteArray();
    }

    long maximumBundleBytes() { return maximumBundleBytes; }

    /** Decodes already bounded immutable bytes without creating any host path. */
    public List<Entry> decode(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length > maximumBundleBytes) throw new IOException("sandbox bundle exceeds its byte limit");
        byte[] frozen = encoded.clone();
        validate(new java.io.ByteArrayInputStream(frozen));
        DataInputStream input = new DataInputStream(new java.io.ByteArrayInputStream(frozen));
        input.skipNBytes(MAGIC.length);
        int count = input.readInt();
        List<Entry> entries = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            String path = decodePath(input.readNBytes(input.readInt()));
            long length = input.readLong();
            input.skipNBytes(SHA256_BYTES);
            byte[] content = input.readNBytes(Math.toIntExact(length));
            if (content.length != length) throw new IOException("sandbox bundle entry is truncated");
            entries.add(new Entry(path, content));
        }
        return List.copyOf(entries);
    }

    /** Validates a bundle as a stream without extracting or trusting any supplied host path. */
    public SandboxInputArtifact validate(InputStream source) throws IOException {
        if (source == null) throw new IllegalArgumentException("bundle stream is required");
        MessageDigest bundleDigest = sha256();
        LimitedDigestInputStream limited = new LimitedDigestInputStream(source, bundleDigest, maximumBundleBytes);
        DataInputStream input = new DataInputStream(limited);
        byte[] magic = input.readNBytes(MAGIC.length);
        if (!Arrays.equals(magic, MAGIC)) throw new IOException("sandbox bundle header is invalid");
        int count = input.readInt();
        if (count <= 0 || count > maximumFiles) throw new IOException("sandbox bundle file count is invalid");

        PathIndex paths = new PathIndex();
        byte[] previousPath = null;
        long contentBytes = 0;
        byte[] buffer = new byte[HASH_CHUNK_BYTES];
        for (int index = 0; index < count; index++) {
            int pathLength = input.readInt();
            if (pathLength <= 0 || pathLength > MAX_PATH_BYTES) throw new IOException("sandbox bundle path length is invalid");
            byte[] pathBytes = input.readNBytes(pathLength);
            if (pathBytes.length != pathLength) throw new IOException("sandbox bundle path is truncated");
            String path = decodePath(pathBytes);
            try { validatePath(path); }
            catch (IllegalArgumentException invalid) { throw new IOException("sandbox bundle path is invalid", invalid); }
            if (previousPath != null && compareUnsigned(previousPath, pathBytes) >= 0)
                throw new IOException("sandbox bundle entries are not strictly sorted");
            previousPath = pathBytes;
            try { paths.register(path); }
            catch (IllegalArgumentException collision) { throw new IOException("sandbox bundle paths collide", collision); }

            long entryLength = input.readLong();
            if (entryLength < 0 || entryLength > maximumBundleBytes)
                throw new IOException("sandbox bundle entry length is invalid");
            try { contentBytes = Math.addExact(contentBytes, entryLength); }
            catch (ArithmeticException overflow) { throw new IOException("sandbox bundle byte count overflow", overflow); }
            if (contentBytes > maximumBundleBytes) throw new IOException("sandbox bundle content exceeds its byte limit");
            byte[] expectedHash = input.readNBytes(SHA256_BYTES);
            if (expectedHash.length != SHA256_BYTES) throw new IOException("sandbox bundle entry digest is truncated");
            MessageDigest entryDigest = sha256();
            long remaining = entryLength;
            while (remaining > 0) {
                int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) throw new IOException("sandbox bundle entry content is truncated");
                if (read == 0) {
                    int one = input.read();
                    if (one < 0) throw new IOException("sandbox bundle entry content is truncated");
                    entryDigest.update((byte) one);
                    remaining--;
                    continue;
                }
                entryDigest.update(buffer, 0, read);
                remaining -= read;
            }
            if (!MessageDigest.isEqual(expectedHash, entryDigest.digest()))
                throw new IOException("sandbox bundle entry digest does not match its content");
        }
        if (input.read() != -1) throw new IOException("sandbox bundle contains trailing bytes");
        long wireBytes = limited.count();
        if (wireBytes <= 0 || wireBytes > maximumBundleBytes)
            throw new IOException("sandbox bundle byte count is invalid");
        String digest = java.util.HexFormat.of().formatHex(bundleDigest.digest());
        return new SandboxInputArtifact("sha256:" + digest, digest, wireBytes, count);
    }

    private List<PreparedEntry> prepare(List<Entry> entries) throws IOException {
        if (entries == null || entries.isEmpty() || entries.size() > maximumFiles)
            throw new IllegalArgumentException("sandbox bundle file count is invalid");
        List<PreparedEntry> prepared = new ArrayList<>(entries.size());
        long wireBytes = MAGIC.length + Integer.BYTES;
        for (Entry entry : entries) {
            if (entry == null) throw new IllegalArgumentException("sandbox bundle cannot contain a null entry");
            validatePath(entry.relativePath());
            byte[] path = encodePath(entry.relativePath());
            wireBytes += Integer.BYTES + (long) path.length + Long.BYTES + SHA256_BYTES + entry.content.length;
            if (wireBytes > maximumBundleBytes) throw new IOException("sandbox bundle exceeds its byte limit");
            prepared.add(new PreparedEntry(entry.relativePath(), path, entry.content, sha256().digest(entry.content)));
        }
        prepared.sort((left, right) -> compareUnsigned(left.pathBytes(), right.pathBytes()));
        PathIndex paths = new PathIndex();
        for (PreparedEntry entry : prepared) {
            paths.register(entry.path());
        }
        return List.copyOf(prepared);
    }

    private long wireSize(List<PreparedEntry> entries) throws IOException {
        long total = MAGIC.length + Integer.BYTES;
        try {
            for (PreparedEntry entry : entries) {
                total = Math.addExact(total, Integer.BYTES + (long) entry.pathBytes().length + Long.BYTES
                        + SHA256_BYTES + entry.content().length);
            }
        } catch (ArithmeticException overflow) { throw new IOException("sandbox bundle byte count overflow", overflow); }
        return total;
    }

    private void writePrepared(List<PreparedEntry> entries, OutputStream target) throws IOException {
        DataOutputStream output = new DataOutputStream(target);
        output.write(MAGIC);
        output.writeInt(entries.size());
        for (PreparedEntry entry : entries) {
            output.writeInt(entry.pathBytes().length);
            output.write(entry.pathBytes());
            output.writeLong(entry.content().length);
            output.write(entry.contentDigest());
            output.write(entry.content());
        }
        output.flush();
    }

    private static String decodePath(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException malformed) { throw new IOException("sandbox bundle path is not valid UTF-8", malformed); }
    }

    private static byte[] encodePath(String value) throws IOException {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value));
            byte[] result = new byte[encoded.remaining()];
            encoded.get(result);
            return result;
        } catch (CharacterCodingException malformed) { throw new IOException("sandbox bundle path is not valid Unicode", malformed); }
    }

    private static void validatePath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") || !Normalizer.isNormalized(path, Normalizer.Form.NFC))
            throw new IllegalArgumentException("bundle path must be a non-empty normalized relative POSIX path");
        byte[] encoded;
        try { encoded = encodePath(path); }
        catch (IOException malformed) { throw new IllegalArgumentException("bundle path is not valid Unicode", malformed); }
        if (encoded.length > MAX_PATH_BYTES) throw new IllegalArgumentException("bundle path is too long");
        String[] parts = path.split("/", -1);
        if (parts.length > MAX_PATH_DEPTH) throw new IllegalArgumentException("bundle path is too deep");
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.getBytes(StandardCharsets.UTF_8).length > 255
                    || part.endsWith(".") || part.endsWith(" "))
                throw new IllegalArgumentException("bundle path contains an invalid component");
            String lower = part.toLowerCase(Locale.ROOT);
            int extension = lower.indexOf('.');
            String deviceBase = (extension < 0 ? lower : lower.substring(0, extension)).stripTrailing();
            if (WINDOWS_DEVICES.contains(deviceBase)) throw new IllegalArgumentException("bundle path uses a reserved device name");
            for (int offset = 0; offset < part.length();) {
                int codePoint = part.codePointAt(offset);
                if (codePoint == '\\' || codePoint == ':' || codePoint == 0 || Character.isISOControl(codePoint)
                        || codePoint == '<' || codePoint == '>' || codePoint == '"' || codePoint == '|'
                        || codePoint == '?' || codePoint == '*')
                    throw new IllegalArgumentException("bundle path contains a non-portable character");
                offset += Character.charCount(codePoint);
            }
        }
    }

    private static String caseFold(String path) {
        // Over-conservative folding also rejects Unicode expansions such as ß/SS.
        return Normalizer.normalize(path.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT), Normalizer.Form.NFC);
    }

    private static int compareUnsigned(byte[] left, byte[] right) {
        int common = Math.min(left.length, right.length);
        for (int index = 0; index < common; index++) {
            int comparison = Integer.compare(left[index] & 0xff, right[index] & 0xff);
            if (comparison != 0) return comparison;
        }
        return Integer.compare(left.length, right.length);
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is unavailable", impossible); }
    }

    private record PreparedEntry(String path, byte[] pathBytes, byte[] content, byte[] contentDigest) { }

    private static final class PathIndex {
        private final Set<String> files = new HashSet<>();
        private final Set<String> directories = new HashSet<>();
        private final Map<String, String> exactByFoldedPath = new HashMap<>();

        void register(String path) {
            String folded = caseFold(path);
            if (files.contains(folded) || directories.contains(folded))
                throw new IllegalArgumentException("sandbox bundle file paths collide");
            registerNode(path);
            int separator = path.indexOf('/');
            while (separator >= 0) {
                String parent = path.substring(0, separator);
                registerNode(parent);
                String foldedParent = caseFold(parent);
                if (files.contains(foldedParent)) throw new IllegalArgumentException("sandbox bundle file conflicts with a parent directory");
                directories.add(foldedParent);
                separator = path.indexOf('/', separator + 1);
            }
            files.add(folded);
        }

        private void registerNode(String path) {
            String previous = exactByFoldedPath.putIfAbsent(caseFold(path), path);
            if (previous != null && !previous.equals(path))
                throw new IllegalArgumentException("sandbox bundle paths collide after case folding");
        }
    }

    private static final class LimitedDigestInputStream extends FilterInputStream {
        private final MessageDigest digest;
        private final long maximum;
        private long count;

        private LimitedDigestInputStream(InputStream input, MessageDigest digest, long maximum) {
            super(input);
            this.digest = digest;
            this.maximum = maximum;
        }

        @Override public int read() throws IOException {
            int value = in.read();
            if (value < 0) return -1;
            accept(new byte[]{(byte) value}, 0, 1);
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            long remainingPlusProbe = maximum - count + 1;
            int allowed = (int) Math.min(length, Math.max(1, remainingPlusProbe));
            int read = in.read(bytes, offset, allowed);
            if (read < 0) return -1;
            if (read == 0) {
                int one = in.read();
                if (one < 0) return -1;
                bytes[offset] = (byte) one;
                accept(bytes, offset, 1);
                return 1;
            }
            accept(bytes, offset, read);
            return read;
        }

        private void accept(byte[] bytes, int offset, int length) throws IOException {
            count += length;
            if (count > maximum) throw new IOException("sandbox bundle exceeds its byte limit");
            digest.update(bytes, offset, length);
        }

        long count() { return count; }
    }
}
