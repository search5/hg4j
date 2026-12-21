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
 * SSH 훅의 {@code HG_URL} 에 들어가는 주소의 모양(읽기 규칙 빈틈 R3b1-01; V09, S03 H-10, S06 T-66). 기대값은 실제 hg 7.2 와 Rust 7.2.4 의
 * {@code serve --stdio} 에 {@code SSH_CLIENT} 환경 변수를 바꿔 주고 {@code pretxnchangegroup} 훅이 {@code $HG_URL} 을 찍게 해 관찰한 것이다
 * (2026-12-04): 첫 공백 앞 낱말을 그대로(줄바꿈, 탭, 비 ASCII, 퍼센트, 5000자도 인코딩 없이), 앞 공백이면 빈 값, 없으면 빈 값. 값에 NUL 이 있으면
 * 환경 변수에 담을 수 없어(D-24, H-6a) 거절 종류의 훅이라 push 가 깨끗이 거절된다.
 */
class SshHookUrlShapesTest {
    private static byte[] bundle1() throws Exception {
        Path dir = SafeFiles.newTempDir("v09h");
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

    private record Result(String out, String err) {}

    private static Result push(ServerFixture fx, byte[] bundle, String remoteAddress) throws IOException {
        HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).remoteAddress(remoteAddress).build();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String head = "unbundle\nheads 10\n666f726365" + bundle.length + "\n";
        ByteArrayOutputStream in = new ByteArrayOutputStream();
        in.writeBytes(head.getBytes(StandardCharsets.ISO_8859_1));
        in.writeBytes(bundle);
        in.writeBytes("0\n".getBytes(StandardCharsets.ISO_8859_1));
        s.handle(new ByteArrayInputStream(in.toByteArray()), out, err, false);
        return new Result(out.toString(StandardCharsets.ISO_8859_1), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theRemoteAddressWordGoesIntoHgUrlWithoutEncoding() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("1.2.3.4 5 6", "1.2.3.4");
        expected.put("a\nb 1 2", "a\nb");
        expected.put("", "");
        expected.put("  1.2.3.4 5", "");
        expected.put("x".repeat(5000) + " 1 2", "x".repeat(5000));
        expected.put("::1 5 6", "::1");
        expected.put("é 1 2", "é");
        expected.put("a b c d", "a");
        expected.put("1.2.3.4\t5 6", "1.2.3.4\t5");
        expected.put("%41 5 6", "%41");
        expected.put("1.2.3.4", "1.2.3.4");
        for (Map.Entry<String, String> c : expected.entrySet()) {
            try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\npretxnchangegroup = echo \"URL=[$HG_URL]\"\n")) {
                Result r = push(fx, bundle, c.getKey());
                assertThat(r.err()).as("SSH_CLIENT=" + c.getKey().replace("\n", "\\n")).contains("URL=[remote:ssh:" + c.getValue() + "]\n");
                assertThat(r.out()).startsWith("0\n0\n1\n2");
            }
        }
    }

    @Test
    void anAddressThatCannotBeAnEnvironmentValueRejectsThePushCleanly() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] bundle = bundle1();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\npretxnchangegroup = echo \"URL=[$HG_URL]\"\n")) {
            Result r = push(fx, bundle, "a\u0000b 1 2");
            assertThat(r.out()).as("거절 종류의 훅을 시작할 수 없으면 push 는 거절").startsWith("0\n0\n1\n0");
            assertThat(r.err()).doesNotContain(fx.work.toString()).doesNotContain("Exception").doesNotContain("\tat ");
            assertThat(r.err().stripTrailing()).as("마지막 줄은 abort 줄").contains("abort: ");
        }
    }
}
