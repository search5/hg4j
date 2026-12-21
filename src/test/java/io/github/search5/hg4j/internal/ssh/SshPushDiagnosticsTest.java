/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.http.ServerFixture;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Error-channel text of an SSH push (S06 T-59, T-64, T-65; V09). The expected values were observed by running {@code
 * serve --stdio} of real hg 7.2 and Rust 7.2.4 with the same input: hook output of a successful push has no {@code
 * abort:} prefix, and the text for a body that is not a bundle differs by the shape of the body.
 */
class SshPushDiagnosticsTest {
    private static final String HEADS = "82\nbad81ee0f28c44af83e0a2de782d0e667afbcfd7 b6ff8ee0391d469b7f2d52e5314f6f413b0c6ab8\n";

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String chunked(byte[] body) {
        String s = new String(body, StandardCharsets.ISO_8859_1);
        return (body.length == 0 ? "" : body.length + "\n" + s) + "0\n";
    }

    private record Result(String out, String err) {}

    private static Result push(ServerFixture fx, String body, boolean channel) throws IOException {
        HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        s.handle(new ByteArrayInputStream(b("unbundle\nheads 10\n666f726365" + body + "heads\n")), out, channel ? err : null, false);
        return new Result(out.toString(StandardCharsets.ISO_8859_1), err.toString(StandardCharsets.UTF_8));
    }

    /** A version 01 bundle made by real hg (one root revision). */
    private static byte[] bundle1() throws Exception {
        Path dir = SafeFiles.newTempDir("v09b");
        try {
            TestHg.run(dir, "init", "src");
            Files.writeString(dir.resolve("src/b"), "b\n");
            TestHg.run(dir.resolve("src"), "add", "b");
            TestHg.run(dir.resolve("src"), "commit", "-m", "two", "-d", "1 0");
            TestHg.run(dir.resolve("src"), "bundle", "-q", "-t", "none-v1", "--base", "null", "../t.hg");
            return Files.readAllBytes(dir.resolve("t.hg"));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void aSuccessfulBundle1PushWithHookOutputHasNoAbortPrefix() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\npretxnchangegroup.x = echo HOOKOUT\n")) {
            Result r = push(fx, chunked(bundle), true);
            assertThat(r.out()).startsWith("0\n0\n1\n2"); // a new root adds a head, so the result is 2
            assertThat(r.err()).contains("HOOKOUT\n").doesNotContain("abort");
        }
    }

    @Test
    void aRejectedBundle1PushEndsTheChannelWithOneAbortLine() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\npretxnchangegroup.x = echo HOOKOUT; exit 1\n")) {
            Result r = push(fx, chunked(bundle), true);
            assertThat(r.out()).startsWith("0\n0\n1\n0");
            assertThat(r.err()).contains("HOOKOUT\n").endsWith("abort: pretxnchangegroup.x hook exited with status 1\n");
            assertThat(r.err().split("abort:", -1)).hasSize(2);
        }
    }

    /**
     * S06 T-70 (1): even if a hook has already printed the same text as the server's rejection line, the rejection line
     * is not omitted (real hg 7.2 shows the same line twice).
     */
    @Test
    void aHookLineEqualToTheRejectionLineIsNotDeduplicated() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        String line = "abort: pretxnchangegroup.x hook exited with status 1\n";
        try (ServerFixture fx = ServerFixture.of("W1-linear",
                ServerFixture.BASE_RC + "[hooks]\npretxnchangegroup.x = echo 'abort: pretxnchangegroup.x hook exited with status 1'; exit 1\n")) {
            Result r = push(fx, chunked(bundle), true);
            assertThat(r.err().split(java.util.regex.Pattern.quote(line), -1)).hasSize(3); // once from the hook and once appended by the server: twice
        }
    }

    /**
     * S06 T-70 (2): when a successful push has a hook that prints a line starting with abort, the server does not
     * append another abort line.
     */
    @Test
    void aSuccessfulPushWhoseHookPrintsAnAbortLineShowsItOnce() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\npretxnchangegroup.x = echo 'abort: boom2'\n")) {
            Result r = push(fx, chunked(bundle), true);
            assertThat(r.out()).startsWith("0\n0\n1\n2");
            assertThat(r.err().split("abort: boom2\n", -1)).hasSize(2); // only once
        }
    }

    @Test
    void bodiesThatAreNotBundlesAnswerZeroWithTheTextOfTheirShape() throws Exception {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("", "stream ended unexpectedly (got 0 bytes, expected 4)");
        cases.put("H", "stream ended unexpectedly (got 1 bytes, expected 4)");
        cases.put("HG1", "stream ended unexpectedly (got 3 bytes, expected 4)");
        cases.put("garbage", "stream: not a Mercurial bundle");
        cases.put("hg10un", "stream: not a Mercurial bundle");
        cases.put("HG11UN", "stream: unknown bundle version 11");
        cases.put("HGXXUN", "stream: unknown bundle version XX");
        cases.put("HG10", "stream ended unexpectedly (got 0 bytes, expected 2)");
        cases.put("HG10U", "stream ended unexpectedly (got 1 bytes, expected 2)");
        cases.put("HG10XX", "unknown stream compression type: XX");
        try (ServerFixture fx = ServerFixture.linear()) {
            for (Map.Entry<String, String> c : cases.entrySet()) {
                Result r = push(fx, chunked(b(c.getKey())), true);
                assertThat(r.out()).as(c.getKey()).startsWith("0\n0\n1\n0").endsWith(HEADS);
                assertThat(r.err()).as(c.getKey()).isEqualTo("abort: " + c.getValue() + "\n");
                Result n = push(fx, chunked(b(c.getKey())), false);
                assertThat(n.out()).as("오류 채널이 없어도 표준 출력은 같다: " + c.getKey()).isEqualTo(r.out());
            }
        }
    }

    private static final String CLOG = "adding changesets\n";
    private static final String MANI = CLOG + "adding manifests\n";
    private static final String FILES = MANI + "adding file changes\n";

    private static String failed(String progress, String abort) {
        return progress + "transaction abort!\nrollback completed\nabort: " + abort + "\n";
    }

    private static String truncated(int got, int expected) {
        return "stream ended unexpectedly (got " + got + " bytes, expected " + expected + ")";
    }

    private static String un(byte[] cg, int length) {
        return "HG10UN" + new String(cg, 0, length, StandardCharsets.ISO_8859_1);
    }

    private static int u32(byte[] b, int at) {
        return java.nio.ByteBuffer.wrap(b, at, 4).getInt();
    }

    /**
     * The whole error channel for a version 01 body that fails after its header (observed on real hg 7.2 and Rust 7.2.4
     * {@code serve --stdio}).
     */
    @Test
    void aBundle1BodyThatFailsAfterItsHeaderSaysWhatTheRealServerSays() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        byte[] cg = java.util.Arrays.copyOfRange(bundle, 6, bundle.length);
        int clog = u32(cg, 0); // one changelog piece, an end piece, one manifest piece, an end piece, a file name, a file piece, and two ends
        int manifestAt = clog + 4;
        int afterManifest = manifestAt + u32(cg, manifestAt) + 4;
        int fileDeltaAt = afterManifest + u32(cg, afterManifest);
        int fileData = u32(cg, fileDeltaAt) - 84;
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("HG10UN", failed(CLOG, truncated(0, 4)));
        cases.put("HG10UN\0\0", failed(CLOG, truncated(2, 4)));
        cases.put("HG10UNÿÿÿÿ", failed(CLOG, "invalid chunk length -1"));
        cases.put("HG10UN\0\0\0\u0004", failed(CLOG, "invalid chunk length 4"));
        cases.put("HG10UN\0\0\0\u0010abc", failed(CLOG, truncated(3, 80)));
        cases.put("HG10GZ", failed(CLOG, truncated(0, 4)));
        cases.put("HG10BZ", failed(CLOG, truncated(0, 4)));
        cases.put(un(cg, 4), failed(CLOG, truncated(0, 80)));
        cases.put(un(cg, 54), failed(CLOG, truncated(50, 80)));
        cases.put(un(cg, 89), failed(CLOG, truncated(5, clog - 84)));
        cases.put(un(cg, clog), failed(CLOG, truncated(0, 4)));
        cases.put(un(cg, manifestAt), failed(MANI, truncated(0, 4)));
        cases.put(un(cg, afterManifest), failed(FILES, truncated(0, 4)));
        cases.put(un(cg, afterManifest + 4), failed(FILES, truncated(0, 1)));
        cases.put(un(cg, fileDeltaAt + 87), failed(FILES, truncated(3, fileData)));
        cases.put(un(cg, cg.length - 2), failed(FILES, truncated(2, 4)));
        // A changegroup without a header (first byte 0): fewer than 4 bytes is not treated as a bundle.
        cases.put("\0", "abort: " + truncated(1, 4) + "\n");
        cases.put("\0\0\0", "abort: " + truncated(3, 4) + "\n");
        cases.put("\0\0\0\0", failed(MANI, truncated(0, 4)));
        try (ServerFixture fx = ServerFixture.linear()) {
            for (Map.Entry<String, String> c : cases.entrySet()) {
                Result r = push(fx, chunked(b(c.getKey())), true);
                assertThat(r.out()).as(c.getKey()).startsWith("0\n0\n1\n0").endsWith(HEADS);
                assertThat(r.err()).as(c.getKey()).isEqualTo(c.getValue());
            }
        }
    }

    /**
     * Even when a compressed body ends midway, the message gives the number of bytes received and the number needed
     * (the shape of real hg's {@code got 21 bytes, expected 80}).
     */
    @Test
    void aTruncatedCompressedBundle1BodyCountsTheInflatedBytes() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        java.util.zip.Deflater d = new java.util.zip.Deflater();
        d.setInput(bundle, 6, bundle.length - 6);
        d.finish();
        byte[] z = new byte[bundle.length + 64];
        d.deflate(z);
        d.end();
        try (ServerFixture fx = ServerFixture.linear()) {
            Result r = push(fx, chunked(b("HG10GZ" + new String(z, 0, 30, StandardCharsets.ISO_8859_1))), true);
            assertThat(r.err()).matches("adding changesets\ntransaction abort!\nrollback completed\n"
                    + "abort: stream ended unexpectedly \\(got \\d+ bytes, expected 80\\)\n");
        }
    }

    @Test
    void aTruncatedBundle2BodyAnswersAnErrorAbortBundle2AndNothingOnTheChannel() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            Result r = push(fx, chunked(b("HG20")), true);
            assertThat(r.out()).startsWith("0\nHG20").contains("ERROR:ABORT").contains("stream ended unexpectedly (got 0 bytes, expected 4)");
            assertThat(r.err()).isEmpty();
            assertThat(push(fx, chunked(b("HG20")), false).out()).isEqualTo(r.out());
        }
    }
}
