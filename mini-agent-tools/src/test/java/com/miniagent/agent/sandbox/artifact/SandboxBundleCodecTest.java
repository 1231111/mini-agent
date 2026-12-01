package com.miniagent.agent.sandbox.artifact;

import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SandboxBundleCodecTest {
    private final SandboxBundleCodec codec = new SandboxBundleCodec();

    @Test void encodingIsDeterministicAndEntriesAreDefensivelyCopied() throws Exception {
        byte[] mutable = "print('owned')".getBytes(StandardCharsets.UTF_8);
        SandboxBundleCodec.Entry script = new SandboxBundleCodec.Entry("workspace/main.py", mutable);
        mutable[0] = 'X';
        script.content()[0] = 'Y';
        SandboxBundleCodec.Entry empty = entry("workspace/__init__.py", "");
        byte[] first = codec.encode(List.of(script, empty));
        byte[] second = codec.encode(List.of(empty, script));
        assertThat(first).isEqualTo(second);
        assertThat(script.content()).isEqualTo("print('owned')".getBytes(StandardCharsets.UTF_8));
        SandboxInputArtifact artifact = codec.validate(new ByteArrayInputStream(first));
        String digest = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(first));
        assertThat(artifact).isEqualTo(new SandboxInputArtifact("sha256:" + digest, digest, first.length, 2));
        assertThat(new String(first, StandardCharsets.ISO_8859_1)).contains("workspace/main.py");
    }

    @Test void traversalAbsoluteDeviceAndNonPortablePathsAreRejectedBeforeEncoding() {
        for (String path : List.of("", "/etc/passwd", "C:/secret", "a\\b", "a\0b", "../secret", "a/../b",
                ".", "a/./b", "a//b", "a/", "CON", "CON .txt", "dir/nul.txt", "LPT9.log", "COM¹.txt", "aux",
                "conout$", "a.", "a ", "a/stream:secret", "a?b", "a\nb", "e\u0301.txt")) {
            assertThatThrownBy(() -> codec.encode(List.of(entry(path, "x"))))
                    .as(path).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> codec.encode(List.of(entry("a/".repeat(64) + "x", "x"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.encode(List.of(entry("x".repeat(256), "x"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.encode(List.of(entry("bad\uD800", "x"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void duplicateCaseFoldDirectoryAndFileParentCollisionsAreRejected() {
        for (List<SandboxBundleCodec.Entry> entries : List.of(
                List.of(entry("a", "1"), entry("a", "2")),
                List.of(entry("A.py", "1"), entry("a.py", "2")),
                List.of(entry("Straße.py", "1"), entry("STRASSE.py", "2")),
                List.of(entry("Dir/a", "1"), entry("dir/b", "2")),
                List.of(entry("a", "1"), entry("a/b", "2")),
                List.of(entry("A/b", "1"), entry("a", "2")))) {
            assertThatThrownBy(() -> codec.encode(entries)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void configuredBudgetsApplyToWireBytesAndCountBeforeContentHashing() throws Exception {
        SandboxBundleCodec small = new SandboxBundleCodec(80, 1);
        assertThatThrownBy(() -> small.encode(List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> small.encode(List.of(entry("a", "1"), entry("b", "2"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> small.encode(List.of(entry("a", "x".repeat(40)))))
                .isInstanceOf(IOException.class).hasMessageContaining("byte limit");
        assertThatThrownBy(() -> new SandboxBundleCodec(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SandboxBundleCodec(SandboxBundleCodec.DEFAULT_MAX_BUNDLE_BYTES + 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void streamValidationRejectsTruncationTamperingTrailingDataAndNonCanonicalEntries() throws Exception {
        byte[] encoded = codec.encode(List.of(entry("a", "hello")));
        byte[] changed = encoded.clone();
        changed[changed.length - 1] ^= 1;
        assertThatThrownBy(() -> codec.validate(new ByteArrayInputStream(changed)))
                .isInstanceOf(IOException.class).hasMessageContaining("digest");
        assertThatThrownBy(() -> codec.validate(new ByteArrayInputStream(Arrays.copyOf(encoded, encoded.length - 1))))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> codec.validate(new ByteArrayInputStream(Arrays.copyOf(encoded, encoded.length + 1))))
                .isInstanceOf(IOException.class).hasMessageContaining("trailing");
        for (byte[] invalid : List.of(raw(List.of(entry("b", "1"), entry("a", "2"))),
                raw(List.of(entry("a", "1"), entry("a", "2"))),
                raw(List.of(entry("A/x", "1"), entry("a/y", "2"))),
                raw(List.of(entry("../x", "1"))), raw(List.of()))) {
            assertThatThrownBy(() -> codec.validate(new ByteArrayInputStream(invalid))).isInstanceOf(IOException.class);
        }
    }

    @Test void validatorBoundsAStreamThatGrowsPastTheWireCeilingWithoutExtracting() throws Exception {
        byte[] encoded = raw(List.of(entry("a", "x".repeat(64))));
        AtomicInteger consumed = new AtomicInteger();
        InputStream measured = new FilterInputStream(new ByteArrayInputStream(encoded)) {
            @Override public int read() throws IOException {
                int value = in.read();
                if (value >= 0) consumed.incrementAndGet();
                return value;
            }
            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                int read = in.read(bytes, offset, length);
                if (read > 0) consumed.addAndGet(read);
                return read;
            }
        };
        assertThatThrownBy(() -> new SandboxBundleCodec(96, 1).validate(measured)).isInstanceOf(IOException.class);
        assertThat(consumed.get()).isEqualTo(97);
    }

    @Test void malformedLengthsAndUtf8CannotAllocateUnboundedBuffers() throws Exception {
        byte[] valid = raw(List.of(entry("a", "x")));
        byte[] hugePath = valid.clone();
        Arrays.fill(hugePath, 12, 16, (byte) 0x7f);
        assertThatThrownBy(() -> codec.validate(new ByteArrayInputStream(hugePath))).isInstanceOf(IOException.class);
        byte[] malformedUtf8 = valid.clone();
        malformedUtf8[16] = (byte) 0xff;
        assertThatThrownBy(() -> codec.validate(new ByteArrayInputStream(malformedUtf8)))
                .isInstanceOf(IOException.class).hasMessageContaining("UTF-8");
        byte[] negativeLength = valid.clone();
        Arrays.fill(negativeLength, 17, 25, (byte) 0xff);
        assertThatThrownBy(() -> codec.validate(new ByteArrayInputStream(negativeLength)))
                .isInstanceOf(IOException.class).hasMessageContaining("entry length");
    }

    private static SandboxBundleCodec.Entry entry(String path, String text) {
        return new SandboxBundleCodec.Entry(path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] raw(List<SandboxBundleCodec.Entry> entries) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        output.write("MABNDL01".getBytes(StandardCharsets.US_ASCII));
        output.writeInt(entries.size());
        for (SandboxBundleCodec.Entry entry : entries) {
            byte[] path = entry.relativePath().getBytes(StandardCharsets.UTF_8);
            output.writeInt(path.length);
            output.write(path);
            output.writeLong(entry.content().length);
            output.write(MessageDigest.getInstance("SHA-256").digest(entry.content()));
            output.write(entry.content());
        }
        return bytes.toByteArray();
    }
}
