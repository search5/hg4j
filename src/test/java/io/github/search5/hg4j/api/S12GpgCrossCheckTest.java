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

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SignResult;
import io.github.search5.hg4j.model.SignatureEntry;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * 실제 gpg 와 실제 hg 와의 교차 확인(블랙박스, 임시 GNUPGHOME): (1) gpg 가 만든 서명을 서명 수단으로 받아 서명 커밋을 만들면 실제 hg 의
 * {@code sigcheck} 와 {@code sigs} 가 읽는다. (2) 같은 서명을 우리 판정기가 {@code gpg --export} 한 공개키로 검증한다.
 */
// 직렬 전용: gpg-agent 데몬을 띄우고 gpgconf 로 끄는 시험(docs BUILD.md)
@Tag("serial")
class S12GpgCrossCheckTest {
    private static String run(Path cwd, Map<String, String> env, long timeoutSec, byte[] stdin, String... cmd) throws Exception {
        return new String(runBytes(cwd, env, timeoutSec, stdin, cmd), StandardCharsets.ISO_8859_1);
    }

    private static byte[] runBytes(Path cwd, Map<String, String> env, long timeoutSec, byte[] stdin, String... cmd) throws Exception {
        List<String> full = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\""));
        full.addAll(List.of(cmd));
        ProcessBuilder pb = new ProcessBuilder(full).directory(cwd.toFile()).redirectErrorStream(false);
        pb.environment().putAll(env);
        Process p = pb.start();
        Thread err = new Thread(() -> {
            try {
                p.getErrorStream().readAllBytes();
            } catch (IOException e) {
                // 오류 출력은 버린다
            }
        });
        err.start();
        if (stdin != null) {
            p.getOutputStream().write(stdin);
        }
        p.getOutputStream().close();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(p.getInputStream().readAllBytes());
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        err.join();
        return out.toByteArray();
    }

    @Test
    void gpgSignatureBecomesASignCommitThatRealHgReadsAndOurVerifierAccepts() throws Exception {
        assumeThat(TestHg.available() && Files.isExecutable(Path.of("/usr/bin/gpg"))).isTrue();
        Path root = SafeFiles.newTempDir("gpgx");
        Path gnupg = root.resolve("g");
        Files.createDirectories(gnupg);
        Files.setPosixFilePermissions(gnupg, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        Map<String, String> env = Map.of("GNUPGHOME", gnupg.toString(), "LC_ALL", "C", "HGRCPATH", "/dev/null");
        try {
            run(root, env, 120, null, "gpg", "--batch", "--pinentry-mode", "loopback", "--passphrase", "", "--quick-generate-key",
                    "cross <cross@example.test>", "ed25519", "sign", "never");
            String fpr = run(root, env, 60, null, "gpg", "--batch", "--with-colons", "--list-keys").lines()
                    .filter(l -> l.startsWith("fpr:")).findFirst().orElseThrow().split(":")[9];
            byte[] pub = runBytes(root, env, 60, null, "gpg", "--batch", "--export", fpr);
            assertThat(pub).isNotEmpty();
            // 서명 대상이 있는 저장소: 벡터 저장소 하나를 복사한다
            Path repos = Vectors.bundle("S12", "repos.tar.xz").freshCopy("sign-first");
            Path repo = repos.resolve("sign-first");
            try (Hg hg = Hg.open(repo)) {
                String target = "ff96a10a0e79c4cd30e34b081d023e90758c3511";
                SignResult r = hg.sign().setParent(new ParentSpec.Node(NodeId.fromHex("7dff41e292acfb2f75a060d8fdb6c61ca9d9897b")))
                        .setTargets(List.of(NodeId.fromHex(target))).setUser(new HgUser("s <s@example.test>"))
                        .setDate(OffsetDateTime.ofInstant(Instant.ofEpochSecond(1700000000), ZoneOffset.UTC))
                        .setSigner(text -> runBytes(root, env, 60, text, "gpg", "--batch", "--detach-sign", "--local-user", fpr, "-o", "-"))
                        .call();
                assertThat(r.node()).isNotNull();
                // 실제 hg 가 읽는다
                String check = run(repo, env, 60, null, "/usr/bin/hg", "--config", "extensions.gpg=", "sigcheck", target.substring(0, 12));
                assertThat(check).contains("is signed by").contains("cross <cross@example.test>");
                String sigs = run(repo, env, 60, null, "/usr/bin/hg", "--config", "extensions.gpg=", "sigs");
                assertThat(sigs).contains("cross <cross@example.test>").contains(target);
                // 우리 판정기가 gpg 의 공개키로 검증한다(head 읽기)
                try (var c = hg.signatures().setKeys(List.of(pub)).setNow(Instant.now()).setTarget(NodeId.fromHex(target)).call()) {
                    List<SignatureEntry> got = new ArrayList<>();
                    c.forEach(got::add);
                    assertThat(got).extracting(e -> e.userId()).contains("cross <cross@example.test>");
                    assertThat(got).extracting(SignatureEntry::fingerprint).contains(fpr.toUpperCase());
                }
            } finally {
                SafeFiles.deleteTree(repos);
            }
        } finally {
            run(root, env, 30, null, "gpgconf", "--kill", "all");
            SafeFiles.deleteTree(root);
        }
    }
}
