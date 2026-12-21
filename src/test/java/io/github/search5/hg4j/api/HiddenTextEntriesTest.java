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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 O-1 과 S14 C-17: hidden 개정을 병합 입력과 커밋 부모로 주면 거절 {@code HIDDEN} 이고 글은 S10 B-67 과 같다. 기준은 이름 해석(40자 node)이 내는
 * 글이다(그 글 자체를 hg 와 견주는 시험은 {@code HiddenTextHgTest}). 폐기(prune)된 개정과 대체된(rewritten) 개정 둘, 병합 p1, p2, tree 시험의 두 입력, 커밋
 * 부모, 태그의 부모와 대상을 본다. 실제 hg 가 있어야 저장소를 만든다.
 */
@Tag("serial")
class HiddenTextEntriesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static String hg(Path dir, String... args) throws Exception {
        String[] full = new String[args.length + 2];
        full[0] = "--config";
        full[1] = "experimental.evolution.createmarkers=true";
        System.arraycopy(args, 0, full, 2, args.length);
        TestHg.Out o = TestHg.run(dir, full);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private static String node(Path dir, int rev) throws Exception {
        return hg(dir, "--hidden", "log", "-r", Integer.toString(rev), "-T", "{node}");
    }

    private static HgException thrown(org.assertj.core.api.ThrowableAssert.ThrowingCallable c) {
        return (HgException) catchThrowable(c);
    }

    private static Throwable catchThrowable(org.assertj.core.api.ThrowableAssert.ThrowingCallable c) {
        try {
            c.call();
        } catch (Throwable t) {
            return t;
        }
        throw new AssertionError("예외가 나지 않았다");
    }

    @Test
    void S13_O_1_S14_C_17_hidden_입력의_글은_이름_해석과_같다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("hiddenent");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            for (int i = 0; i < 5; i++) {
                if (i > 0) {
                    hg(dir, "update", "-q", "-r", "0");
                }
                Files.writeString(dir.resolve("f" + i), i + "\n");
                hg(dir, "commit", "-A", "-m", "c" + i, "-u", "t", "-d", "0 0");
            }
            String[] n = new String[5];
            for (int i = 0; i < 5; i++) {
                n[i] = node(dir, i);
            }
            hg(dir, "debugobsolete", n[1]); // 1 폐기
            hg(dir, "debugobsolete", n[2], n[3]); // 2 -> 3 대체
            OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg h = Hg.open(dir, opts)) {
                NodeId ok = NodeId.fromHex(n[4]);
                for (int hid : new int[] {1, 2}) {
                    NodeId bad = NodeId.fromHex(n[hid]);
                    HgException base = thrown(() -> h.resolve().setName(n[hid]).call());
                    assertThat(base.kind()).isEqualTo(HgErrorKind.HIDDEN);
                    String want = base.getMessage();
                    assertThat(want).as("기준 글에 hidden 이유가 있다").containsAnyOf("pruned", "rewritten");
                    List<HgException> got = List.of(
                            thrown(() -> h.merge().setP1(bad).setP2(ok).setUser(USER).setMessage("m").setDate(WHEN).call()),
                            thrown(() -> h.merge().setP1(ok).setP2(bad).setUser(USER).setMessage("m").setDate(WHEN).call()),
                            thrown(() -> h.treeMerge().setOurs(bad).setTheirs(ok).call()),
                            thrown(() -> h.treeMerge().setOurs(ok).setTheirs(bad).call()),
                            thrown(() -> h.commit().setParent(new ParentSpec.Node(bad)).setUser(USER).setMessage("c").setDate(WHEN)
                                    .addChange(new FileChange.Put("z", FileContent.of("z\n".getBytes(StandardCharsets.UTF_8)), null)).call()),
                            // 태그의 부모(태그 커밋을 올릴 자리)와 대상도 같은 이름 해석을 거친다
                            thrown(() -> h.tag().setParent(new ParentSpec.Node(bad)).setNames(List.of("tp")).setUser(USER).setMessage("t")
                                    .setDate(WHEN).setTarget(ok).call()),
                            thrown(() -> h.tag().setParent(new ParentSpec.Node(ok)).setNames(List.of("tt")).setUser(USER).setMessage("t")
                                    .setDate(WHEN).setTarget(bad).call()));
                    for (HgException e : got) {
                        assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN);
                        assertThat(e.getMessage()).isEqualTo(want);
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
