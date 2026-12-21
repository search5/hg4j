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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V22: 검열된 개정이 부모의 파일 개정일 때의 커밋(S14 C-49). 정답이 없는 규칙(구현 시험 항목)이다. 저장소는 실제 hg 의 censor 확장으로 만든다:
 * 개정 0 에서 x, y 를 만들고 개정 1 에서 x 를 바꾸고 개정 2 에서 x 를 다시 바꾼 뒤 개정 1 의 x 를 검열한다. 개정 1 의 부모 manifest 가 검열된
 * x 를 가리키므로 개정 1 위에 커밋한다.
 */
class V22CensoredParentTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileContent text(String s) {
        return FileContent.of(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out();
    }

    /** 개정 1 의 x 가 검열된 저장소를 만들고 개정 1 의 node 를 돌려준다. */
    private static String fixture(Path dir, String hgrc) throws Exception {
        Files.createDirectories(dir);
        hg(dir, "init", ".");
        Files.writeString(dir.resolve("x"), "secret1\n");
        Files.writeString(dir.resolve("y"), "keep\n");
        hg(dir, "add", "x", "y");
        hg(dir, "commit", "-m", "c0", "-u", "t", "-d", "0 0");
        Files.writeString(dir.resolve("x"), "secret2\n");
        hg(dir, "commit", "-m", "c1", "-u", "t", "-d", "0 0");
        String c1 = hg(dir, "log", "-r", "1", "-T", "{node}");
        Files.writeString(dir.resolve("x"), "three\n");
        hg(dir, "commit", "-m", "c2", "-u", "t", "-d", "0 0");
        hg(dir, "--config", "extensions.censor=", "censor", "-r", "1", "-t", "removed", "x");
        if (hgrc != null) {
            Files.writeString(dir.resolve(".hg/hgrc"), hgrc);
        }
        return c1;
    }

    private static void expectKind(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, HgErrorKind kind) {
        assertThatThrownBy(call).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(kind));
    }

    @Test
    void 기본_정책은_검열된_부모_개정을_읽어야_하는_일을_거절하고_읽지_않는_일은_성공한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22cen");
        try {
            Path dir = work.resolve("r");
            String c1 = fixture(dir, null);
            long before = Files.size(dir.resolve(".hg/store/00changelog.i"));
            try (Hg h = Hg.open(dir, options())) {
                ParentSpec parent = new ParentSpec.Node(NodeId.fromHex(c1));
                // 같은지 판정을 하려면 검열된 x 를 읽어야 한다
                expectKind(() -> h.commit().setParent(parent).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put("x", text("other\n"), null)).call(), HgErrorKind.CENSORED);
                // 내용을 주지 않은 이름 바꾸기와 복사의 원본이 검열된 개정이다
                expectKind(() -> h.commit().setParent(parent).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Rename("x", "z", null, null)).call(), HgErrorKind.CENSORED);
                expectKind(() -> h.commit().setParent(parent).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Copy("x", "z", null, null)).call(), HgErrorKind.CENSORED);
                assertThat(Files.size(dir.resolve(".hg/store/00changelog.i"))).as("거절은 저장소를 바꾸지 않는다").isEqualTo(before);
                assertThat(Files.exists(dir.resolve(".hg/store/journal"))).isFalse();
                // 읽지 않아도 되는 변화는 그대로 성공한다
                String viaY = h.commit().setParent(parent).setUser(USER).setMessage("y").setDate(WHEN)
                        .addChange(new FileChange.Put("y", text("changed\n"), null)).call().node().toHex();
                String viaDelete = h.commit().setParent(parent).setUser(USER).setMessage("d").setDate(WHEN)
                        .addChange(new FileChange.Delete("x")).call().node().toHex();
                String viaRename = h.commit().setParent(parent).setUser(USER).setMessage("r").setDate(WHEN)
                        .addChange(new FileChange.Rename("x", "z", text("given\n"), null)).call().node().toHex();
                assertThat(java.util.List.of(viaY, viaDelete, viaRename)).doesNotHaveDuplicates();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void ignore_정책은_검열된_개정을_빈_내용으로_판정한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22cen");
        try {
            Path dir = work.resolve("r");
            String c1 = fixture(dir, "[censor]\npolicy = ignore\n");
            try (Hg h = Hg.open(dir, options())) {
                ParentSpec parent = new ParentSpec.Node(NodeId.fromHex(c1));
                // 빈 내용과 같으면 바뀐 것이 없다
                expectKind(() -> h.commit().setParent(parent).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put("x", text(""), null)).call(), HgErrorKind.NOCHANGE);
                // 다른 내용이면 성공한다
                String n = h.commit().setParent(parent).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put("x", text("other\n"), null)).call().node().toHex();
                assertThat(n).hasSize(40);
                // 복사의 원본은 빈 내용으로 읽는다
                String cp = h.commit().setParent(parent).setUser(USER).setMessage("c").setDate(WHEN)
                        .addChange(new FileChange.Copy("x", "z", null, null)).call().node().toHex();
                assertThat(cp).hasSize(40);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 검열된_hgtags_개정이_부모면_태그를_거절한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22cen");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            Files.writeString(dir.resolve("a"), "a\n");
            hg(dir, "add", "a");
            hg(dir, "commit", "-m", "c0", "-u", "t", "-d", "0 0");
            hg(dir, "tag", "v1", "-u", "t", "-d", "0 0");
            hg(dir, "tag", "v2", "-u", "t", "-d", "0 0");
            hg(dir, "tag", "v3", "-u", "t", "-d", "0 0");
            // 개정 1 의 .hgtags 는 v1 만 가진 첫 개정: 검열한다(개정 3 이 head 라 검열할 수 있다)
            hg(dir, "--config", "extensions.censor=", "censor", "-r", "1", "-t", "removed", ".hgtags");
            String c1 = hg(dir, "log", "-r", "1", "-T", "{node}");
            try (Hg h = Hg.open(dir, options())) {
                // 부모 개정 1 의 .hgtags 가 검열되어 읽을 수 없다. 태그 표는 head 의 .hgtags 에서 읽으므로 태그 조회는 되고,
                // 개정 1 위에 태그를 만들려면 부모의 .hgtags 를 읽어야 해 CENSORED 다
                expectKind(() -> h.tag().setParent(new ParentSpec.Node(NodeId.fromHex(c1))).setNames(java.util.List.of("w"))
                        .setTarget(NodeId.fromHex(c1)).setForce(true).setUser(USER).setDate(WHEN).call(), HgErrorKind.CENSORED);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
