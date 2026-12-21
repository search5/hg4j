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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * S01 F-37b: 바탕이 커서 흘려 적용하는 길로 가는 검열 개정도 판 01, 02 에서 {@code 0x8000} 표시를 되살려 받는다(실제 hg 의
 * {@code unbundle} 은 받는다). 바탕은 흘림 길의 문턱(8 MiB)보다 크다.
 */
class LargeBaseCensoredReceiveHgTest {
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = SafeFiles.newTempDir("largecensor-");
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(tmp);
    }

    private static void hg(Path cwd, String... args) throws Exception {
        var out = TestHg.run(cwd, args);
        assertThat(out.rc()).as(out.out()).isZero();
    }

    /** 같은 모양을 HTTP push 로 받는다(wire 수신 길). */
    @org.junit.jupiter.api.Test
    void aCensoredRevisionOnALargeBaseIsReceivedByPush() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path src = tmp.resolve("src");
        hg(tmp, "init", src.toString());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 9000; i++) {
            sb.append(String.format("%08d ", i)).append("x".repeat(1000)).append('\n');
        }
        Files.writeString(src.resolve("f"), sb);
        hg(src, "commit", "-q", "-A", "-m", "0", "-u", "t", "-d", "0 0");
        for (int i = 1; i <= 2; i++) {
            Files.writeString(src.resolve("f"), sb.append("more ").append(i).append('\n'));
            hg(src, "commit", "-q", "-m", "" + i, "-u", "t", "-d", "0 0");
        }
        hg(src, "--config", "extensions.censor=", "censor", "-q", "-r", "1", "-t", "why", "f");
        Path dst = tmp.resolve("dst");
        Hg.init().setDirectory(dst).call().close();
        try (Hg h = Hg.open(dst)) {
            var server = io.github.search5.hg4j.server.HgHttpServer.builder(h, io.github.search5.hg4j.server.HgServerPolicy.defaults())
                    .enforceWebPermissions(false).allowAnonymousPush(true).allowBatchedWrites(true).build();
            try (var c = new io.github.search5.hg4j.internal.http.MiniContainer(server::service)) {
                hg(src, "push", "-q", "-r", "1", "http://127.0.0.1:" + c.port() + "/");
            }
        }
        var verify = TestHg.run(dst, "verify");
        assertThat(verify.out()).contains("f@1: censored file data").doesNotContain("integrity check failed");
        assertThat(TestHg.run(dst, "--config", "censor.policy=ignore", "cat", "-r", "1", "f").out()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"none-v1", "none-v2"})
    void aCensoredRevisionOnALargeBaseIsReceivedWithTheMark(String type) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path src = tmp.resolve("src");
        hg(tmp, "init", src.toString());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 9000; i++) {
            sb.append(String.format("%08d ", i)).append("x".repeat(1000)).append('\n');
        }
        Files.writeString(src.resolve("f"), sb);
        hg(src, "commit", "-q", "-A", "-m", "0", "-u", "t", "-d", "0 0");
        for (int i = 1; i <= 2; i++) {
            Files.writeString(src.resolve("f"), sb.append("more ").append(i).append('\n'));
            hg(src, "commit", "-q", "-m", "" + i, "-u", "t", "-d", "0 0");
        }
        hg(src, "--config", "extensions.censor=", "censor", "-q", "-r", "1", "-t", "why", "f");
        Path bundle = tmp.resolve("b.hg");
        hg(src, "bundle", "-q", "-r", "1", "--base", "null", "-t", type, bundle.toString());
        Path dst = tmp.resolve("dst");
        Hg.init().setDirectory(dst).call().close();
        try (Hg h = Hg.open(dst)) {
            h.unbundle().setSource(bundle).call();
        }
        var verify = TestHg.run(dst, "verify");
        assertThat(verify.out()).contains("f@1: censored file data").doesNotContain("integrity check failed");
        assertThat(TestHg.run(dst, "--config", "censor.policy=ignore", "cat", "-r", "1", "f").out()).isEmpty();
    }
}
