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
 * SSH push 의 오류 채널 글(S06 T-59, T-64, T-65; V09). 기대값은 실제 hg 7.2 와 Rust 7.2.4 의 {@code serve --stdio} 를 같은 입력으로
 * 실행해 관찰한 것이다(2026-12-04): 성공한 push 의 훅 출력에는 {@code abort:} 접두가 없고, 몸통이 bundle 이 아닐 때의 글은 몸통 모양마다 다르다.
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

    /** 실제 hg 로 만든 판 01 bundle(루트 개정 하나). */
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
            assertThat(r.out()).startsWith("0\n0\n1\n2"); // 새 루트라 head 가 늘어 결과 2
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

    /** S06 T-70(1): 훅이 서버의 거절 줄과 같은 글을 이미 출력했어도 거절 줄을 생략하지 않는다(실제 hg 7.2 관찰: 같은 줄이 두 번). */
    @Test
    void aHookLineEqualToTheRejectionLineIsNotDeduplicated() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        String line = "abort: pretxnchangegroup.x hook exited with status 1\n";
        try (ServerFixture fx = ServerFixture.of("W1-linear",
                ServerFixture.BASE_RC + "[hooks]\npretxnchangegroup.x = echo 'abort: pretxnchangegroup.x hook exited with status 1'; exit 1\n")) {
            Result r = push(fx, chunked(bundle), true);
            assertThat(r.err().split(java.util.regex.Pattern.quote(line), -1)).hasSize(3); // 훅이 낸 줄과 서버가 붙인 줄, 두 번
        }
    }

    /** S06 T-70(2): 성공한 push 의 훅 출력이 abort 로 시작해도 서버는 abort 줄을 더 붙이지 않는다. */
    @Test
    void aSuccessfulPushWhoseHookPrintsAnAbortLineShowsItOnce() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\npretxnchangegroup.x = echo 'abort: boom2'\n")) {
            Result r = push(fx, chunked(bundle), true);
            assertThat(r.out()).startsWith("0\n0\n1\n2");
            assertThat(r.err().split("abort: boom2\n", -1)).hasSize(2); // 한 번만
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

    /** 머리 뒤에서 실패하는 판 01 몸통의 오류 채널 전체(hg 7.2 와 Rust 7.2.4 {@code serve --stdio} 관찰, 2026-12-07). */
    @Test
    void aBundle1BodyThatFailsAfterItsHeaderSaysWhatTheRealServerSays() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        byte[] cg = java.util.Arrays.copyOfRange(bundle, 6, bundle.length);
        int clog = u32(cg, 0); // changelog 조각 하나, 끝 조각, manifest 조각 하나, 끝 조각, 파일 이름, 파일 조각, 끝 둘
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
        // 머리 없는 changegroup(첫 바이트 0): 4바이트가 안 되면 bundle 로 보지 않는다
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

    /** 압축된 몸통이 중간에서 끝나도 받은 바이트 수와 필요한 수를 말한다(실제 hg 의 {@code got 21 bytes, expected 80} 꼴). */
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
