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
 * S13 O-1 and S14 C-17: passing a hidden revision as a merge input or a commit parent is rejected with {@code HIDDEN}, and the message equals S10 B-67.
 * The reference is the message produced by name resolution (a 40-character node); comparing that message itself with hg is done by {@code HiddenTextHgTest}.
 * Covered are two kinds of hidden revision (pruned and rewritten) used as merge p1 and p2, as both inputs of a tree merge, as a commit
 * parent, and as the parent and the target of a tag. Real hg must be available to build the repository.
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
            hg(dir, "debugobsolete", n[1]); // 1 is pruned
            hg(dir, "debugobsolete", n[2], n[3]); // 2 is rewritten as 3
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
                            // the tag's parent (where the tag commit would be added) and its target go through the same name resolution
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
